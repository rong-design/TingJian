package cn.anran.aiassistant.direct.maintenance

import android.database.Cursor
import android.database.sqlite.SQLiteDatabase
import androidx.sqlite.db.SupportSQLiteDatabase
import cn.anran.aiassistant.direct.domain.MemoryBook
import cn.anran.aiassistant.direct.domain.MemoryCodec
import org.json.JSONObject

/** Backup explicit references only. Never copy playback state, resolved names or transient disclosures.
 * Local decisions can become unavailable after identity edits. Restore validates ownership, then the
 * live reader independently enforces current identity, permissions, chronology and revision checks. */
internal object MemoryArchive {
    fun decode(id: String, value: JSONObject, generation: Long, target: Long): Pair<String, String> {
        MemoryCodec.Builder().add(id, value, generation)
        return MemoryCodec.prefix(target) + id.removePrefix(MemoryCodec.prefix(generation)) to value.toString()
    }

    private fun read(cursor: Cursor, generation: Long, cancelled: () -> Boolean): MemoryBook = cursor.use {
        val builder = MemoryCodec.Builder()
        while (it.moveToNext()) {
            check(!cancelled())
            builder.add(it.getString(0), JSONObject(it.getString(1)), generation)
        }
        builder.book()
    }

    private const val SELECT = "SELECT id, value FROM local_meta WHERE id >= ? AND id < ?"
    private const val OWNER = """SELECT 1 FROM utterances u JOIN recordings r ON u.recordingId=r.id
        WHERE u.id=? AND u.recordingId=? AND COALESCE(NULLIF(r.logicalId,''),r.id)=? AND u.epoch=?
        AND r.endedAt IS NOT NULL AND r.endReason NOT LIKE 'VOICE_SAMPLE%'"""
    private const val PERSON = "SELECT 1 FROM people WHERE id=? AND deleted=0"

    private fun bounds(g: Long) = MemoryCodec.prefix(g).let { arrayOf(it, it.dropLast(1) + ";") }

    internal fun checked(book: MemoryBook, present: (String, Array<String>) -> Boolean) {
        book.quotes.values.forEach { q ->
            require(present(OWNER, arrayOf(q.turn, q.recording, q.logical, q.epoch)))
        }
        (book.cues.keys + book.stories.values.map { it.person } + book.prefs.featuredPerson).filter { it.isNotEmpty() }.forEach { id ->
            require(present(PERSON, arrayOf(id)))
        }
    }

    fun export(db: SupportSQLiteDatabase, generation: Long, write: (String, JSONObject) -> Unit) {
        val book = read(db.query(SELECT, bounds(generation)), generation) { false }
        checked(book) { sql, args -> db.query(sql, args).use { it.moveToFirst() } }
        MemoryCodec.entries(book, generation).forEach { (key, value) -> write(key, JSONObject(value)) }
    }

    fun audit(db: SQLiteDatabase, generation: Long, cancelled: () -> Boolean): Int {
        val book = read(db.rawQuery(SELECT.replace("local_meta", "portable_details"), bounds(generation)),
            generation, cancelled)
        checked(book) { sql, args ->
            check(!cancelled())
            db.rawQuery(sql, args).use { it.moveToFirst() }
        }
        return book.quotes.size + book.cues.size + book.stories.size + if (book.prefs !=
            cn.anran.aiassistant.direct.domain.MemoryPrefs()) 1 else 0
    }
}
