package app.spdvpn.backend.panel

import app.spdvpn.backend.api.ApiNotFoundException
import app.spdvpn.backend.premium.Page
import app.spdvpn.backend.premium.PremiumDatabase
import app.spdvpn.backend.premium.exec
import app.spdvpn.backend.premium.nullLong
import app.spdvpn.backend.premium.rows
import kotlinx.serialization.json.Json
import java.sql.Connection
import java.sql.ResultSet

internal class AnnouncementStore(
    private val database: PremiumDatabase,
    private val json: Json,
    private val clock: () -> Long,
) {
    suspend fun initialize(legacy: List<ManagedAnnouncement>) = database.tx { db ->
        val migration = requireNotNull(javaClass.getResourceAsStream("/db/migrations/002_panel_announcements.sql"))
            .bufferedReader().use { it.readText() }
        db.createStatement().use { statement ->
            migration.split(';').filter(String::isNotBlank).forEach(statement::execute)
        }
        val now = clock()
        val lastPublication = legacy.asSequence().filter { it.enabled && it.startsAtEpochMillis <= now }
            .maxOfOrNull(ManagedAnnouncement::createdAtEpochMillis)
        if (db.exec("INSERT OR IGNORE INTO panel_announcement_state (singleton, last_publication_at) VALUES (1, ?)", lastPublication) == 1) {
            val activeId = legacy.asReversed().asSequence().filter { it.isActiveAt(now) }
                .maxByOrNull(ManagedAnnouncement::createdAtEpochMillis)?.id
            legacy.forEach { db.insert(it, activeSlot = it.id == activeId) }
        }
    }

    suspend fun active(now: Long): ManagedAnnouncement? = database.tx { db ->
        db.rows("SELECT document, enabled FROM panel_announcements WHERE enabled = 1", map = ::read)
            .singleOrNull()?.takeIf { it.isActiveAt(now) }
    }

    // The document keeps the explicit enable flag used by the existing push worker.
    // The indexed flag only decides which message is visible in bootstrap.
    suspend fun findForDelivery(id: String): ManagedAnnouncement? = database.tx { db ->
        db.rows("$historyQuery AND id = ?", id, map = ::readDocument).singleOrNull()
    }

    suspend fun all(): List<ManagedAnnouncement> = database.tx { db ->
        db.rows("$historyQuery ORDER BY created_at DESC, rowid DESC", map = ::read)
    }

    suspend fun history(offset: Int, limit: Int): Page<AnnouncementHistoryItem> = database.tx { db ->
        val now = clock()
        val total = db.rows("SELECT count(*) FROM panel_announcements WHERE deleted_at IS NULL") { it.getInt(1) }.single()
        val items = db.rows("$historyQuery ORDER BY created_at DESC, rowid DESC LIMIT ? OFFSET ?", limit, offset, map = ::read)
            .map { AnnouncementHistoryItem(it, it.isActiveAt(now)) }
        Page(items, total, offset, limit)
    }

    suspend fun create(item: ManagedAnnouncement): ManagedAnnouncement = database.tx { db ->
        if (item.enabled) db.replaceActive(clock())
        db.insert(item)
        item
    }

    suspend fun update(id: String, transform: (ManagedAnnouncement) -> ManagedAnnouncement): ManagedAnnouncement = write { db ->
        val previous = db.find(id) ?: missing()
        val item = transform(previous)
        if (item.enabled || previous.enabled) db.replaceActive(clock())
        db.update(item)
        item
    }

    suspend fun delete(id: String) = write { db ->
        val item = db.find(id) ?: missing()
        val now = clock()
        if (item.enabled) db.recordPublication(now)
        db.exec("UPDATE panel_announcements SET deleted_at = ?, enabled = 0 WHERE id = ?", now, id)
        Unit
    }

    suspend fun publishNotification(item: ManagedAnnouncement, pushOrder: PushPublicationOrder) = write { db ->
        val existing = db.rows("SELECT document, deleted_at FROM panel_announcements WHERE id = ?", item.id) {
            readDocument(it) to it.nullLong("deleted_at")
        }.singleOrNull()
        val now = clock()
        if (existing != null) {
            val (source, deletedAt) = existing
            if (deletedAt == null && source.isActiveAt(now) && source.version <= item.version &&
                source.publicationId != item.publicationId
            ) {
                val document = source.copy(version = item.version, publicationId = item.publicationId)
                db.exec("UPDATE panel_announcements SET document = ? WHERE id = ?", json.encodeToString(document), item.id)
            }
            return@write
        }

        val (lastPublication, lastPushRow) = db.rows(
            "SELECT last_publication_at, last_push_row FROM panel_announcement_state WHERE singleton = 1",
        ) { it.nullLong("last_publication_at") to it.nullLong("last_push_row") }.single()
        // A manual publish or delete takes precedence over queued work in the same millisecond.
        val laterPushInSameMillis = pushOrder.queuedAt == lastPublication && lastPushRow != null &&
            pushOrder.row > lastPushRow
        val claimsSlot = lastPublication == null || pushOrder.queuedAt > lastPublication || laterPushInSameMillis
        if (claimsSlot) db.replaceActive(pushOrder.queuedAt, pushOrder.row)

        // Keep the source for delivery and retries even if a newer in-app publication owns the slot.
        db.insert(item.copy(startsAtEpochMillis = now, createdAtEpochMillis = now), activeSlot = claimsSlot)
    }

    private suspend fun <T> write(block: (Connection) -> T): T = database.tx { db ->
        // Acquire SQLite's write lock before reading state, even across separate connections.
        db.exec("UPDATE panel_announcement_state SET singleton = 1 WHERE singleton = 1")
        block(db)
    }

    private fun Connection.replaceActive(at: Long, pushRow: Long? = null) {
        exec("UPDATE panel_announcements SET enabled = 0 WHERE enabled = 1")
        recordPublication(at, pushRow)
    }

    private fun Connection.recordPublication(at: Long, pushRow: Long? = null) {
        exec("UPDATE panel_announcement_state SET last_publication_at = max(?, coalesce(last_publication_at, ?)), last_push_row = ?",
            at, at, pushRow)
    }

    private fun Connection.find(id: String) = rows("$historyQuery AND id = ?", id, map = ::read).singleOrNull()

    private fun Connection.insert(item: ManagedAnnouncement, activeSlot: Boolean = item.enabled) {
        exec("INSERT INTO panel_announcements(id, document, created_at, enabled) VALUES (?, ?, ?, ?)",
            item.id, json.encodeToString(item), item.createdAtEpochMillis, activeSlot)
    }

    private fun Connection.update(item: ManagedAnnouncement) {
        exec("UPDATE panel_announcements SET document = ?, enabled = ? WHERE id = ?",
            json.encodeToString(item), item.enabled, item.id)
    }

    private fun read(row: ResultSet) = readDocument(row).copy(enabled = row.getBoolean("enabled"))

    private fun readDocument(row: ResultSet) = json.decodeFromString<ManagedAnnouncement>(row.getString("document"))

    private fun missing(): Nothing = throw ApiNotFoundException("Announcement was not found")

    private companion object {
        const val historyQuery = "SELECT document, enabled FROM panel_announcements WHERE deleted_at IS NULL"
    }
}

internal fun ManagedAnnouncement.isActiveAt(now: Long): Boolean =
    enabled && startsAtEpochMillis <= now && (endsAtEpochMillis == null || endsAtEpochMillis > now)

internal data class PushPublicationOrder(val queuedAt: Long, val row: Long)
