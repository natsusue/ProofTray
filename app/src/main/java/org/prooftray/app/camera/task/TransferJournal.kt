package org.prooftray.app.camera.task

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import android.util.Log
import java.io.File
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject

internal data class RestoredTransfers(val tasks: List<TransferTask>, val invalidRecords: Int = 0)

internal interface TransferPersistence {
    fun load(): RestoredTransfers
    fun save(tasks: List<TransferTask>)
    fun update(task: TransferTask, tasks: List<TransferTask>) = save(tasks)
}

/** The camera process is the only writer. Version 3 keeps the old table and file untouched for recovery. */
internal class TransferJournal(context: Context, private val readLegacy: (JSONObject) -> TransferTask) : TransferPersistence {
    private val legacyFile = File(context.filesDir, "camera-downloads.json")
    private val helper = object : SQLiteOpenHelper(context.applicationContext, "camera-downloads.db", null, 3) {
        override fun onCreate(db: SQLiteDatabase) {
            db.execSQL("CREATE TABLE IF NOT EXISTS journal_meta (name TEXT PRIMARY KEY)")
            db.execSQL("CREATE TABLE IF NOT EXISTS transfer_tasks (id TEXT PRIMARY KEY, ordinal INTEGER NOT NULL, payload TEXT NOT NULL)")
        }

        override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) = onCreate(db)
    }
    private data class Stored(val ordinal: Int, val task: TransferTask)
    private val persisted = mutableMapOf<String, Stored>()

    private fun marked(db: SQLiteDatabase, name: String): Boolean =
        db.rawQuery("SELECT 1 FROM journal_meta WHERE name=?", arrayOf(name)).use { it.moveToFirst() }

    private fun migrate(db: SQLiteDatabase) {
        if (marked(db, "transfers-v3")) return
        db.beginTransaction()
        try {
            if (marked(db, "transfers-v3")) return
            val seen = hashSetOf<String>()
            var invalid = 0
            var ordinal = 0
            fun importRow(id: String?, payload: String) {
                val task = decode(id, payload, readLegacy)
                if (task == null || !seen.add(task.id)) {
                    invalid++
                    return
                }
                // A storage failure must roll back the marker and every imported row together.
                insert(db, task, ordinal++)
            }
            val hasTable = db.rawQuery("SELECT 1 FROM sqlite_master WHERE type='table' AND name='tasks'", null).use { it.moveToFirst() }
            if (hasTable) {
                db.rawQuery("SELECT id, payload FROM tasks ORDER BY ordinal", null).use { rows ->
                    while (rows.moveToNext()) importRow(rows.getString(0), rows.getString(1))
                }
            }
            if (ordinal == 0 && invalid == 0 && !marked(db, "legacy-migrated") && legacyFile.isFile) {
                val old = try { JSONArray(legacyFile.readText()) } catch (_: JSONException) { invalid++; JSONArray() }
                for (i in 0 until old.length()) importRow(null, old.opt(i).toString())
            }
            if (invalid != 0) db.execSQL("INSERT INTO journal_meta(name) VALUES (?)", arrayOf("invalid-v3:$invalid"))
            db.execSQL("INSERT INTO journal_meta(name) VALUES ('transfers-v3')")
            db.setTransactionSuccessful()
        } finally { db.endTransaction() }
    }

    private fun decode(id: String?, payload: String, read: (JSONObject) -> TransferTask): TransferTask? = try {
        read(JSONObject(payload)).also { require(id == null || id == it.id) }
    } catch (error: Exception) {
        // Do not log identifiers, photos or the JSON. The source row stays in its original table.
        Log.w("ProofTray.Import", "Unreadable transfer record: ${error.javaClass.simpleName}")
        null
    }

    override fun load(): RestoredTransfers {
        val db = helper.writableDatabase
        migrate(db)
        var invalid = db.rawQuery("SELECT name FROM journal_meta WHERE name LIKE 'invalid-v3:%'", null).use {
            if (it.moveToFirst()) it.getString(0).substringAfter(':').toIntOrNull() ?: 0 else 0
        }
        persisted.clear()
        db.rawQuery("SELECT id, payload, ordinal FROM transfer_tasks ORDER BY ordinal, id", null).use { cursor ->
            while (cursor.moveToNext()) {
                val task = decode(cursor.getString(0), cursor.getString(1), TransferRecordCodec::decode)
                if (task == null) invalid++ else persisted[task.id] = Stored(cursor.getInt(2), task)
            }
        }
        return RestoredTransfers(persisted.values.map { it.task }, invalid)
    }

    /** A progress checkpoint never reorders the queue. One update is its own atomic SQLite statement. */
    override fun update(task: TransferTask, tasks: List<TransferTask>) {
        val previous = persisted[task.id] ?: return save(tasks)
        if (previous.task == task) return
        val values = ContentValues().apply { put("payload", TransferRecordCodec.encode(task).toString()) }
        val count = helper.writableDatabase.update("transfer_tasks", values, "id=?", arrayOf(task.id))
        check(count == 1) { "导入检查点保存失败" }
        persisted[task.id] = previous.copy(task = task)
    }

    override fun save(tasks: List<TransferTask>) {
        val next = tasks.withIndex().associate { (index, task) -> task.id to Stored(index, task) }
        check(next.size == tasks.size) { "导入任务 ID 重复" }
        val changes = next.filter { (id, row) -> persisted[id] != row }
        val removed = persisted.keys - next.keys
        if (changes.isEmpty() && removed.isEmpty()) return
        val db = helper.writableDatabase
        db.beginTransaction()
        try {
            removed.forEach { db.delete("transfer_tasks", "id=?", arrayOf(it)) }
            changes.values.forEach { insert(db, it.task, it.ordinal) }
            db.setTransactionSuccessful()
        } finally { db.endTransaction() }
        persisted.clear()
        persisted.putAll(next)
    }

    private fun insert(db: SQLiteDatabase, task: TransferTask, ordinal: Int) {
        val values = ContentValues().apply {
            put("id", task.id)
            put("ordinal", ordinal)
            put("payload", TransferRecordCodec.encode(task).toString())
        }
        val conflict = if (task.id in persisted) SQLiteDatabase.CONFLICT_REPLACE else SQLiteDatabase.CONFLICT_ABORT
        check(db.insertWithOnConflict("transfer_tasks", null, values, conflict) != -1L) { "导入检查点保存失败" }
    }
}
