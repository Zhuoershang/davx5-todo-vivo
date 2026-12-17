/*
 * Copyright © All Contributors. See LICENSE and AUTHORS in the root directory for details.
 */

package at.bitfire.davdroid.vivotodo

import android.content.Context
import java.io.BufferedReader
import java.io.File
import java.io.FileOutputStream
import java.io.InputStreamReader
import java.util.concurrent.atomic.AtomicReference
import java.util.logging.Level
import java.util.logging.Logger

/**
 * Root sqlite3 access to the vivo system calendar database.
 *
 * vivo's system todos live in a private extension table (`Todos`) of the system
 * calendar provider, which is not exposed through any ContentProvider contract.
 * The only way to read/write it is running `sqlite3` as root against the
 * provider's database file.
 *
 * Engineering notes are taken from the pickup-code grabber project (MIT), which
 * has verified this exact approach on a vivo V2606A / OriginOS 6 / Android 17
 * device:
 *
 *  - the database is in journal mode (no WAL), so single-file access is safe,
 *    but write locks are database-wide → keep transactions short, use
 *    `.timeout` for busy waiting
 *  - `su -M -c sh` is kept alive as a resident shell; SQL is delivered through
 *    a temporary file (unique name, deleted after use) so concurrent writers
 *    don't clobber each other's scripts
 *  - a command must never hang forever (su prompt waiting for user grant):
 *    every execution has a hard timeout after which the shell is destroyed and
 *    rebuilt
 *
 * The sqlite3 binary (16 KB-aligned) and its libraries are bundled in
 * the app assets and are extracted to the app's private directory on first use.
 */
object VivoDb {

    private val logger = Logger.getLogger(javaClass.name)

    /** System calendar provider database (device-encrypted storage, user 0). */
    const val DB_PATH = "/data/user_de/0/com.android.providers.calendar/databases/calendar.db"

    /** Column separator for sqlite3 -list output (unit separator, never in data). */

    /** Prefix for end-of-command markers written to the resident shell. */
    private const val EOF_PREFIX = "__VIVO_EOF_"

    /** Hard timeout for one command execution. */
    private const val TIMEOUT_MS = 15_000L

    /** sqlite3 busy timeout (ms) – the provider process may hold write locks. */
    private const val BUSY_TIMEOUT_MS = 5_000L

    private val suBins = arrayOf("su", "/product/bin/su", "/system/bin/su", "/sbin/su", "/su/bin/su")

    private val REQUIRED_LIBS = listOf(
        "libandroid-support.so",
        "libc++_shared.so",
        "libncursesw.so.6",
        "libreadline.so.8",
        "libtinfo.so.6",
        "libz.so.1"
    )

    /** Resident root shell; its stderr is drained by a dedicated daemon thread. */
    private class Shell(val process: Process) {
        val stdin = process.outputStream
        val lastError = StringBuilder()
        var broken = false

        init {
            val errThread = Thread {
                try {
                    BufferedReader(InputStreamReader(process.errorStream, Charsets.UTF_8)).useLines { lines ->
                        for (line in lines) {
                            synchronized(lastError) { lastError.append(line).append('\n') }
                        }
                    }
                } catch (ignored: Exception) {
                }
            }
            errThread.isDaemon = true
            errThread.start()
        }
    }

    private val shell = AtomicReference<Shell?>(null)
    private var binariesDeployed = false

    @Synchronized
    private fun ensureBinaries(context: Context) {
        if (binariesDeployed) return
        val dir = binariesDir(context)
        // the sqlite3 binary itself
        val sqlite3File = File(dir, "sqlite3")
        if (!sqlite3File.exists() || sqlite3File.length() == 0L) {
            context.assets.open("sqlite3/sqlite3").use { input ->
                FileOutputStream(sqlite3File).use { output -> input.copyTo(output) }
            }
        }
        // its libraries (bundled under assets/sqlite3/lib/)
        for (name in REQUIRED_LIBS) {
            val target = File(dir, name)
            if (target.exists() && target.length() > 0) continue
            context.assets.open("sqlite3/lib/$name").use { input ->
                FileOutputStream(target).use { output -> input.copyTo(output) }
            }
        }
        // make sqlite3 executable (through the root shell, which we need anyway)
        obtainShell()
        runShellCommand("chmod 755 ${sqlite3File.absolutePath}", ignoreErrors = true)
        binariesDeployed = true
        logger.fine("vivo sqlite3 binaries deployed to $dir")
    }

    private fun binariesDir(context: Context): File {
        val dir = File(context.filesDir, "vivo-sqlite3")
        if (!dir.exists()) dir.mkdirs()
        return dir
    }

    /**
     * Runs SQL as root against the vivo calendar database and returns the
     * result rows as JSON objects (keys = column names, so callers don't depend
     * on any column order). NULL and empty string both map to an absent value
     * (callers use [org.json.JSONObject.isNull] / optString accordingly).
     *
     * @throws VivoTodoException when the root channel is not available,
     *         times out, or sqlite3 reports an error on stderr
     */
    @Synchronized
    fun runSql(context: Context, sql: String, dbPath: String = DB_PATH): List<org.json.JSONObject> {
        ensureBinaries(context)
        val sqlFile = File(context.filesDir, "vivo_sql_${System.nanoTime()}.sql")
        try {
            sqlFile.writeText(sql)
            val dir = binariesDir(context)
            // -json: the output is a JSON array, which escapes newlines, quotes and
            // other special characters inside values. This matters: vivo location
            // values contain raw newlines ("朗诗·未来街区\n陕西省…"), which would break
            // line-based output parsing (-list mode splits on newlines!).
            val command = "LD_LIBRARY_PATH=${dir.absolutePath} ${File(dir, "sqlite3").absolutePath}" +
                    " -json" +
                    " -cmd '.timeout $BUSY_TIMEOUT_MS'" +
                    " $dbPath < ${sqlFile.absolutePath}"

            var attempts = 0
            while (true) {
                attempts++
                val current = obtainShell()
                synchronized(current.lastError) { current.lastError.setLength(0) }
                val output = StringBuilder()
                try {
                    val marker = EOF_PREFIX + System.nanoTime()
                    current.stdin.write("$command\necho $marker\n".toByteArray(Charsets.UTF_8))
                    current.stdin.flush()

                    val reader = BufferedReader(InputStreamReader(current.process.inputStream, Charsets.UTF_8))
                    val deadline = System.currentTimeMillis() + TIMEOUT_MS
                    var sawMarker = false
                    while (!sawMarker) {
                        if (System.currentTimeMillis() > deadline)
                            throw VivoTodoException("vivo root channel timed out after ${TIMEOUT_MS}ms (root not granted or shell stuck)")
                        val line = reader.readLine() ?: break
                        if (line == marker || line.startsWith(marker))
                            sawMarker = true
                        else
                            output.append(line).append('\n')
                    }
                    if (!sawMarker)
                        throw VivoTodoException("vivo root channel closed unexpectedly")

                    Thread.sleep(50)     // give stderr a moment to arrive
                    val err = synchronized(current.lastError) { current.lastError.toString().trim() }
                    if (err.isNotEmpty())
                        throw VivoTodoException("sqlite3 error: ${err.take(300)}")

                    return parseJsonRows(output.toString())
                } catch (e: VivoTodoException) {
                    destroyShell()
                    if (attempts >= 2) throw e
                    logger.log(Level.WARNING, "vivo root channel failed, retrying once", e)
                } catch (e: Exception) {
                    destroyShell()
                    throw VivoTodoException("vivo root channel error: ${e.message}", e)
                }
            }
        } finally {
            sqlFile.delete()
        }
    }

    /**
     * Parses the sqlite3 -json output. An empty result set produces no output
     * at all; otherwise it's one JSON array like `[{"col":"val"},…]`.
     */
    private fun parseJsonRows(out: String): List<org.json.JSONObject> {
        val trimmed = out.trim()
        if (trimmed.isEmpty()) return emptyList()
        return try {
            val arr = org.json.JSONArray(trimmed)
            (0 until arr.length()).map { arr.getJSONObject(it) }
        } catch (e: Exception) {
            throw VivoTodoException("cannot parse sqlite3 JSON output: ${trimmed.take(200)}", e)
        }
    }

    /** Runs a statement that returns a single scalar value. */
    fun runScalar(context: Context, sql: String, dbPath: String = DB_PATH): String? {
        val row = runSql(context, sql, dbPath).firstOrNull() ?: return null
        val key = row.keys().next()
        return if (row.isNull(key)) null else row.optString(key).takeIf { it.isNotEmpty() }
    }

    /**
     * Runs a raw shell command on the resident root shell. Used for
     * deployment tasks only.
     */
    @Synchronized
    private fun runShellCommand(command: String, ignoreErrors: Boolean): String {
        val current = obtainShell()
        synchronized(current.lastError) { current.lastError.setLength(0) }
        try {
            val marker = EOF_PREFIX + System.nanoTime()
            current.stdin.write("$command\necho $marker\n".toByteArray(Charsets.UTF_8))
            current.stdin.flush()
            val reader = BufferedReader(InputStreamReader(current.process.inputStream, Charsets.UTF_8))
            val out = StringBuilder()
            val deadline = System.currentTimeMillis() + TIMEOUT_MS
            var sawMarker = false
            while (!sawMarker) {
                if (System.currentTimeMillis() > deadline)
                    throw VivoTodoException("vivo root shell timed out")
                val line = reader.readLine() ?: break
                if (line == marker || line.startsWith(marker))
                    sawMarker = true
                else {
                    out.append(line).append('\n')
                }
            }
            if (!sawMarker)
                throw VivoTodoException("vivo root shell closed unexpectedly")
            return out.toString()
        } catch (e: Exception) {
            destroyShell()
            if (!ignoreErrors) throw VivoTodoException("shell command failed: ${e.message}", e)
            return ""
        }
    }

    @Synchronized
    private fun obtainShell(): Shell {
        shell.get()?.let { existing ->
            if (!existing.broken && isAlive(existing.process)) return existing
        }
        for (suBin in suBins) {
            try {
                val process = ProcessBuilder(suBin, "-M", "-c", "sh").start()
                val probeMarker = EOF_PREFIX + "probe_" + System.nanoTime()
                process.outputStream.write("id\necho $probeMarker\n".toByteArray(Charsets.UTF_8))
                process.outputStream.flush()
                val reader = BufferedReader(InputStreamReader(process.inputStream, Charsets.UTF_8))
                val deadline = System.currentTimeMillis() + TIMEOUT_MS
                var sawMarker = false
                var isRoot = false
                while (!sawMarker) {
                    if (System.currentTimeMillis() > deadline) break
                    val line = reader.readLine() ?: break
                    if (line.startsWith("uid=0")) isRoot = true
                    if (line == probeMarker) sawMarker = true
                }
                if (sawMarker && isRoot) {
                    val newShell = Shell(process)
                    shell.set(newShell)
                    logger.fine("vivo root shell started via $suBin")
                    return newShell
                }
                process.destroy()
            } catch (e: Exception) {
                logger.log(Level.FINE, "su via $suBin failed", e)
            }
        }
        throw VivoTodoException("no working su found – is the device rooted, and is DAVx5 granted root access?")
    }

    @Synchronized
    fun destroyShell() {
        shell.getAndSet(null)?.let {
            try { it.process.destroy() } catch (ignored: Exception) {}
        }
    }

    /**
     * Quick, side-effect-free check whether `su` grants us root. Unlike
     * [runSql] this neither deploys the sqlite binaries nor opens the resident
     * shell; it spawns one short-lived `su -c id` per candidate binary and
     * looks for `uid=0` on stdout.
     *
     * Important for the vivo root UX (see doc/vivo-todo-sync): KernelSU does not
     * have a request dialog – for ungranted apps the kernel's sucompat layer
     * hides `su` entirely, so this probe fails immediately (ENOENT) without any
     * prompt. The only way to grant is manually in the root manager's
     * "superuser" list.
     */
    fun probeRoot(timeoutMs: Long = 3000): Boolean {
        for (suBin in suBins) {
            try {
                val process = ProcessBuilder(suBin, "-c", "id").start()
                try {
                    val reader = BufferedReader(InputStreamReader(process.inputStream, Charsets.UTF_8))
                    val deadline = System.currentTimeMillis() + timeoutMs
                    while (true) {
                        if (System.currentTimeMillis() > deadline) break
                        val line = reader.readLine() ?: break
                        if (line.startsWith("uid=0"))
                            return true
                        break      // first output line decides (uid=0 … or an error)
                    }
                } finally {
                    process.destroy()
                }
            } catch (ignored: Exception) {
                // this su binary doesn't work for us (not rooted / not granted) – try next
            }
        }
        return false
    }

    /* App-side root kill switch (设置 → 应用权限 → Root 权限管理). The vivo todo
     * provider refuses to run any SQL while this is set; revoking the actual
     * grant must be done in the root manager. */
    private const val ROOT_PREFS = "vivotodo_root"

    /** true when the user turned root usage off from within the app. */
    fun isRootDisabled(context: Context): Boolean =
        context.getSharedPreferences(ROOT_PREFS, Context.MODE_PRIVATE)
            .getBoolean("disabled", false)

    /** Sets/clears the in-app root kill switch. */
    fun setRootDisabled(context: Context, disabled: Boolean) {
        context.getSharedPreferences(ROOT_PREFS, Context.MODE_PRIVATE)
            .edit().putBoolean("disabled", disabled).apply()
        if (disabled)
            destroyShell()
    }

    /** API-24 compatible process liveness check ([Process.isAlive] requires API 26). */
    private fun isAlive(process: Process): Boolean =
        try {
            process.exitValue()   // throws while the process is still running
            false
        } catch (e: IllegalThreadStateException) {
            true
        }

}

/** Error of the vivo todo storage layer. */
class VivoTodoException(message: String, cause: Throwable? = null): Exception(message, cause)
