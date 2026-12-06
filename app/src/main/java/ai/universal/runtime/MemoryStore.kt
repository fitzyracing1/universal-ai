package ai.universal.runtime

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper

data class MemoryEntry(
    val id: Long,
    val role: String,
    val content: String,
    val createdAt: Long
)

/** App-private SQLite conversation memory. */
class MemoryStore(context: Context) :
    SQLiteOpenHelper(context, "universal_ai_memory.db", null, 1) {

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL("""
            CREATE TABLE messages (
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                role TEXT NOT NULL,
                content TEXT NOT NULL,
                created_at INTEGER NOT NULL
            )
        """.trimIndent())
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        // Add explicit migrations here as the schema evolves.
    }

    fun add(role: String, content: String) {
        require(role in setOf("user", "assistant", "system"))
        require(content.length <= 20_000)
        writableDatabase.execSQL(
            "INSERT INTO messages(role, content, created_at) VALUES(?, ?, ?)",
            arrayOf(role, content, System.currentTimeMillis())
        )
    }

    fun recent(limit: Int = 30): List<MemoryEntry> {
        val safeLimit = limit.coerceIn(1, 200)
        val result = mutableListOf<MemoryEntry>()
        readableDatabase.rawQuery(
            "SELECT id, role, content, created_at FROM messages ORDER BY id DESC LIMIT ?",
            arrayOf(safeLimit.toString())
        ).use { cursor ->
            while (cursor.moveToNext()) {
                result.add(MemoryEntry(
                    cursor.getLong(0), cursor.getString(1),
                    cursor.getString(2), cursor.getLong(3)
                ))
            }
        }
        return result.reversed()
    }

    fun clearAll() {
        writableDatabase.delete("messages", null, null)
    }
}
