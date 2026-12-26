/*
 * Copyright © All Contributors. See LICENSE and AUTHORS in the root directory for details.
 */

package at.bitfire.davdroid.vivotodo

import android.content.ContentProvider
import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.content.UriMatcher
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import at.bitfire.davdroid.vivotodo.VivoDb.runSql
import org.dmfs.tasks.contract.TaskContract
import org.dmfs.tasks.contract.TaskContract.Tasks
import org.json.JSONObject
import java.util.logging.Level
import java.util.logging.Logger

/**
 * OpenTasks-contract ContentProvider that DAVx5's task sync engine talks to
 * (see doc/vivo-todo-sync/). It bridges to vivo's system todos:
 *
 *  - `tasklists` are virtual rows persisted in SharedPreferences. vivo's
 *    `Todos` table has no list concept; every virtual list maps to the same
 *    physical store, and a task's list membership is kept in `sync_data8`.
 *  - `tasks` are rows of the `Todos` table, accessed through root sqlite3
 *    (see [VivoDb]). Column mapping lives in [VivoSchema].
 *  - `properties` (categories, alarms, unknown properties, …) are accepted
 *    but not persisted in P1 (their content would be lost on upload).
 *
 * Column semantics that matter to the sync engine:
 *  - contract `_dirty` is derived: vivo `dirty != 0 AND deleted = 0`
 *    (soft-deleted rows must not be re-uploaded as new content);
 *    `_deleted` is vivo `deleted != 0`.
 *  - `_uid` is the CalDAV UID (vivo `_sync_id`), `_sync_id` is the server
 *    resource file name (vivo `sync_data5`).
 */
class VivoTodoProvider : ContentProvider() {

    companion object {
        const val AUTHORITY = "at.bitfire.davdroid.vivotodo"

        private const val TASKLISTS = 1
        private const val TASKLISTS_ID = 2
        private const val TASKS = 3
        private const val TASKS_ID = 4
        private const val PROPERTIES = 5
        private const val PROPERTIES_ID = 6
        private const val SYNCSTATE = 7

        private val uriMatcher = UriMatcher(UriMatcher.NO_MATCH).apply {
            addURI(AUTHORITY, "tasklists", TASKLISTS)
            addURI(AUTHORITY, "tasklists/#", TASKLISTS_ID)
            addURI(AUTHORITY, "tasks", TASKS)
            addURI(AUTHORITY, "tasks/#", TASKS_ID)
            addURI(AUTHORITY, "properties", PROPERTIES)
            addURI(AUTHORITY, "properties/#", PROPERTIES_ID)
            addURI(AUTHORITY, "syncstate", SYNCSTATE)
        }

        private const val PREFS = "vivotodo_lists"
        private const val KEY_NEXT_ID = "next_list_id"
        private const val KEY_LIST_PREFIX = "list_"

        /**
         * Account whose task lists were queried last, i.e. the account that is
         * currently being synchronized. Used to resolve the list membership of
         * tasks that vivo created (they have none), see [defaultListId].
         */
        private const val KEY_ACTIVE_ACCOUNT = "active_account"

        /** Known-row bookkeeping for tombstones: uid -> {file, list, title}. */
        private const val KNOWN_PREFS = "vivotodo_known_rows"

        private val logger = Logger.getLogger(VivoTodoProvider::class.java.name)
    }

    private lateinit var appContext: Context

    override fun onCreate(): Boolean {
        appContext = context?.applicationContext ?: return false
        return true
    }

    override fun getType(uri: Uri): String = when (uriMatcher.match(uri)) {
        TASKLISTS -> "vnd.android.cursor.dir/vnd.$AUTHORITY.tasklist"
        TASKLISTS_ID -> "vnd.android.cursor.item/vnd.$AUTHORITY.tasklist"
        TASKS -> "vnd.android.cursor.dir/vnd.$AUTHORITY.task"
        TASKS_ID -> "vnd.android.cursor.item/vnd.$AUTHORITY.task"
        PROPERTIES -> "vnd.android.cursor.dir/vnd.$AUTHORITY.property"
        else -> throw IllegalArgumentException("unsupported URI: $uri")
    }


    // ============================ TaskLists (virtual) ============================

    private class ListRow(
        val id: Long,
        val accountName: String,
        val accountType: String,
        val syncId: String?,          // DAVx5 database collection ID
        val url: String?,             // CalDAV collection URL (TaskLists.SYNC1)
        val name: String?,
        val color: Int?,
        val accessLevel: Int?,
        val visible: Int,
        val syncEnabled: Int,
        val owner: String?,
        var syncState: String?        // serialized SyncState (TaskLists.SYNC_VERSION)
    )

    private fun prefs() = appContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    private fun loadLists(): List<ListRow> {
        val out = mutableListOf<ListRow>()
        for ((key, value) in prefs().all)
            if (key.startsWith(KEY_LIST_PREFIX)) {
                try {
                    val json = JSONObject(value.toString())
                    out += ListRow(
                        id = json.getLong("id"),
                        accountName = json.getString("accountName"),
                        accountType = json.getString("accountType"),
                        syncId = json.optString("syncId").takeIf { it.isNotEmpty() },
                        url = json.optString("url").takeIf { it.isNotEmpty() },
                        name = json.optString("name").takeIf { it.isNotEmpty() },
                        color = if (json.isNull("color")) null else json.getInt("color"),
                        accessLevel = if (json.isNull("accessLevel")) null else json.getInt("accessLevel"),
                        visible = json.optInt("visible", 1),
                        syncEnabled = json.optInt("syncEnabled", 1),
                        owner = json.optString("owner").takeIf { it.isNotEmpty() },
                        syncState = json.optString("syncState").takeIf { it.isNotEmpty() }
                    )
                } catch (e: Exception) {
                    logger.log(Level.WARNING, "ignoring corrupt list row $key", e)
                }
            }
        return out.sortedBy { it.id }
    }

    private fun saveList(row: ListRow) {
        val json = JSONObject().put("id", row.id)
            .put("accountName", row.accountName)
            .put("accountType", row.accountType)
            .put("syncId", row.syncId ?: "")
            .put("url", row.url ?: "")
            .put("name", row.name ?: "")
            .put("color", row.color ?: JSONObject.NULL)
            .put("accessLevel", row.accessLevel ?: JSONObject.NULL)
            .put("visible", row.visible)
            .put("syncEnabled", row.syncEnabled)
            .put("owner", row.owner ?: "")
            .put("syncState", row.syncState ?: "")
        prefs().edit().putString(KEY_LIST_PREFIX + row.id, json.toString()).apply()
    }

    private fun deleteListRow(id: Long) {
        prefs().edit().remove(KEY_LIST_PREFIX + id).apply()
    }

    private fun newListId(): Long {
        val next = prefs().getLong(KEY_NEXT_ID, 1)
        prefs().edit().putLong(KEY_NEXT_ID, next + 1).apply()
        return next
    }

    private fun taskListUri(id: Long): Uri =
        ContentUris.withAppendedId(TaskContract.TaskLists.getContentUri(AUTHORITY), id)

    private fun taskUri(id: Long): Uri =
        ContentUris.withAppendedId(Tasks.getContentUri(AUTHORITY), id)

    /** TaskLists columns we serve. */
    private val taskListProjection = arrayOf(
        TaskContract.TaskLists._ID,
        TaskContract.TaskLists.ACCOUNT_NAME,
        TaskContract.TaskLists.ACCOUNT_TYPE,
        TaskContract.TaskLists.LIST_NAME,
        TaskContract.TaskLists.LIST_COLOR,
        TaskContract.TaskListColumns.ACCESS_LEVEL,
        TaskContract.TaskListColumns.VISIBLE,
        TaskContract.TaskListColumns.SYNC_ENABLED,
        TaskContract.TaskListColumns.OWNER,
        TaskContract.TaskLists._SYNC_ID,
        TaskContract.TaskLists.SYNC1,            // collection URL
        TaskContract.TaskLists.SYNC_VERSION      // serialized sync state
    )

    private fun queryTaskLists(uri: Uri, projection: Array<String>?, selection: String?, selectionArgs: Array<String>?): Cursor {
        // DAVx5 queries task lists at the beginning of every tasks sync: use that
        // hook to repair TodoInstances wiped by vivo's own todo sync.
        VivoSchema.repairInstances(appContext)

        val accountName = uri.getQueryParameter(TaskContract.ACCOUNT_NAME)
        val accountType = uri.getQueryParameter(TaskContract.ACCOUNT_TYPE)

        // Remember which account is being synchronized: DAVx5 queries the task
        // lists of an account at the beginning of every tasks sync. Tasks
        // created in the vivo app have no list membership and must be assigned
        // to *this* account's list, see [defaultListId].
        if (!accountName.isNullOrEmpty() && prefs().getString(KEY_ACTIVE_ACCOUNT, null) != accountName) {
            prefs().edit().putString(KEY_ACTIVE_ACCOUNT, accountName).apply()
            logger.info("active tasks account is now $accountName")
        }

        val columns = projection ?: taskListProjection
        val rows = loadLists().filter { row ->
            (accountName == null || row.accountName == accountName) &&
                    (accountType == null || row.accountType == accountType) &&
                    ContractWhere.matches(selection, selectionArgs, ContentValues().apply {
                        put(TaskContract.TaskLists._ID, row.id)
                        put(TaskContract.TaskLists.ACCOUNT_NAME, row.accountName)
                        put(TaskContract.TaskLists.ACCOUNT_TYPE, row.accountType)
                        put(TaskContract.TaskLists.LIST_NAME, row.name)
                        put(TaskContract.TaskLists._SYNC_ID, row.syncId)
                    })
        }

        val cursor = MatrixCursor(columns)
        for (row in rows) {
            cursor.newRow().apply {
                for (col in columns) {
                    when (col) {
                        TaskContract.TaskLists._ID -> add(row.id)
                        TaskContract.TaskLists.ACCOUNT_NAME -> add(row.accountName)
                        TaskContract.TaskLists.ACCOUNT_TYPE -> add(row.accountType)
                        TaskContract.TaskLists.LIST_NAME -> add(row.name)
                        TaskContract.TaskLists.LIST_COLOR -> add(row.color)
                        TaskContract.TaskListColumns.ACCESS_LEVEL -> add(row.accessLevel)
                        TaskContract.TaskListColumns.VISIBLE -> add(row.visible)
                        TaskContract.TaskListColumns.SYNC_ENABLED -> add(row.syncEnabled)
                        TaskContract.TaskListColumns.OWNER -> add(row.owner)
                        TaskContract.TaskLists._SYNC_ID -> add(row.syncId)
                        TaskContract.TaskLists.SYNC1 -> add(row.url)
                        TaskContract.TaskLists.SYNC_VERSION -> add(row.syncState)
                        else -> add(null)
                    }
                }
            }
        }
        return cursor
    }

    private fun insertTaskList(uri: Uri, values: ContentValues): Uri {
        val accountName = values.getAsString(TaskContract.TaskLists.ACCOUNT_NAME)
            ?: uri.getQueryParameter(TaskContract.ACCOUNT_NAME)
            ?: throw IllegalArgumentException("task list insert requires account_name")
        val accountType = values.getAsString(TaskContract.TaskLists.ACCOUNT_TYPE)
            ?: uri.getQueryParameter(TaskContract.ACCOUNT_TYPE)
            ?: throw IllegalArgumentException("task list insert requires account_type")

        val row = ListRow(
            id = newListId(),
            accountName = accountName,
            accountType = accountType,
            syncId = values.getAsString(TaskContract.TaskLists._SYNC_ID),
            url = values.getAsString(TaskContract.TaskLists.SYNC1),
            name = values.getAsString(TaskContract.TaskLists.LIST_NAME),
            color = values.getAsInteger(TaskContract.TaskLists.LIST_COLOR),
            accessLevel = values.getAsInteger(TaskContract.TaskListColumns.ACCESS_LEVEL),
            visible = values.getAsInteger(TaskContract.TaskListColumns.VISIBLE) ?: 1,
            syncEnabled = values.getAsInteger(TaskContract.TaskListColumns.SYNC_ENABLED) ?: 1,
            owner = values.getAsString(TaskContract.TaskListColumns.OWNER),
            syncState = values.getAsString(TaskContract.TaskLists.SYNC_VERSION)
        )
        saveList(row)
        logger.info("created virtual task list #${row.id} for $accountName (collectionSyncId=${row.syncId})")
        return taskListUri(row.id)
    }

    private fun updateTaskList(id: Long, values: ContentValues): Int {
        val existing = loadLists().firstOrNull { it.id == id } ?: return 0
        val updated = ListRow(
            id = existing.id,
            accountName = values.getAsString(TaskContract.TaskLists.ACCOUNT_NAME) ?: existing.accountName,
            accountType = values.getAsString(TaskContract.TaskLists.ACCOUNT_TYPE) ?: existing.accountType,
            syncId = values.getAsString(TaskContract.TaskLists._SYNC_ID) ?: existing.syncId,
            url = values.getAsString(TaskContract.TaskLists.SYNC1) ?: existing.url,
            name = values.getAsString(TaskContract.TaskLists.LIST_NAME) ?: existing.name,
            color = values.getAsInteger(TaskContract.TaskLists.LIST_COLOR) ?: existing.color,
            accessLevel = values.getAsInteger(TaskContract.TaskListColumns.ACCESS_LEVEL) ?: existing.accessLevel,
            visible = values.getAsInteger(TaskContract.TaskListColumns.VISIBLE) ?: existing.visible,
            syncEnabled = values.getAsInteger(TaskContract.TaskListColumns.SYNC_ENABLED) ?: existing.syncEnabled,
            owner = values.getAsString(TaskContract.TaskListColumns.OWNER) ?: existing.owner,
            syncState = values.getAsString(TaskContract.TaskLists.SYNC_VERSION) ?: existing.syncState
        )
        saveList(updated)
        return 1
    }

    private fun deleteTaskList(id: Long): Int {
        val lists = loadLists()
        if (lists.none { it.id == id }) return 0
        // soft-delete all tasks of this list (vivo semantics: keep the rows, but
        // hidden); cascade handled by vivo's triggers
        try {
            runSql(appContext, "UPDATE Todos SET deleted=1, dirty=1, modified=strftime('%s','now')*1000" +
                    " WHERE deleted=0 AND sync_data8='$id';")
        } catch (e: Exception) {
            logger.log(Level.WARNING, "could not delete tasks of list $id", e)
        }
        deleteListRow(id)
        return 1
    }


    // ============================ Tasks (Todos table) ============================

    /** Contract columns we serve for tasks. */
    private val taskProjection = arrayOf(
        Tasks._ID, Tasks.LIST_ID, Tasks.TITLE, Tasks.DESCRIPTION, Tasks.LOCATION,
        Tasks.PRIORITY, Tasks.STATUS, Tasks.DUE, Tasks.COMPLETED, Tasks.CREATED,
        Tasks.LAST_MODIFIED, Tasks.TZ, Tasks._UID, Tasks._SYNC_ID, Tasks.SYNC1,
        Tasks.SYNC2, Tasks.SYNC_VERSION, Tasks._DIRTY, Tasks._DELETED,
        Tasks.IS_CLOSED, Tasks.IS_ALLDAY
    )

    /**
     * The task list that vivo-created tasks (which have no list membership of
     * their own) belong to.
     *
     * vivo has one flat todo store, but DAVx5 synchronizes per account and
     * collection, and every task query is restricted to one list
     * (`list_id=?`). Assigning such tasks to the wrong list makes them
     * invisible to the account that is syncing – they are then never uploaded.
     * Therefore the list of the account that is currently being synchronized
     * wins; if that is unknown, the newest list bound to a collection is used.
     */
    private fun defaultListId(lists: List<ListRow>): Long {
        val bound = lists.filter { it.syncId != null }
        val active = prefs().getString(KEY_ACTIVE_ACCOUNT, null)
        val preferred = bound
            .filter { active == null || it.accountName == active }
            .ifEmpty { bound }
        return preferred.maxByOrNull { it.id }?.id
            ?: lists.firstOrNull()?.id
            ?: 1L
    }

    /** All (including soft-deleted) todos, with the sync engine's derived columns. */
    private fun allTaskRows(): List<ContentValues> {
        VivoSchema.verify(appContext)
        val lists = loadLists()
        val validListIds = lists.map { it.id }.toSet()
        // tasks that vivo itself created have no list membership; they belong
        // to the list of the account that is being synchronized (see above)
        val defaultListId = defaultListId(lists)
        val result = mutableListOf<ContentValues>()
        val rows = runSql(appContext,
            "SELECT ${VivoSchema.COLUMNS.joinToString()} FROM Todos;")
        val seen = mutableSetOf<String>()
        for (json in rows) {
            // sqlite3 -json objects have column names as keys (order not guaranteed)
            val values = VivoSchema.COLUMNS.map { col ->
                if (json.isNull(col)) null else json.optString(col)
            }
            val row = taskRowToContentValues(VivoSchema.COLUMNS, values, defaultListId)
            // a membership of a list that no longer exists (account removed)
            // would make the task invisible to every account
            val explicitList = row.getAsLong(Tasks.LIST_ID)
            if (explicitList == null || explicitList !in validListIds)
                row.put(Tasks.LIST_ID, defaultListId)
            result += row
            row.getAsString(Tasks._UID)?.let { seen += it }
        }
        reconcileDeletedRows(result, seen)
        return result
    }

    /**
     * vivo deletes tasks physically (no deleted=1 rows remain), which is why
     * the sync engine's soft-delete detection never sees them. We keep the set
     * of known UIDs in the Provider's preferences; UIDs that have vanished from
     * the table are turned into tombstone rows (deleted=1) so that the sync
     * engine can propagate the deletion to the server. Once the deletion has
     * been uploaded, the engine calls back into [delete], which removes the
     * tombstone row (see [deleteTaskRow]).
     */
    private fun reconcileDeletedRows(currentRows: MutableList<ContentValues>, seenUids: Set<String>) {
        val knownPrefs = appContext.getSharedPreferences(KNOWN_PREFS, Context.MODE_PRIVATE)
        val known: JSONObject = try {
            JSONObject(knownPrefs.getString("known", "{}") ?: "{}")
        } catch (e: Exception) {
            JSONObject()
        }

        // insert tombstones for rows that vanished since the last query
        val nowExpr = "strftime('%s','now')*1000"
        val calExpr = "COALESCE(" +
                "(SELECT _id FROM Calendars WHERE account_name='${VivoSchema.VIVO_CALENDAR_ACCOUNT}' AND deleted=0 ORDER BY _id LIMIT 1)," +
                "(SELECT calendar_id FROM Todos WHERE deleted=0 ORDER BY _id DESC LIMIT 1)," +
                "(SELECT _id FROM Calendars WHERE deleted=0 ORDER BY _id LIMIT 1))"
        val insertions = StringBuilder()
        val newTombstones = mutableListOf<ContentValues>()
        for (uid in known.keys()) {
            if (uid in seenUids) continue
            val info = known.optJSONObject(uid) ?: continue
            val file = info.optString("file").takeIf { it.isNotEmpty() }
            val listId = info.optLong("list", -1L)
            val titleLiteral = info.optString("title", "").replace("'", "''")
            val fileLiteral = if (file != null) "'" + file.replace("'", "''") + "'" else "NULL"
            val listLiteral = if (listId > 0) listId.toString() else "NULL"
            // re-insert as a tombstone so that the sync engine picks it up as deleted
            insertions.append(
                "INSERT INTO Todos (title, calendar_id, status, sort_order, is_all_day," +
                        " created, modified, deleted, _sync_id, dirty, sync_data5, sync_data8)" +
                        " VALUES ('$titleLiteral', $calExpr," +
                        " 0, 0, 1, $nowExpr, $nowExpr, 1, '$uid', 0," +
                        " $fileLiteral, $listLiteral);\n")
            val row = ContentValues()
            row.put(Tasks._UID, uid)
            row.put(Tasks._SYNC_ID, file)
            row.put(Tasks.LIST_ID, listId.takeIf { it > 0 })
            row.put(Tasks._DELETED, 1)
            row.put(Tasks._DIRTY, 0)
            newTombstones += row
        }
        if (insertions.isNotEmpty()) {
            try {
                runSql(appContext, insertions.toString())
            } catch (e: Exception) {
                // never block normal synchronization because of tombstone
                // bookkeeping; keep the previous known set and retry next time
                logger.log(Level.WARNING, "could not insert ${newTombstones.size} tombstone(s); will retry", e)
                return
            }
            // The sync engine identifies rows by `Tasks._ID`. Without the real
            // row id, the newly synthesized tombstones would be dropped from
            // *this* sync pass and the deletion would only be uploaded on the
            // next sync. Read back the ids that sqlite assigned.
            try {
                val uidLiterals = newTombstones.joinToString(",") { row ->
                    "'" + (row.getAsString(Tasks._UID) ?: "").replace("'", "''") + "'"
                }
                val idRows = runSql(appContext,
                    "SELECT _id, _sync_id FROM Todos WHERE deleted=1 AND _sync_id IN ($uidLiterals);")
                val idByUid = idRows.associate { it.optString("_sync_id") to it.optLong("_id") }
                for (row in newTombstones) {
                    val uid = row.getAsString(Tasks._UID) ?: continue
                    val id = idByUid[uid]
                    if (id != null && id > 0) row.put(Tasks._ID, id)
                }
            } catch (e: Exception) {
                logger.log(Level.WARNING, "could not read tombstone row ids; deletion will be uploaded on next sync", e)
            }
            currentRows += newTombstones
            logger.info("inserted ${newTombstones.size} tombstone(s) for physically deleted todos: " +
                    newTombstones.joinToString { it.getAsString(Tasks._UID) ?: "?" })
        }

        // remember all rows currently in the table (incl. tombstones) as known
        val newKnown = JSONObject()
        for (row in currentRows) {
            val uid = row.getAsString(Tasks._UID) ?: continue
            val file = row.getAsString(Tasks._SYNC_ID)
            newKnown.put(uid, JSONObject()
                .put("file", file ?: "")
                .put("list", row.getAsLong(Tasks.LIST_ID) ?: -1L)
                .put("title", row.getAsString(Tasks.TITLE) ?: ""))
        }
        knownPrefs.edit().putString("known", newKnown.toString()).apply()
    }

    private fun taskRowToContentValues(vivoColumns: Array<String>, values: List<String?>, defaultListId: Long): ContentValues {
        val row = ContentValues()
        for ((idx, vivoCol) in vivoColumns.withIndex()) {
            val raw = values.getOrNull(idx)?.takeIf { it.isNotEmpty() }
            when (vivoCol) {
                "_id" -> row.put(Tasks._ID, raw?.toLong())
                "title" -> row.put(Tasks.TITLE, raw)
                "description" -> row.put(Tasks.DESCRIPTION, raw)
                "location" -> row.put(Tasks.LOCATION, raw)
                "priority" -> row.put(Tasks.PRIORITY, raw?.toIntOrNull())
                "status" -> row.put(Tasks.STATUS, raw?.let { VivoSchema.statusFromVivo(it.toLong()) }?.toInt())
                "due_date" -> row.put(Tasks.DUE, raw?.toLong())
                "completed_date" -> row.put(Tasks.COMPLETED, raw?.toLong())
                "created" -> row.put(Tasks.CREATED, raw?.toLong())
                "modified" -> row.put(Tasks.LAST_MODIFIED, raw?.toLong())
                "_sync_id" -> row.put(Tasks._UID, raw)
                "dirty" -> {
                    // Our dirty state is "content changed since last confirmed sync":
                    // modified differs from the sync_data9 snapshot. We deliberately do
                    // NOT use vivo's own dirty bit (managed by vivo cloud sync).
                    // Rows without a snapshot (e.g. created in the vivo app) count as dirty.
                    val modified = values.getOrNull(vivoColumns.indexOf("modified"))?.toLongOrNull()
                    val confirmed = values.getOrNull(vivoColumns.indexOf("sync_data9"))?.toLongOrNull()
                    val deleted = values.getOrNull(vivoColumns.indexOf("deleted"))?.toIntOrNull() ?: 0
                    val isDirty = (confirmed == null || modified != confirmed) && deleted == 0
                    row.put(Tasks._DIRTY, if (isDirty) 1 else 0)
                }
                "deleted" -> row.put(Tasks._DELETED, raw?.toIntOrNull() ?: 0)
                "sync_data5" -> row.put(Tasks._SYNC_ID, raw)
                "sync_data6" -> row.put(Tasks.SYNC1, raw)
                "sync_data7" -> row.put(Tasks.SYNC2, raw?.toIntOrNull())
                "sync_data8" -> row.put(Tasks.LIST_ID, raw?.toLong() ?: defaultListId)
                "sync_data9" -> { /* internal snapshot, not exposed as a contract column */ }
                "sync_version" -> row.put(Tasks.SYNC_VERSION, raw?.toIntOrNull())
                "is_all_day" -> row.put(Tasks.IS_ALLDAY, raw?.toIntOrNull())
                "time_zone" -> row.put(Tasks.TZ, raw)
            }
        }
        // derived columns that need cross-column context
        val status = row.getAsInteger(Tasks.STATUS)
        row.put(Tasks.IS_CLOSED, if (status == Tasks.STATUS_COMPLETED || status == Tasks.STATUS_CANCELLED) 1 else 0)
        return row
    }

    private fun fillTaskCursor(rows: List<ContentValues>, projection: Array<String>?): Cursor {
        val columns = projection ?: taskProjection
        val cursor = MatrixCursor(columns)
        for (row in rows) {
            cursor.newRow().apply {
                for (col in columns) {
                    when (val value = row.get(col)) {
                        null -> add(null)
                        is String, is Int, is Long -> add(value)
                        else -> add(value.toString())
                    }
                }
            }
        }
        return cursor
    }

    private fun queryTasks(uri: Uri, projection: Array<String>?, selection: String?, selectionArgs: Array<String>?): Cursor {
        val all = allTaskRows()
        val matched = all.filter { row -> ContractWhere.matches(selection, selectionArgs, row) }
        logger.info("vivo task query: selection=[$selection] args=[${selectionArgs?.joinToString(",")}] -> " +
                "matched ${matched.size}/${all.size}: " +
                matched.joinToString { row ->
                    "id=${row.getAsLong(Tasks._ID)}(dirty=${row.getAsInteger(Tasks._DIRTY)},list=${row.getAsLong(Tasks.LIST_ID)})"
                })
        return fillTaskCursor(matched, projection)
    }

    private fun insertTask(uri: Uri, values: ContentValues): Uri {
        val sql = VivoSchema.insert(appContext, values)
        val rows = runSql(appContext, sql)
        // the trailing statement is "SELECT last_insert_rowid()"; its JSON object
        // has exactly one key (the expression text) with the new row id
        val id = rows.lastOrNull()?.let { row ->
            val key = row.keys().next()
            row.opt(key)?.toString()?.toLongOrNull()
        } ?: throw IllegalStateException("could not determine inserted todo row id")
        logger.fine("inserted todo #$id (uid=${values.getAsString(Tasks._UID)})")
        notifyChange(uri)
        return taskUri(id)
    }

    private fun updateTaskRow(id: Long, values: ContentValues) {
        val sql = VivoSchema.update(appContext, id, values)
        if (sql.isNotEmpty()) {
            runSql(appContext, sql)
            notifyChange(taskUri(id))
            notifyChange(Tasks.getContentUri(AUTHORITY))
        }
    }

    private fun updateTasks(selection: String?, selectionArgs: Array<String>?, values: ContentValues): Int {
        val matching = allTaskRows()
            .filter { row -> ContractWhere.matches(selection, selectionArgs, row) }
        for (row in matching)
            updateTaskRow(row.getAsLong(Tasks._ID)!!, values)
        return matching.size
    }

    private fun deleteTaskRow(id: Long) {
        // If the row is a tombstone (already deleted=1), the sync engine has
        // just finished uploading the deletion to the server – remove it
        // completely and forget it, otherwise it would be re-inserted as a
        // tombstone on the next reconciliation.
        val existing = runSql(appContext, VivoSchema.selectAnyById(id))
        val alreadyDeleted = existing.isNotEmpty() &&
                existing.first().optString("deleted") == "1"
        if (alreadyDeleted) {
            runSql(appContext, "DELETE FROM Todos WHERE _id=$id;")
            val uid = existing.first().optString("_sync_id")
            if (uid.isNotEmpty()) {
                val knownPrefs = appContext.getSharedPreferences(KNOWN_PREFS, Context.MODE_PRIVATE)
                val known = try {
                    JSONObject(knownPrefs.getString("known", "{}") ?: "{}")
                } catch (e: Exception) {
                    JSONObject()
                }
                known.remove(uid)
                knownPrefs.edit().putString("known", known.toString()).apply()
            }
            logger.info("removed tombstone #$id (uid=$uid) after the deletion was uploaded")
        } else
            runSql(appContext, VivoSchema.softDelete(id))
    }

    private fun deleteTasks(selection: String?, selectionArgs: Array<String>?): Int {
        val matching = allTaskRows()
            .filter { row -> ContractWhere.matches(selection, selectionArgs, row) }
        for (row in matching)
            deleteTaskRow(row.getAsLong(Tasks._ID)!!)
        return matching.size
    }

    private fun notifyChange(uri: Uri) {
        try {
            @Suppress("DEPRECATION")
            appContext.contentResolver.notifyChange(uri, null, false)
        } catch (ignored: Exception) {
        }
    }


    // ============================ ContentProvider interface ============================

    override fun query(uri: Uri, projection: Array<String>?, selection: String?, selectionArgs: Array<String>?, sortOrder: String?): Cursor =
        wrap(uri) {
            when (uriMatcher.match(uri)) {
                TASKLISTS, TASKLISTS_ID -> queryTaskLists(uri, projection, selection, selectionArgs)
                TASKS -> queryTasks(uri, projection, selection, selectionArgs)
                TASKS_ID -> {
                    val id = ContentUris.parseId(uri)
                    queryTasks(uri, projection, "${Tasks._ID}=?", arrayOf(id.toString()))
                }
                PROPERTIES, PROPERTIES_ID, SYNCSTATE -> MatrixCursor(arrayOf("_id"))
                else -> throw IllegalArgumentException("unsupported URI: $uri")
            }
        }

    override fun insert(uri: Uri, values: ContentValues?): Uri =
        wrap(uri) {
            val v = values ?: ContentValues()
            when (uriMatcher.match(uri)) {
                TASKLISTS -> insertTaskList(uri, v)
                TASKS -> insertTask(uri, v)
                PROPERTIES -> TaskContract.Properties.getContentUri(AUTHORITY)
                    .buildUpon().appendPath("1").build()   // accepted, but not persisted in P1
                SYNCSTATE -> uri
                else -> throw IllegalArgumentException("unsupported URI: $uri")
            }
        }

    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<String>?): Int =
        wrap(uri) {
            val v = values ?: ContentValues()
            when (uriMatcher.match(uri)) {
                TASKLISTS_ID -> updateTaskList(ContentUris.parseId(uri), v)
                TASKS -> updateTasks(selection, selectionArgs, v)
                TASKS_ID -> {
                    val id = ContentUris.parseId(uri)
                    updateTaskRow(id, v)
                    1
                }
                PROPERTIES, PROPERTIES_ID, SYNCSTATE -> 0
                else -> throw IllegalArgumentException("unsupported URI: $uri")
            }
        }

    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<String>?): Int =
        wrap(uri) {
            when (uriMatcher.match(uri)) {
                TASKLISTS_ID -> deleteTaskList(ContentUris.parseId(uri))
                TASKS -> deleteTasks(selection, selectionArgs)
                TASKS_ID -> {
                    val id = ContentUris.parseId(uri)
                    deleteTaskRow(id)
                    1
                }
                PROPERTIES, PROPERTIES_ID, SYNCSTATE -> 0
                else -> throw IllegalArgumentException("unsupported URI: $uri")
            }
        }

    /** Converts storage errors into runtime exceptions the sync engine will catch. */
    private fun <T> wrap(uri: Uri, block: () -> T): T = try {
        // app-side kill switch (设置 → 应用权限 → Root 权限管理): while the user
        // turned root usage off in the app, we must not spawn su processes at all
        if (VivoDb.isRootDisabled(appContext))
            throw VivoTodoException("root usage is disabled in the app settings")
        block()
    } catch (e: VivoTodoException) {
        throw IllegalStateException("vivo todo storage: ${e.message}", e)
    } catch (e: IllegalStateException) {
        throw e
    } catch (e: IllegalArgumentException) {
        throw e
    }

}

/**
 * Minimal SQL-where evaluator for the selections DAVx5 actually issues
 * (verified against DAVx5 source, see doc/vivo-todo-sync/02):
 *
 *  - `(1) AND list_id=?`                                  (count all)
 *  - `(_deleted) AND list_id=?`                           (find deleted)
 *  - `(_dirty AND NOT _deleted) AND list_id=?`            (count modified)
 *  - `(_dirty) AND list_id=?`                             (find dirty)
 *  - `(_sync_id=?) AND list_id=?`                         (find by file name)
 *  - `list_id=? AND _dirty=0`                             (mark not dirty)
 *  - `list_id=? AND NOT _dirty AND sync2=?`               (remove not-dirty-marked)
 *  - `list_id=?`                                          (forget etags)
 *
 * Supports: parentheses, AND/OR/NOT, `column=?`, bare boolean columns,
 * `?`-binding from selectionArgs and integer literals. Unknown columns
 * evaluate to *false* (fail closed: an update/delete on an unknown column
 * must not touch more rows than intended).
 */
internal object ContractWhere {

    fun matches(selection: String?, args: Array<String>?, row: ContentValues): Boolean {
        if (selection.isNullOrBlank()) return true
        return try {
            val tokens = tokenize(selection)
            val parser = Parser(tokens, args ?: arrayOf(), row)
            val result = parser.parseExpression()
            parser.expectEnd()
            result
        } catch (e: Exception) {
            Logger.getLogger(ContractWhere::class.java.name)
                .log(Level.WARNING, "selection could not be evaluated, failing closed: $selection", e)
            false
        }
    }

    private class Parser(
        private val tokens: List<String>,
        private val args: Array<String>,
        private val row: ContentValues
    ) {
        private var pos = 0
        private var argIndex = 0

        fun expectEnd() {
            if (pos != tokens.size) throw IllegalArgumentException("unexpected trailing tokens")
        }

        fun parseExpression(): Boolean = parseOr()

        private fun parseOr(): Boolean {
            var left = parseAnd()
            while (peek()?.equals("OR", ignoreCase = true) == true) {
                next()
                val right = parseAnd()
                left = left || right
            }
            return left
        }

        private fun parseAnd(): Boolean {
            var left = parseNot()
            while (peek()?.equals("AND", ignoreCase = true) == true) {
                next()
                val right = parseNot()
                left = left && right
            }
            return left
        }

        private fun parseNot(): Boolean {
            if (peek()?.equals("NOT", ignoreCase = true) == true) {
                next()
                return !parseNot()
            }
            return parsePrimary()
        }

        private fun parsePrimary(): Boolean {
            val token = next()
            return when {
                token == "(" -> {
                    val result = parseOr()
                    if (next() != ")") throw IllegalArgumentException("expected )")
                    result
                }
                token == "?" -> throw IllegalArgumentException("bare ? is not a boolean")
                // column = value
                peek() == "=" -> {
                    next()
                    val valueToken = next()
                    val expected: String? = when (valueToken) {
                        "?" -> {
                            if (argIndex >= args.size) throw IllegalArgumentException("not enough selection args")
                            args[argIndex++]
                        }
                        else -> valueToken.trim('\'')
                    }
                    val actual = columnValue(token)
                    actual != null && actual == expected
                }
                // column IS [NOT] NULL  (used by DmfsRecurringTaskList to select
                // main tasks: "original_instance_id IS NULL")
                peek()?.equals("IS", ignoreCase = true) == true -> {
                    next()   // IS
                    val negated = peek()?.equals("NOT", ignoreCase = true) == true
                    if (negated) next()
                    val what = next()
                    if (!what.equals("NULL", ignoreCase = true))
                        throw IllegalArgumentException("only IS [NOT] NULL is supported")
                    val isNull = columnValue(token) == null
                    if (negated) !isNull else isNull
                }
                else -> {
                    // bare column = boolean truthiness; integer literal = constant
                    if (token.toIntOrNull() != null)
                        token.toIntOrNull() != 0
                    else {
                        val actual = columnValue(token)
                        actual != null && actual != "0" && actual.isNotEmpty()
                    }
                }
            }
        }

        private fun columnValue(column: String): String? {
            val value = row.get(column)
            return value?.toString()
        }

        private fun peek(): String? = tokens.getOrNull(pos)

        private fun next(): String {
            val token = tokens.getOrNull(pos)
                ?: throw IllegalArgumentException("unexpected end of selection")
            pos++
            return token
        }
    }

    private fun tokenize(selection: String): List<String> {
        val tokens = mutableListOf<String>()
        var i = 0
        while (i < selection.length) {
            val c = selection[i]
            when {
                c.isWhitespace() -> i++
                c == '(' -> { tokens += "("; i++ }
                c == ')' -> { tokens += ")"; i++ }
                c == '?' -> { tokens += "?"; i++ }
                c == '=' -> { tokens += "="; i++ }
                c == '\'' -> {
                    val end = selection.indexOf('\'', i + 1)
                    if (end < 0) throw IllegalArgumentException("unterminated string literal")
                    tokens += selection.substring(i, end + 1)
                    i = end + 1
                }
                c.isLetterOrDigit() || c == '_' || c == '-' || c == '.' -> {
                    var j = i
                    while (j < selection.length &&
                        (selection[j].isLetterOrDigit() || selection[j] == '_' || selection[j] == '-' || selection[j] == '.')
                    ) j++
                    tokens += selection.substring(i, j)
                    i = j
                }
                else -> throw IllegalArgumentException("unexpected character '$c' in selection")
            }
        }
        return tokens
    }

}
