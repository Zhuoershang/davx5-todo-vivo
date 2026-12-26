/*
 * Copyright © All Contributors. See LICENSE and AUTHORS in the root directory for details.
 */

package at.bitfire.davdroid.vivotodo

import android.content.ContentValues
import android.content.Context
import at.bitfire.davdroid.vivotodo.VivoDb.runSql
import org.dmfs.tasks.contract.TaskContract.Tasks
import java.time.Instant
import java.time.ZoneId
import java.time.ZoneOffset
import java.util.TimeZone
import java.util.logging.Logger

/**
 * Translation between OpenTasks contract columns (what DAVx5's synctools layer
 * reads/writes) and the `Todos` table of vivo's calendar database.
 *
 * Column knowledge verified against a real device (see doc/vivo-todo-sync/05):
 *
 *  - `Todos` is a full task model: title, description, location, priority,
 *    due_date, completed_date, status (0 = open, 1 = completed), created,
 *    modified, deleted (soft delete with trigger cascade), _sync_id,
 *    dirty, sync_data1..10
 *  - vivo's own cloud sync occupies `sync_data2/3/4` (verified values on
 *    device) → our sync metadata goes to sync_data5+:
 *      _sync_id (DAVx5 fileName) → sync_data5
 *      sync1     (DAVx5 etag)    → sync_data6
 *      sync2     (DAVx5 flags)   → sync_data7
 *  - `_sync_id` stores the CalDAV UID (device-verified unique per calendar via
 *    `UNIQUE(_sync_id, calendar_id)`)
 *  - soft delete: a single `UPDATE … SET deleted=1` triggers cascade cleanup
 *    of sub-todos, instances and alerts
 *
 * The vivo table has no "task list" concept; all rows live in the calendar
 * of `com.vivo.todo` (see [VIVO_CALENDAR_ACCOUNT]), which is also where the
 * vivo calendar app shows the user's todos.
 */
object VivoSchema {

    private val logger = Logger.getLogger(javaClass.name)

    /** The vivo-internal account that owns the visible todo list. */
    const val VIVO_CALENDAR_ACCOUNT = "com.vivo.todo"

    /**
     * Columns of the `Todos` table that we require. Missing columns (e.g. after
     * an OriginOS update changed the schema) make the provider fail loudly
     * instead of writing to wrong columns.
     */
    private val REQUIRED_COLUMNS = setOf(
        "_id", "title", "description", "location", "priority", "status",
        "due_date", "completed_date", "created", "modified", "deleted",
        "_sync_id", "dirty", "sort_order", "is_all_day", "time_zone",
        "sync_data5", "sync_data6", "sync_data7", "sync_data8", "sync_data9"
    )

    /** Result rows are returned in exactly this order (see [COLUMNS]). */
    val COLUMNS = arrayOf(
        "_id", "title", "description", "location", "priority", "status",
        "due_date", "completed_date", "created", "modified", "deleted",
        "_sync_id", "dirty", "sync_data5", "sync_data6", "sync_data7", "sync_data8",
        "sync_data9", "sync_version", "is_all_day", "time_zone"
    )

    /** vivo `Todos` column for each contract column. */
    fun contractColumn(contract: String): String? = when (contract) {
        Tasks._ID -> "_id"
        Tasks.TITLE -> "title"
        Tasks.DESCRIPTION -> "description"
        Tasks.LOCATION -> "location"
        Tasks.PRIORITY -> "priority"
        Tasks.STATUS -> "status"
        Tasks.DUE -> "due_date"
        Tasks.COMPLETED -> "completed_date"
        Tasks.CREATED -> "created"
        Tasks.LAST_MODIFIED -> "modified"
        Tasks._UID -> "_sync_id"           // CalDAV UID
        Tasks._SYNC_ID -> "sync_data5"      // DAVx5 fileName
        Tasks.SYNC1 -> "sync_data6"         // DAVx5 etag
        Tasks.SYNC2 -> "sync_data7"         // DAVx5 flags
        Tasks.LIST_ID -> "sync_data8"       // virtual task list membership
        Tasks.SYNC_VERSION -> "sync_version" // DAVx5 SEQUENCE
        Tasks._DIRTY -> "dirty"
        else -> null                         // not mapped: dtstart, rrule, … (P1 scope)
    }

    /** Contract column for each vivo column (inverse of [contractColumn]). */
    fun contractProjectionFor(vivoColumn: String): String? = when (vivoColumn) {
        "_id" -> Tasks._ID
        "title" -> Tasks.TITLE
        "description" -> Tasks.DESCRIPTION
        "location" -> Tasks.LOCATION
        "priority" -> Tasks.PRIORITY
        "status" -> Tasks.STATUS
        "due_date" -> Tasks.DUE
        "completed_date" -> Tasks.COMPLETED
        "created" -> Tasks.CREATED
        "modified" -> Tasks.LAST_MODIFIED
        "_sync_id" -> Tasks._UID
        "sync_data5" -> Tasks._SYNC_ID
        "sync_data6" -> Tasks.SYNC1
        "sync_data7" -> Tasks.SYNC2
        "sync_data8" -> Tasks.LIST_ID
        "sync_version" -> Tasks.SYNC_VERSION
        "dirty" -> Tasks._DIRTY
        "deleted" -> Tasks._DELETED
        "is_all_day" -> null
        "time_zone" -> Tasks.TZ
        else -> null
    }

    // ---- status translation: contract (0..3) <-> vivo (0/1) ----

    /** contract status (NEEDS_ACTION/IN_PROCESS/COMPLETED/CANCELLED) -> vivo 0/1 */
    fun statusToVivo(contractStatus: Long?): Long =
        if (contractStatus == Tasks.STATUS_COMPLETED.toLong()) 1L else 0L

    /** vivo 0/1 -> contract status */
    fun statusFromVivo(vivoStatus: Long?): Long =
        if (vivoStatus == 1L) Tasks.STATUS_COMPLETED.toLong() else Tasks.STATUS_NEEDS_ACTION.toLong()

    // ---- schema verification (fail loudly on unknown schema) ----

    @Volatile
    private var verified = false

    /**
     * Verifies that the `Todos` table exists and has all required columns.
     * Result is cached per process; a failed check throws and is retried on
     * the next call (so a schema check never permanently blocks a device that
     * was e.g. restored later).
     *
     * @throws VivoTodoException when the schema doesn't match
     */
    fun verify(context: Context) {
        if (verified) return
        val rows = try {
            runSql(context, "SELECT name FROM pragma_table_info('Todos');")
        } catch (e: Exception) {
            throw VivoTodoException("cannot read Todos table schema: ${e.message}", e)
        }
        if (rows.isEmpty())
            throw VivoTodoException("table Todos not found – is this a vivo device?")
        val present = mutableSetOf<String>()
        for (row in rows) {
            val keys = row.keys()
            while (keys.hasNext()) {
                val key = keys.next()
                if (!row.isNull(key)) present.add(row.optString(key))
            }
        }
        val missing = REQUIRED_COLUMNS - present
        if (missing.isNotEmpty())
            throw VivoTodoException(
                "Todos table is missing columns (OriginOS update?): ${missing.joinToString()}")
        verified = true
        logger.fine("vivo Todos schema verified")
        // Repair rows written by older builds that only maintained `Todos`,
        // and re-create instances wiped by vivo's own todo sync.
        repairInstances(context)
    }

    /**
     * Keeps `TodoInstances` in sync with every live `Todos` row: inserts
     * missing instances (recomputing times/status/completed/calendar_id),
     * updates drifted rows, and removes orphan instances.
     *
     * vivo's own todo sync can delete instances of externally written todos
     * (observed 2026-12-26: all 17 DAVx5 rows lost their instances while a
     * newly created vivo todo kept its own), which makes those todos vanish
     * from vivo's calendar date views even though `Todos` is intact. Called
     * on provider init and at the start of every tasks sync.
     */
    fun repairInstances(context: Context) {
        val todoRows = try {
            runSql(context,
                "SELECT _id, due_date, is_all_day, time_zone, status, completed_date, calendar_id" +
                        " FROM Todos WHERE deleted=0;")
        } catch (e: Exception) {
            logger.log(java.util.logging.Level.WARNING, "could not read Todos for instance repair", e)
            return
        }
        val instanceRows = try {
            runSql(context,
                "SELECT todo_id, calendar_id, begin, end, start_day, end_day," +
                        " start_minute, end_minute, status, completed_date FROM TodoInstances;")
        } catch (e: Exception) {
            logger.log(java.util.logging.Level.WARNING, "could not read TodoInstances for instance repair", e)
            return
        }
        val instances = mutableMapOf<Long, InstanceRow>()
        for (row in instanceRows) {
            val todoId = longOf(row, "todo_id") ?: continue
            instances[todoId] = InstanceRow(
                calendarId = longOf(row, "calendar_id"),
                begin = longOf(row, "begin"),
                end = longOf(row, "end"),
                startDay = longOf(row, "start_day"),
                endDay = longOf(row, "end_day"),
                startMinute = longOf(row, "start_minute"),
                endMinute = longOf(row, "end_minute"),
                status = longOf(row, "status"),
                completed = longOf(row, "completed_date")
            )
        }
        val statements = mutableListOf<String>()
        val liveIds = mutableSetOf<Long>()
        for (row in todoRows) {
            val id = longOf(row, "_id") ?: continue
            liveIds += id
            val due = longOf(row, "due_date")
            val current = instances[id]
            if (due == null) {
                if (current != null) statements += "DELETE FROM TodoInstances WHERE todo_id=$id;"
                continue
            }
            val allDay = (textOf(row, "is_all_day")?.toIntOrNull() ?: 0) != 0
            val timeZone = textOf(row, "time_zone")
            val status = longOf(row, "status") ?: 0L
            val completed = longOf(row, "completed_date")
            val calendarId = longOf(row, "calendar_id")
            val times = instanceTimes(due, allDay, timeZone)
            val expectedCalendar = calendarId ?: current?.calendarId
            val matches = current != null
                    && (expectedCalendar == null || current.calendarId == expectedCalendar)
                    && current.begin == times.begin
                    && current.end == times.end
                    && current.startDay == times.startDay
                    && current.endDay == times.endDay
                    && current.startMinute == times.startMinute.toLong()
                    && current.endMinute == times.endMinute.toLong()
                    && current.status == status
                    && current.completed == completed
            if (!matches) {
                statements += instanceUpdateSql(
                    id = id, due = due, allDay = allDay, timeZone = timeZone,
                    calendarId = calendarId, status = status, completed = completed
                )
            }
        }
        for (id in instances.keys) {
            if (id !in liveIds) statements += "DELETE FROM TodoInstances WHERE todo_id=$id;"
        }
        if (statements.isEmpty()) return
        try {
            runSql(context, "BEGIN IMMEDIATE;" + statements.joinToString("") + "COMMIT;")
            logger.info("repaired TodoInstances (${statements.size} statements)")
        } catch (e: Exception) {
            logger.log(java.util.logging.Level.WARNING, "could not repair TodoInstances", e)
        }
    }

    private fun textOf(row: org.json.JSONObject, col: String): String? =
        if (row.isNull(col)) null else row.optString(col)

    private fun longOf(row: org.json.JSONObject, col: String): Long? =
        textOf(row, col)?.toLongOrNull()

    private data class InstanceRow(
        val calendarId: Long?, val begin: Long?, val end: Long?,
        val startDay: Long?, val endDay: Long?,
        val startMinute: Long?, val endMinute: Long?,
        val status: Long?, val completed: Long?
    )

    // ---- SQL builders ----

    /**
     * All todo columns, mapped into a single-quoted SQL literal; NULL for null.
     */
    private fun sqlValue(value: Any?): String = when (value) {
        null -> "NULL"
        is Number -> value.toString()
        is Boolean -> if (value) "1" else "0"
        else -> "'" + value.toString().replace("'", "''").replace("\u0000", "") + "'"
    }

    private val nowMs = "strftime('%s','now')*1000"

    // ---- TodoInstances maintenance (vivo calendar date views read this table) ----

    /** Derived row fields for `TodoInstances` (see doc/vivo-todo-sync/05). */
    private data class InstanceTimes(
        val begin: Long,
        val end: Long,
        val startDay: Long,
        val endDay: Long,
        val startMinute: Int,
        val endMinute: Int
    )

    private fun resolveZone(timeZone: String?): ZoneId {
        if (timeZone.isNullOrBlank()) return ZoneOffset.UTC
        return try {
            ZoneId.of(timeZone)
        } catch (_: Exception) {
            try {
                TimeZone.getTimeZone(timeZone).toZoneId()
            } catch (_: Exception) {
                ZoneOffset.UTC
            }
        }
    }

    /**
     * vivo stores instance times in both epoch ms (`begin`/`end`) and
     * wall-clock parts in the todo's time zone (Julian day + minute of day).
     * All-day todos use UTC dates with `start_minute=0`, `end_minute=1440`, and
     * `end=begin+1d`; timed todos are point events (`begin=end=due_date`).
     */
    private fun instanceTimes(due: Long, allDay: Boolean, timeZone: String?): InstanceTimes {
        if (allDay) {
            val date = Instant.ofEpochMilli(due).atZone(ZoneOffset.UTC).toLocalDate()
            val julianDay = date.toEpochDay() + 2440588L
            return InstanceTimes(due, due + 86_400_000L, julianDay, julianDay, 0, 1440)
        }
        val local = Instant.ofEpochMilli(due).atZone(resolveZone(timeZone))
        val julianDay = local.toLocalDate().toEpochDay() + 2440588L
        val minutes = local.hour * 60 + local.minute
        return InstanceTimes(due, due, julianDay, julianDay, minutes, minutes)
    }

    private fun instanceUpdateSql(
        id: Long,
        due: Long?,
        allDay: Boolean,
        timeZone: String?,
        calendarId: Long?,
        status: Long,
        completed: Long?
    ): String {
        if (due == null) return "DELETE FROM TodoInstances WHERE todo_id=$id;"
        val times = instanceTimes(due, allDay, timeZone)
        val calendarExpr = calendarId?.toString() ?: "(SELECT calendar_id FROM Todos WHERE _id=$id)"
        val completedSql = sqlValue(completed)
        return "UPDATE TodoInstances SET calendar_id=$calendarExpr, begin=${times.begin}, end=${times.end}," +
                " start_day=${times.startDay}, end_day=${times.endDay}," +
                " start_minute=${times.startMinute}, end_minute=${times.endMinute}," +
                " status=$status, completed_date=$completedSql WHERE todo_id=$id;" +
                "INSERT INTO TodoInstances (todo_id, calendar_id, begin, end, start_day, end_day," +
                " start_minute, end_minute, status, completed_date)" +
                " SELECT $id, $calendarExpr, ${times.begin}, ${times.end}, ${times.startDay}, ${times.endDay}," +
                " ${times.startMinute}, ${times.endMinute}, $status, $completedSql" +
                " WHERE NOT EXISTS (SELECT 1 FROM TodoInstances WHERE todo_id=$id);"
    }

    private data class TodoInstanceState(
        val due: Long?,
        val allDay: Boolean,
        val timeZone: String?,
        val status: Long,
        val completed: Long?,
        val calendarId: Long?
    )

    private fun readTodoInstanceState(context: Context, id: Long): TodoInstanceState? {
        val rows = runSql(context,
            "SELECT due_date, is_all_day, time_zone, status, completed_date, calendar_id" +
                    " FROM Todos WHERE _id=$id LIMIT 1;")
        val row = rows.firstOrNull() ?: return null
        fun opt(col: String): String? = if (row.isNull(col)) null else row.optString(col)
        return TodoInstanceState(
            due = opt("due_date")?.toLongOrNull(),
            allDay = (opt("is_all_day")?.toIntOrNull() ?: 0) != 0,
            timeZone = opt("time_zone"),
            status = opt("status")?.toLongOrNull() ?: 0L,
            completed = opt("completed_date")?.toLongOrNull(),
            calendarId = opt("calendar_id")?.toLongOrNull()
        )
    }

    /** Resolves the vivo calendar id that todos are written to (never hard-coded). */
    private fun calendarIdExpr(): String =
        "COALESCE(" +
                "(SELECT _id FROM Calendars WHERE account_name=${sqlValue(VIVO_CALENDAR_ACCOUNT)} AND deleted=0 ORDER BY _id LIMIT 1)," +
                "(SELECT calendar_id FROM Todos WHERE deleted=0 ORDER BY _id DESC LIMIT 1)," +
                "(SELECT _id FROM Calendars WHERE deleted=0 ORDER BY _id LIMIT 1))"

    /**
     * SELECT for all not-deleted todos. Order matches [COLUMNS].
     */
    fun selectAll(): String =
        "SELECT ${COLUMNS.joinToString()} FROM Todos WHERE deleted=0;"

    /** SELECT a single todo by row id. */
    fun selectById(id: Long): String =
        "SELECT ${COLUMNS.joinToString()} FROM Todos WHERE deleted=0 AND _id=$id;"

    /** SELECT a single todo by row id, including soft-deleted (tombstone) rows. */
    fun selectAnyById(id: Long): String =
        "SELECT ${COLUMNS.joinToString()} FROM Todos WHERE _id=$id;"

    /** SELECT a single todo by UID (in `_sync_id`). */
    fun selectByUid(uid: String): String =
        "SELECT ${COLUMNS.joinToString()} FROM Todos WHERE deleted=0 AND _sync_id=${sqlValue(uid)};"

    /**
     * Builds an INSERT statement from contract values, plus a trailing
     * `SELECT last_insert_rowid()` so the caller gets the new row id from the
     * same shell invocation.
     */
    fun insert(context: Context, values: ContentValues): String {
        val cols = mutableListOf<String>()
        val vals = mutableListOf<String>()

        fun put(col: String, value: Any?) {
            cols += col
            vals += sqlValue(value)
        }

        /** like [put], but the value is a raw SQL expression */
        fun putExpr(col: String, expr: String) {
            cols += col
            vals += expr
        }

        put("title", values.getAsString(Tasks.TITLE) ?: "")
        put("description", values.getAsString(Tasks.DESCRIPTION))
        put("location", values.getAsString(Tasks.LOCATION))
        put("priority", values.getAsInteger(Tasks.PRIORITY) ?: 0)

        val contractStatus = values.getAsInteger(Tasks.STATUS)?.toLong()
        val status = statusToVivo(contractStatus)
        put("status", status)

        val due = values.getAsLong(Tasks.DUE)
        put("due_date", due)
        val completedAt = if (contractStatus == Tasks.STATUS_COMPLETED.toLong())
            values.getAsLong(Tasks.COMPLETED) ?: System.currentTimeMillis()
        else
            null
        put("completed_date", completedAt)

        putExpr("calendar_id", "(${calendarIdExpr()})")
        putExpr("sort_order", "(SELECT COALESCE(MAX(sort_order),0)+1 FROM Todos WHERE deleted=0)")
        val allDay = values.getAsInteger(Tasks.IS_ALLDAY)?.let { it != 0 }
            ?: (due != null && due % 86400000L == 0L)
        val timeZone = values.getAsString(Tasks.TZ) ?: "UTC"
        put("is_all_day", if (allDay) 1 else 0)
        put("time_zone", timeZone)

        val created = values.getAsLong(Tasks.CREATED)
        if (created != null) put("created", created) else putExpr("created", nowMs)
        putExpr("modified", nowMs)
        put("deleted", 0)

        val uid = values.getAsString(Tasks._UID)
        if (uid != null) put("_sync_id", uid) else putExpr("_sync_id", "lower(hex(randomblob(16)))")
        put("dirty", values.getAsInteger(Tasks._DIRTY) ?: 0)
        put("sync_data5", values.getAsString(Tasks._SYNC_ID))
        put("sync_data6", values.getAsString(Tasks.SYNC1))
        put("sync_data7", values.getAsString(Tasks.SYNC2))
        put("sync_data8", values.getAsLong(Tasks.LIST_ID)?.toString())
        put("sync_version", values.getAsInteger(Tasks.SYNC_VERSION)?.toString())
        // last-confirmed snapshot (see [update]): a freshly downloaded row must
        // not be re-uploaded as a local change
        putExpr("sync_data9", nowMs)

        val instanceSql = if (due != null) {
            val times = instanceTimes(due, allDay, timeZone)
            val completedSql = sqlValue(completedAt)
            // SELECT from the just-inserted Todos row: reads _id + calendar_id in one
            // place while last_insert_rowid() still refers to the Todos insert.
            "INSERT INTO TodoInstances (todo_id, calendar_id, begin, end, start_day, end_day," +
                    " start_minute, end_minute, status, completed_date)" +
                    " SELECT _id, calendar_id, ${times.begin}, ${times.end}, ${times.startDay}, ${times.endDay}," +
                    " ${times.startMinute}, ${times.endMinute}, $status, $completedSql" +
                    " FROM Todos WHERE _id=last_insert_rowid();"
        } else ""

        return "BEGIN IMMEDIATE;" +
                "INSERT INTO Todos (${cols.joinToString()}) VALUES (${vals.joinToString()});" +
                "SELECT last_insert_rowid();" +
                instanceSql +
                "COMMIT;"
    }

    /**
     * Builds an UPDATE statement for the given row id from contract values.
     * Only maps columns that are present in [values]. Also keeps vivo's
     * `TodoInstances` table (status/completed/date parts) in sync.
     */
    fun update(context: Context, id: Long, values: ContentValues): String {
        val contentSets = mutableListOf<String>()
        val bookkeepingSets = mutableListOf<String>()

        values.getAsString(Tasks.TITLE)?.let { contentSets += "title=${sqlValue(it)}" }
        values.getAsString(Tasks.DESCRIPTION)?.let { contentSets += "description=${sqlValue(it)}" }
        values.getAsString(Tasks.LOCATION)?.let { contentSets += "location=${sqlValue(it)}" }
        values.getAsInteger(Tasks.PRIORITY)?.let { contentSets += "priority=${sqlValue(it)}" }

        val statusProvided = values.containsKey(Tasks.STATUS)
        var effectiveStatus: Long? = null
        var effectiveCompleted: Long? = null
        if (statusProvided) {
            val contractStatus = values.getAsInteger(Tasks.STATUS)?.toLong()
            effectiveStatus = statusToVivo(contractStatus)
            contentSets += "status=${sqlValue(effectiveStatus)}"
            if (contractStatus == Tasks.STATUS_COMPLETED.toLong()) {
                effectiveCompleted = values.getAsLong(Tasks.COMPLETED)
                    ?: System.currentTimeMillis()
                contentSets += "completed_date=${sqlValue(effectiveCompleted)}"
            } else {
                effectiveCompleted = null
                contentSets += "completed_date=NULL"
            }
        }

        val dueProvided = values.containsKey(Tasks.DUE)
        val dueValue = if (dueProvided) values.getAsLong(Tasks.DUE) else null
        if (dueProvided)
            contentSets += if (dueValue != null) "due_date=${sqlValue(dueValue)}" else "due_date=NULL"

        val allDayProvided = values.containsKey(Tasks.IS_ALLDAY) && values.get(Tasks.IS_ALLDAY) != null
        val allDayValue: Boolean? = if (allDayProvided) {
            val v = if ((values.getAsInteger(Tasks.IS_ALLDAY) ?: 0) != 0) 1 else 0
            contentSets += "is_all_day=$v"
            v != 0
        } else null

        val tzProvided = values.containsKey(Tasks.TZ)
        val tzValue = if (tzProvided) values.getAsString(Tasks.TZ) else null
        if (tzProvided && tzValue != null) contentSets += "time_zone=${sqlValue(tzValue)}"
        // All-day todos don't carry a wall-clock zone; keep vivo's snapshot
        // convention (`UTC`) when the sync layer clears TZ for an all-day value.
        if (allDayProvided && allDayValue == true && tzValue == null)
            contentSets += "time_zone='UTC'"

        values.getAsString(Tasks._UID)?.let { contentSets += "_sync_id=${sqlValue(it)}" }

        // sync engine bookkeeping (does not change the row content)
        values.getAsString(Tasks._SYNC_ID)?.let { bookkeepingSets += "sync_data5=${sqlValue(it)}" }
        values.getAsString(Tasks.SYNC1)?.let { bookkeepingSets += "sync_data6=${sqlValue(it)}" }
        values.getAsString(Tasks.SYNC2)?.let { bookkeepingSets += "sync_data7=${sqlValue(it)}" }
        values.getAsLong(Tasks.LIST_ID)?.let { bookkeepingSets += "sync_data8=${sqlValue(it)}" }
        values.getAsInteger(Tasks.SYNC_VERSION)?.let { bookkeepingSets += "sync_version=${sqlValue(it)}" }
        // NOTE: we intentionally never touch the vivo `dirty` column – it belongs
        // to vivo's own cloud sync. Our dirty state lives in sync_data9.

        val dateRelevant = dueProvided || allDayProvided || (tzProvided && tzValue != null)
        var instanceSql = ""
        if (contentSets.isNotEmpty()) {
            if (dateRelevant) {
                val existing = readTodoInstanceState(context, id) ?: return ""
                val effectiveDue = if (dueProvided) dueValue else existing.due
                val effectiveAllDay = allDayValue ?: existing.allDay
                val effectiveTz = when {
                    tzValue != null -> tzValue
                    allDayValue == true -> "UTC"
                    else -> existing.timeZone ?: "UTC"
                }
                val finalStatus = effectiveStatus ?: existing.status
                val finalCompleted = if (statusProvided) effectiveCompleted else existing.completed
                instanceSql = instanceUpdateSql(
                    id = id,
                    due = effectiveDue,
                    allDay = effectiveAllDay,
                    timeZone = effectiveTz,
                    calendarId = existing.calendarId,
                    status = finalStatus,
                    completed = finalCompleted
                )
            } else if (statusProvided) {
                val existing = readTodoInstanceState(context, id) ?: return ""
                instanceSql = instanceUpdateSql(
                    id = id,
                    due = existing.due,
                    allDay = existing.allDay,
                    timeZone = existing.timeZone,
                    calendarId = existing.calendarId,
                    status = effectiveStatus ?: existing.status,
                    completed = effectiveCompleted
                )
            }
        }

        val sets = mutableListOf<String>()
        sets += contentSets
        sets += bookkeepingSets

        if (contentSets.isNotEmpty()) {
            // content updates: refresh modified and confirm the new state,
            // so a downloaded change is not re-uploaded as a local change (echo)
            sets += "modified=$nowMs"
            sets += "sync_data9=$nowMs"
        } else if (values.getAsInteger(Tasks._DIRTY) == 0) {
            // sync-engine confirmation only (clearDirty): confirm the CURRENT row
            // state. SQLite evaluates all SETs against the old row snapshot,
            // so `sync_data9=modified` takes the unchanged modified value.
            sets += "sync_data9=modified"
        }
        if (sets.isEmpty())
            return ""   // nothing to do

        return "BEGIN IMMEDIATE;UPDATE Todos SET ${sets.joinToString()} WHERE _id=$id;" +
                instanceSql +
                "COMMIT;"
    }

    /**
     * Soft-delete: one statement, cascade cleanup handled by vivo's triggers
     * (`todos_cascade_soft_delete`, `todoinstances_cleanup`, …).
     */
    fun softDelete(id: Long): String =
        "UPDATE Todos SET deleted=1, dirty=1, modified=$nowMs WHERE _id=$id AND deleted=0;"

    /** SQL literal for NULL-safe UID lookup used by the sync engine. */
    fun selectUidLiteral(uid: String): String = sqlValue(uid)

}
