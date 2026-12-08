package app.spdvpn.backend.freexray

import app.spdvpn.backend.applicationJson
import kotlinx.coroutines.runBlocking
import java.io.ByteArrayInputStream
import java.nio.file.Files
import java.util.Base64
import kotlin.test.*

class StreamingQueueTest {
    private val json = applicationJson()
    private val key = Base64.getUrlEncoder().withoutPadding().encodeToString(ByteArray(32) { 8 })
    private val id = "b1668f83-e366-4a05-83c0-02811fba63fc"
    private val storageKey = ByteArray(32) { 9 }

    @Test fun streamsLargeWrappedFeedAndAtomicallyRollsBackAnOverLimitRefresh(): Unit = runBlocking {
        val database = Files.createTempDirectory("xray-stream").resolve("catalog.sqlite")
        val catalog = FreeXrayCatalog(database, storageKey, json)
        val source = approve(catalog)
        val plain = (1..4_200).joinToString("\n") { row(it) }
        val encoded = Base64.getMimeEncoder(72, "\n".toByteArray()).encode(plain.toByteArray())
        assertTrue(encoded.size > VlessSubscriptionParser.MAX_BYTES)
        var bytes = encoded
        var now = 10L
        val collector = FreeXrayCollector(catalog, { _, consume ->
            object : ByteArrayInputStream(bytes) {
                override fun readAllBytes(): ByteArray = error("The collector must not buffer the feed")
            }.use(consume)
        }, { now })
        collector.collect()

        assertEquals(4_200, catalog.sources(now).single().activeProfiles)
        assertEquals(now, catalog.sources(now).single().lastSuccessAt)
        assertEquals(4_200, FreeXrayCatalog(database, storageKey, json).sources(now).single().activeProfiles)
        val old = catalog.candidates(now).first()

        // Cross the row limit after at least one staging transaction has committed.
        catalog.saveSettings(FreeXraySettings(maxFeedRows = 150), "admin", ++now)
        now += 15 * 60_000
        bytes = (5_000..5_151).joinToString("\n") { row(it) }.toByteArray()
        collector.collect()
        assertEquals(4_200, catalog.sources(now).single().activeProfiles)
        assertEquals(10L, catalog.sources(now).single().lastSuccessAt)
        assertEquals(old.expiresAt, catalog.candidates(now).first().expiresAt)
        assertEquals(source, catalog.approved().single().id)
    }

    @Test fun enforcesWireAndLineLimitsAndRejectsTrailingBase64Payload() {
        val settings = FreeXraySettings(maxFeedBytes = 65_536)
        val good = row(1).toByteArray()
        val wrapped = Base64.getUrlEncoder().encode(good)
        assertFailsWith<IllegalArgumentException> {
            StreamingVlessFeed.read((Base64.getEncoder().encode(good + byteArrayOf(10)) + " junk".toByteArray()).inputStream(),
                settings, {}) {}
        }
        assertFailsWith<IllegalArgumentException> {
            StreamingVlessFeed.read(("#" + "x".repeat(settings.maxFeedBytes)).byteInputStream(), settings, {}) {}
        }
        var seen = 0
        assertEquals(1, StreamingVlessFeed.read(("#" + "x".repeat(6000) + "\n" + row(1)).byteInputStream(),
            settings, {}) { seen++ })
        assertEquals(1, seen)
        assertEquals(0, StreamingVlessFeed.read(("\uFEFF".toByteArray() + wrapped).inputStream(), settings, {}) { seen++ })
        assertEquals(2, seen)
    }

    @Test fun leaseSurvivesReopenAndHealthyRevisionStaysAheadOfNewEntries() {
        val database = Files.createTempDirectory("xray-queue").resolve("catalog.sqlite")
        val original = FreeXrayCatalog(database, storageKey, json)
        approve(original)
        val source = original.approved().single()
        val first = VlessSubscriptionParser.parse(row(1).toByteArray()).profiles.single()
        original.apply(source, ParsedSubscription(listOf(first), 0), 10)
        val claimed = original.claimCandidates(11, 1, newcomers = true).single()
        val reopened = FreeXrayCatalog(database, storageKey, json)
        assertTrue(reopened.claimCandidates(12, 1, newcomers = true).isEmpty())
        val renewed = reopened.claimCandidates(claimed.leaseUntil!!, 1, newcomers = true).single()
        val pass = ProbeOutcome.Passed(ProbeMetrics(200, 64_000, 3), "1.1.1.1")
        reopened.recordProbe(claimed, claimed.leaseUntil, claimed.leaseUntil + 1, pass)
        assertTrue(reopened.published(claimed.leaseUntil + 1).isEmpty())
        reopened.recordProbe(renewed, claimed.leaseUntil, claimed.leaseUntil + 2, pass)
        assertEquals(1, reopened.published(claimed.leaseUntil + 2).size)

        val now = claimed.leaseUntil + 3
        val newProfile = VlessSubscriptionParser.parse(row(2).toByteArray()).profiles.single()
        reopened.apply(source, ParsedSubscription(listOf(first.copy(fingerprint = "firefox"), newProfile), 0), now)
        val priority = reopened.claimCandidates(now, 1, newcomers = false).single()
        val newcomer = reopened.claimCandidates(now, 1, newcomers = true).single()
        assertEquals(claimed.endpointId, priority.endpointId)
        assertEquals("firefox", priority.profile.fingerprint)
        assertEquals(newProfile.host, newcomer.profile.host)
    }

    @Test fun laterFeedIsNotStarvedByAnEarlierLargeFeedAcrossRestart() {
        val database = Files.createTempDirectory("xray-fair-queue").resolve("catalog.sqlite")
        val catalog = FreeXrayCatalog(database, storageKey, json)
        val first = approve(catalog)
        val second = approve(catalog)
        val sources = catalog.approved().associateBy { it.id }
        catalog.apply(sources.getValue(first), VlessSubscriptionParser.parse((1..30).joinToString("\n") { row(it) }.toByteArray()), 10)
        catalog.apply(sources.getValue(second), VlessSubscriptionParser.parse(row(100).toByteArray()), 11)
        val batch = catalog.claimCandidates(20, 2, newcomers = true)
        assertTrue(batch.all { it.sourceId == first })
        val reopened = FreeXrayCatalog(database, storageKey, json)
        val later = reopened.claimCandidates(21, 1, newcomers = true).single()
        assertEquals(second, later.sourceId)
        batch.forEach { reopened.recordProbe(it, 20, 22, ProbeOutcome.Failed("PROXIED_DNS")) }
        reopened.recordProbe(later, 21, 23, ProbeOutcome.Failed("PROXIED_DNS"))
        assertEquals(first, reopened.claimCandidates(24, 1, newcomers = true).single().sourceId)
    }

    @Test fun savesSettingsAndImmediatelyAppliesStricterPublicationThreshold() {
        val database = Files.createTempDirectory("xray-settings").resolve("catalog.sqlite")
        val catalog = FreeXrayCatalog(database, storageKey, json)
        approve(catalog)
        val source = catalog.approved().single()
        catalog.apply(source, VlessSubscriptionParser.parse(row(1).toByteArray()), 10)
        val candidate = catalog.claimCandidates(20, 1, true).single()
        catalog.recordProbe(candidate, 20, 21, ProbeOutcome.Passed(ProbeMetrics(800, 64_000, 3), "1.1.1.1"))
        assertEquals(1, catalog.published(22).size)
        val stricter = FreeXraySettings(probeConcurrency = 1, maxLatencyMs = 500)
        catalog.saveSettings(stricter, "fixture", 22)
        assertEquals(stricter, FreeXrayCatalog(database, storageKey, json).settings())
        assertTrue(catalog.published(23).isEmpty())
        assertFails { catalog.saveSettings(stricter.copy(maxLatencyMs = 5001), "fixture", 24) }
        assertFails { catalog.saveSettings(stricter.copy(probesPerSweep = 2, newProbesPerSweep = 2), "fixture", 24) }
        assertEquals(stricter, catalog.settings())
    }

    private fun approve(catalog: FreeXrayCatalog): String {
        val source = catalog.create(FreeXraySourceDraft("Fixture", "https://feed.example.org/list", "Authorized test fixture"), "admin", 0)
        catalog.transition(source, SourceState.APPROVED, "admin", 1)
        return source
    }

    private fun row(index: Int) =
        "vless://$id@relay-$index.example.org:443?security=reality&type=tcp&encryption=none&sni=example.org&fp=chrome&pbk=$key&sid=0102"
}
