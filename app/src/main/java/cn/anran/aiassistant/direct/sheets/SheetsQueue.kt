package cn.anran.aiassistant.direct.sheets

import cn.anran.aiassistant.direct.data.LocalMeta
import cn.anran.aiassistant.direct.data.LocalStore
import cn.anran.aiassistant.direct.publication.InboxContent
import cn.anran.aiassistant.direct.publication.InboxEligibility
import java.util.UUID
import java.util.concurrent.Callable

/**
 * Local, non-portable outbox index. The AtomicFile receipt remains authoritative.
 * A signal arriving during a claim reopens the row. Only the owner can close it,
 * even if two snapshots happen to contain the same text.
 */
internal class SheetsQueue(private val store: LocalStore, private val generation: Long, revision: String) {
    private val meta = store.maintenance()
    private val scope = "$PREFIX$generation:$revision:"
    private val dirty = scope + "dirty:"
    private val seen = scope + "seen:"
    private val blocked = scope + "blocked:"

    fun outstandingCount() = meta.observeOperationalCount(dirty,scope+"dirty;",blocked,scope+"blocked;")

    // Read only this connection's existing markers. Opening the list must never advance
    // a work cursor, claim a pending upload or read a transcript from an outbox file.
    fun recentConversations(): List<String> {
        val database = store.openHelper.readableDatabase
        return listOf(dirty, seen, blocked).flatMap { prefix ->
            database.query(
                "SELECT id,rowid FROM local_meta WHERE id>=? AND id<? ORDER BY rowid DESC LIMIT 100",
                arrayOf(prefix, prefix.dropLast(1) + ";")
            ).use { cursor -> buildList {
                while (cursor.moveToNext()) add(cursor.getString(0).removePrefix(prefix) to cursor.getLong(1))
            } }
        }.sortedByDescending { it.second }.map { it.first }.distinct().take(100)
    }

    // The queue carries no grant. Check admission before retaining a signal or
    // looking up an old pending receipt. InboxSource rechecks under its snapshot.
    fun admitted(logical: String, authorizedAt: Long): Boolean = store.openHelper.readableDatabase.query(
        """SELECT MIN(startedAt), (SELECT value FROM local_meta WHERE id='session-info:'||?),
                  EXISTS(SELECT 1 FROM conversation_edits WHERE logicalId=? AND generation=? AND createdAt>=?)
           FROM recordings WHERE COALESCE(NULLIF(logicalId,''),id)=? AND endReason NOT LIKE 'VOICE_SAMPLE%'""",
        arrayOf(logical, logical, generation, authorizedAt, logical)
    ).use { row ->
        row.moveToFirst() && !row.isNull(0) &&
            InboxEligibility.allows(row.getLong(0), row.getString(1), authorizedAt, row.getInt(2) != 0)
    }

    fun mark(logical: String, due: Long = 0L): Boolean = store.runInTransaction(Callable {
        if (meta.value(blocked + logical) != null) meta.remove(blocked + logical)
        val previous = meta.value(dirty + logical)
        val next = if (due > 0) due.toString() else READY
        if (previous != next) meta.put(LocalMeta(dirty + logical, next))
        previous != READY
    })

    // Also accepts workers scheduled by a previous build, before there was an outbox index.
    fun claim(logical: String): String = UUID.randomUUID().toString().also {
        meta.put(LocalMeta(dirty + logical, it))
    }

    fun readyForRetry(logical: String, now: Long): Boolean {
        val pending = meta.value(dirty + logical) ?: return false
        return (pending.toLongOrNull() ?: 0L) <= now && meta.value(blocked + logical) == null
    }

    fun due(logical: String) = meta.value(dirty + logical)?.toLongOrNull()

    fun paused(logical: String): Boolean {
        val previous = meta.value(blocked + logical) ?: return false
        return previous == stamp(logical)
    }

    // Leave the possibly-published receipt untouched. Only a source change or
    // explicit re-enable can resume authorization and structural failures.
    fun pause(logical: String, claim: String, stamp: String) = store.runInTransaction {
        if (meta.value(dirty + logical) == claim) {
            meta.put(LocalMeta(blocked + logical, stamp))
            meta.remove(dirty + logical)
        }
    }

    fun resumeBlocked() = store.runInTransaction {
        store.openHelper.writableDatabase.execSQL(
            """INSERT OR IGNORE INTO local_meta(id,value)
               SELECT ?||substr(id,length(?)+1),? FROM local_meta WHERE id>=? AND id<?""",
            arrayOf(dirty, blocked, READY, blocked, scope + "blocked;"))
        meta.removeOperationalRange(blocked, scope + "blocked;")
    }

    fun settle(logical: String, claim: String, stamp: String?, due: Long = 0L): Boolean =
        store.runInTransaction(Callable {
            if (meta.value(dirty + logical) != claim) return@Callable false
            if (stamp != null) meta.put(LocalMeta(seen + logical, stamp))
            if (due > 0) meta.put(LocalMeta(dirty + logical, due.toString()))
            else meta.remove(dirty + logical)
            true
        })

    fun pending(now: Long): List<String> = store.runInTransaction(Callable {
        val after = cursor("retry")
        val page = store.openHelper.readableDatabase.query(
            """SELECT id,value FROM local_meta WHERE id>? AND id<? ORDER BY id LIMIT $BATCH""",
            arrayOf(dirty + after, scope + "dirty;")
        ).use { rows -> buildList {
            while (rows.moveToNext()) add(rows.getString(0).removePrefix(dirty) to rows.getString(1))
        } }
        advance("retry", page.lastOrNull()?.first.takeIf { page.size == BATCH })
        page.mapNotNull { (logical, due) -> logical.takeIf { (due.toLongOrNull() ?: 0L) <= now } }
    })

    fun cursor(key: String) = meta.value(scope + "cursor:" + key).orEmpty()
    fun advance(key: String, logical: String?) {
        val id = scope + "cursor:" + key
        if (logical != null) meta.put(LocalMeta(id, logical))
        else if (meta.value(id) != null) meta.remove(id)
    }

    fun missing(logical: String): Boolean {
        if (meta.value(dirty + logical) != null) return false
        val previous = meta.value(blocked + logical) ?: meta.value(seen + logical) ?: return true
        return previous != stamp(logical)
    }

    // Reconciliation only examines metadata for a bounded page. Do not read body,
    // regenerate summaries or deserialize the outbox just to check for missed signals.
    fun stamp(logical: String): String {
        val db = store.openHelper.readableDatabase
        val material = StringBuilder()
        fun append(sql: String, vararg args: Any) {
            db.query(sql, args).use { rows ->
                while (rows.moveToNext()) {
                    for (index in 0 until rows.columnCount) {
                        val value = rows.getString(index)
                        material.append(value?.length ?: -1).append(':').append(value)
                    }
                }
            }
        }
        append(
            """SELECT r.id,r.startedAt,r.endedAt,r.samples,r.endReason,COUNT(u.id),
                      MAX(u.rowid),SUM(u.revision),SUM(u.hidden),SUM(u.final),
                      COUNT(a.utteranceId),MAX(a.rowid),SUM(a.revision),MAX(a.createdAt),
                      SUM(p.revision),SUM(merged.revision),MAX(short.rowid)
               FROM recordings r
               LEFT JOIN utterances u ON u.recordingId=r.id AND (u.final=1 OR u.overrideText IS NOT NULL)
               LEFT JOIN identity_assignments a ON a.utteranceId=u.id AND a.generation=?
               LEFT JOIN people p ON p.id=a.personId LEFT JOIN people merged ON merged.id=p.mergedInto
               LEFT JOIN local_meta short ON short.id='voice-short-anonymous:'||?||':'||r.id
               WHERE COALESCE(NULLIF(r.logicalId,''),r.id)=? AND r.endReason NOT LIKE 'VOICE_SAMPLE%'
               GROUP BY r.id ORDER BY r.id""", generation, generation, logical)
        // Bind only samples actually referenced by this conversation. A removed
        // registration cannot leave a previously confirmed label indefinitely.
        append(
            """SELECT DISTINCT a.sampleId,v.state,v.consentVersion,v.deleteRequestedAt,
                      registered.id IS NOT NULL,detached.id IS NOT NULL
               FROM recordings r JOIN utterances u ON u.recordingId=r.id
               JOIN identity_assignments a ON a.utteranceId=u.id AND a.generation=?
               LEFT JOIN voice_samples v ON v.id=a.sampleId AND v.generation=a.generation
               LEFT JOIN local_meta registered ON registered.id='cloudtest-registration:'||a.sampleId
               LEFT JOIN local_meta detached ON detached.id='voice-detached-block:'||a.generation||':'||a.sampleId
               WHERE COALESCE(NULLIF(r.logicalId,''),r.id)=? AND r.endReason NOT LIKE 'VOICE_SAMPLE%'
                 AND a.sampleId IS NOT NULL AND (u.final=1 OR u.overrideText IS NOT NULL)
               ORDER BY a.sampleId""", generation, logical)
        append(
            """SELECT (SELECT MAX(id) FROM conversation_edits WHERE generation=? AND logicalId=?),
                      (SELECT rowid FROM local_meta WHERE id=?),
                      (SELECT MAX(rowid) FROM meeting_assistant_turns WHERE logicalId=?)""",
            generation, logical, "voice-whole-speakers:$generation:$logical", logical)
        append(
            """SELECT id,state,finalRequestId,updatedAt FROM logical_summary_jobs
               WHERE generation=? AND logicalId=? ORDER BY createdAt DESC,id DESC""", generation, logical)
        material.append(store.business().displayTitleNow(logical))
        return InboxContent.hash(material.toString())
    }

    companion object {
        const val BATCH = 8
        private const val READY = "ready"
        private const val PREFIX = "sheets-outbox:"
        private const val END = "sheets-outbox;"

        fun forget(store: LocalStore) = store.maintenance().removeOperationalRange(PREFIX, END)

        fun erase(store: LocalStore, logical: String) {
            // Retired grants and cursors may still reference a removed conversation.
            store.openHelper.writableDatabase.execSQL(
                """DELETE FROM local_meta WHERE id>=? AND id<?
                   AND (substr(id,-length(?))=? OR value=?)""",
                arrayOf(PREFIX, END, ":$logical", ":$logical", logical))
        }
    }
}
