package app.fastgrab.core

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import app.fastgrab.engine.Choice
import org.json.JSONObject

/** The download list on disk. Plain SQLite keeps the app small and fast to start. */
class DownloadStore(context: Context) : SQLiteOpenHelper(context, "downloads.db", null, 3) {

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL(
            """CREATE TABLE downloads(
                id INTEGER PRIMARY KEY, kind TEXT NOT NULL, source TEXT NOT NULL, title TEXT NOT NULL,
                choice TEXT, resolution INTEGER NOT NULL, state TEXT NOT NULL,
                downloaded INTEGER NOT NULL, total INTEGER NOT NULL, path TEXT, error TEXT)""",
        )
        onUpgrade(db, 1, 3)
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        if (oldVersion < 2) {
            db.execSQL("ALTER TABLE downloads ADD COLUMN thumbnail TEXT")
            db.execSQL("ALTER TABLE downloads ADD COLUMN duration INTEGER NOT NULL DEFAULT 0")
        }
        if (oldVersion < 3) db.execSQL("ALTER TABLE downloads ADD COLUMN headers TEXT")
    }

    /** Newest first. */
    fun all(): List<DownloadItem> =
        readableDatabase.query("downloads", null, null, null, null, null, "id DESC").use { row ->
            val items = ArrayList<DownloadItem>(row.count)
            fun text(name: String): String? = row.getString(row.getColumnIndexOrThrow(name))
            fun number(name: String): Long = row.getLong(row.getColumnIndexOrThrow(name))
            while (row.moveToNext()) {
                items += DownloadItem(
                    id = number("id"),
                    kind = Kind.valueOf(text("kind")!!),
                    source = text("source")!!,
                    title = text("title")!!,
                    choice = text("choice")?.let { Choice.Type.valueOf(it) },
                    resolution = number("resolution").toInt(),
                    state = State.valueOf(text("state")!!),
                    downloaded = number("downloaded"),
                    total = number("total"),
                    path = text("path"),
                    error = text("error"),
                    thumbnail = text("thumbnail"),
                    duration = number("duration"),
                    headers = text("headers")?.let(::headers).orEmpty(),
                )
            }
            items
        }

    private fun headers(text: String): Map<String, String> =
        runCatching { JSONObject(text).let { all -> all.keys().asSequence().associateWith { all.getString(it) } } }.getOrDefault(emptyMap())

    fun save(item: DownloadItem) {
        val values = ContentValues().apply {
            put("id", item.id)
            put("kind", item.kind.name)
            put("source", item.source)
            put("title", item.title)
            put("choice", item.choice?.name)
            put("resolution", item.resolution)
            put("state", item.state.name)
            put("downloaded", item.downloaded)
            put("total", item.total)
            put("path", item.path)
            put("error", item.error)
            put("thumbnail", item.thumbnail)
            put("duration", item.duration)
            put("headers", if (item.headers.isEmpty()) null else JSONObject(item.headers).toString())
        }
        writableDatabase.insertWithOnConflict("downloads", null, values, SQLiteDatabase.CONFLICT_REPLACE)
    }

    fun delete(id: Long) {
        writableDatabase.delete("downloads", "id = ?", arrayOf(id.toString()))
    }
}
