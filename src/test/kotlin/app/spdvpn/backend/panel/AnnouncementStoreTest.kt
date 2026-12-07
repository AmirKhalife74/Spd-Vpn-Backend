package app.spdvpn.backend.panel

import app.spdvpn.backend.applicationJson
import app.spdvpn.backend.premium.PremiumDatabase
import app.spdvpn.backend.premium.exec
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import org.junit.Rule
import org.junit.rules.TemporaryFolder
import java.nio.file.Files
import java.sql.SQLException
import kotlin.test.*

class AnnouncementStoreTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun `legacy content imports once and only newest eligible remains active`() = runBlocking {
        val path = temp.newFile().toPath()
        val json = applicationJson()
        val legacyFile = path.resolveSibling("panel-content.json")
        val legacy = listOf(
            item("old", 10),
            item("same-date", 20),
            item("latest", 20).copy(notificationAudience = "PREMIUM", version = 3, endsAtEpochMillis = 120),
            item("expired", 30).copy(endsAtEpochMillis = 90),
            item("disabled", 40).copy(enabled = false),
            item("future", 50).copy(startsAtEpochMillis = 110),
        )
        Files.writeString(legacyFile, json.encodeToString(PanelContentSnapshot(announcements = legacy)))
        val fileStore = FilePanelContentStore(legacyFile, json)
        val initial = AnnouncementStore(PremiumDatabase(path), json) { 100 }
        initial.initialize(fileStore.load().announcements)
        assertEquals(legacy[2], initial.active(100))
        assertEquals(listOf("future", "disabled", "expired", "latest", "same-date", "old"), initial.all().map { it.id })
        assertEquals(listOf("latest"), initial.all().filter { it.enabled }.map { it.id })
        assertEquals(legacy.first(), initial.findForDelivery("old"))
        assertFalse(initial.findForDelivery("disabled")!!.enabled)
        assertNull(initial.active(121)) // The future legacy record was preserved as history.
        initial.delete("latest")

        val reopened = AnnouncementStore(PremiumDatabase(path), json) { 200 }
        reopened.initialize(fileStore.load().announcements)
        reopened.publishNotification(item("latest", 200).copy(publicationId = "retry"), PushPublicationOrder(200, 1))
        assertNull(reopened.active(200))
        assertNull(reopened.findForDelivery("latest"))
        assertFalse(reopened.all().any { it.id == "latest" })
        assertEquals(legacy, fileStore.load().announcements)
    }

    @Test fun `failed import rolls back all records and can be retried`() = runBlocking {
        val path = temp.newFile().toPath()
        val store = AnnouncementStore(PremiumDatabase(path), applicationJson()) { 100 }
        assertFailsWith<SQLException> { store.initialize(listOf(item("duplicate", 10), item("duplicate", 20))) }
        store.initialize(listOf(item("corrected", 10)))
        assertEquals("corrected", store.active(100)?.id)
        assertEquals(listOf("corrected"), store.all().map { it.id })
    }

    @Test fun `concurrent publishers across independent connections commit one active row and retain history`() = runBlocking {
        val path = temp.newFile().toPath()
        val db = PremiumDatabase(path)
        val json = applicationJson()
        val primary = AnnouncementStore(db, json) { 100 }
        primary.initialize(emptyList())
        val stores = List(4) { AnnouncementStore(PremiumDatabase(path), json) { 100 } }
        val start = CompletableDeferred<Unit>()
        val publishers = List(24) { i ->
            async(Dispatchers.Default) {
                start.await()
                stores[i % stores.size].create(item("notice-$i", 100))
            }
        }
        start.complete(Unit)
        val published = publishers.awaitAll()
        val current = assertNotNull(primary.active(100))
        assertEquals(published.map { it.id }.toSet(), primary.all().map { it.id }.toSet())
        assertEquals(listOf(current.id), primary.all().filter { it.enabled }.map { it.id })

        assertFailsWith<SQLException> { db.tx { it.exec("UPDATE panel_announcements SET enabled = 1 WHERE enabled = 0") } }
        assertFailsWith<SQLException> { primary.create(current) }
        assertEquals(current, primary.active(100))
    }

    @Test fun `scheduled and expired slots never fall back to older messages`() = runBlocking {
        var now = 100L
        val store = AnnouncementStore(PremiumDatabase(temp.newFile().toPath()), applicationJson()) { now }
        store.initialize(emptyList())
        store.create(item("first", now))
        store.create(item("draft", now).copy(enabled = false))
        assertEquals("first", store.active(now)?.id)
        store.create(item("scheduled", now).copy(startsAtEpochMillis = 120, endsAtEpochMillis = 150))
        assertNull(store.active(now))
        now = 120
        assertEquals("scheduled", store.active(now)?.id)
        now = 150
        assertNull(store.active(now))
        assertTrue(store.history(0, 25).items.none { it.active })
    }

    private fun item(id: String, created: Long) = ManagedAnnouncement(id, id, "Body", AnnouncementSeverity.INFO,
        startsAtEpochMillis = created, createdAtEpochMillis = created)
}
