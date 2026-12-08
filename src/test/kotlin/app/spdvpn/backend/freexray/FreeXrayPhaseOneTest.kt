package app.spdvpn.backend.freexray

import app.spdvpn.backend.applicationJson
import io.ktor.client.request.*
import io.ktor.client.statement.*
import io.ktor.http.*
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.application.*
import io.ktor.server.plugins.contentnegotiation.ContentNegotiation
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import java.nio.file.Files
import java.sql.DriverManager
import java.util.Base64
import kotlin.test.*

class FreeXrayPhaseOneTest {
    private val json = applicationJson()
    private val user = "b1668f83-e366-4a05-83c0-02811fba63fc"
    private val secondUser = "f6daa63f-d6d2-476f-a0c7-6dc2afbe823a"
    private val publicKey = Base64.getUrlEncoder().withoutPadding().encodeToString(ByteArray(32) { (it + 1).toByte() })
    private val link get() = "vless://$user@relay.example.org:443?security=reality&type=tcp&encryption=none&sni=example.org&fp=chrome&pbk=$publicKey&sid=0102&flow=xtls-rprx-vision"
    private val draft = FreeXraySourceDraft("Test operator", "https://feeds.example.org/feed?token=secret-fixture",
        "Fixture operator authorized collection, checks and redistribution", 20)
    private fun parse(value: String) = VlessSubscriptionParser.parse(value.toByteArray())

    @Test fun parsesPlainAndWrappedFeedsAndDeduplicatesAliases() {
        val plain = "$link#one\n${link.replace("type=tcp", "type=raw")}#two\nvmess://unsupported"
        val parsed = parse(plain)
        assertEquals(1, parsed.profiles.size)
        assertEquals(1, parsed.rejected)
        assertEquals(parsed, parse(Base64.getEncoder().encodeToString(plain.toByteArray())))
        assertEquals(user, parsed.profiles.single().userId)
    }

    @Test fun rejectsUnsafeMalformedAndConflictingProfiles() {
        val rejected = listOf(
            link.replace("relay.example.org", "127.0.0.1"),
            link.replace("relay.example.org", "[::ffff:169.254.169.254]"),
            link.replace("type=tcp", "type=xhttp"),
            "$link&security=reality", "$link&allowInsecure=true", link.replace("sid=0102", "sid=1"),
            link.replace("pbk=$publicKey", "pbk=invalid"),
        )
        assertEquals(rejected.size, parse(rejected.joinToString("\n")).rejected)
        assertTrue(parse("$link\n${link.replace(user, secondUser)}").profiles.isEmpty())
        assertFails { VlessSubscriptionParser.parse(ByteArray(VlessSubscriptionParser.MAX_BYTES + 1)) }
    }

    @Test fun approvedCollectionPersistsRotationsAndFencesWithdrawnSources(): Unit = runBlocking {
        val path = Files.createTempDirectory("spd-free-xray").resolve("catalog.sqlite")
        val catalog = FreeXrayCatalog(path, ByteArray(32) { 7 }, json)
        val id = catalog.create(draft, "test-admin", 0)
        var now = 10L
        var calls = 0
        var payload = link
        val collector = FreeXrayCollector(catalog, { calls++; payload.toByteArray() }, { now })
        collector.collect()
        assertEquals(0, calls)
        assertTrue(catalog.transition(id, SourceState.APPROVED, "test-admin", now))
        collector.collect()
        assertEquals(1, calls)
        assertEquals(1, catalog.sources(now).single().activeProfiles)
        val source = catalog.approved().single()
        val first = record(path)
        assertEquals(1L, first.revision)
        assertEquals(user, FreeXrayCatalog(path, ByteArray(32) { 7 }, json).candidates(now).single().profile.userId)
        assertFalse(first.secret.contains(user))
        now++
        collector.collect()
        assertEquals(1L, record(path).revision)
        payload = link.replace(user, secondUser)
        now += 15 * 60_000
        collector.collect()
        val second = record(path)
        assertEquals(first.endpoint, second.endpoint)
        assertEquals(2L, second.revision)
        now += 20 * 60_000
        assertEquals(0, catalog.sources(now).single().activeProfiles)
        assertTrue(catalog.candidates(now).isEmpty())
        catalog.prune(now)
        assertEquals("", record(path).secret)
        collector.collect()
        assertEquals(3L, record(path).revision)
        catalog.transition(id, SourceState.WITHDRAWN, "test-admin", now)
        catalog.apply(source, parse(link), now)
        assertTrue(catalog.approved().isEmpty())
        assertFalse(record(path).present)
        assertFails { catalog.transition(id, SourceState.APPROVED, "test-admin", now) }
    }

    @Test fun collectionWakeupHonorsApprovalPersistentDueTimesAndIndependentSwitches(): Unit = runBlocking {
        val path = Files.createTempDirectory("spd-schedule").resolve("catalog.sqlite")
        val key = ByteArray(32) { 4 }
        val catalog = FreeXrayCatalog(path, key, json)
        val id = catalog.create(draft, "admin", 0)
        var now = 100L
        var calls = 0
        val fetch: (String) -> ByteArray = { calls++; link.toByteArray() }
        val collector = FreeXrayCollector(catalog, fetch, { now })
        collector.collect()
        assertEquals("NOT_APPROVED", catalog.fetchRequestStatus(id, now))
        catalog.transition(id, SourceState.APPROVED, "admin", now)
        catalog.setPublication(id, false, "admin", now)
        assertEquals("READY", catalog.fetchRequestStatus(id, now))
        collector.collect(id, "admin")
        val view = catalog.sources(now).single()
        assertEquals("SUCCESS", view.fetchStatus)
        assertEquals(1, view.acceptedCount)
        assertEquals(1, view.queuedCount)
        assertEquals(0, view.publishedCount)
        assertFalse(view.publicationEnabled)
        assertEquals("NOT_DUE", catalog.fetchRequestStatus(id, now))
        // Restarting the process or requesting a manual fetch cannot bypass the feed interval.
        FreeXrayCollector(FreeXrayCatalog(path, key, json), fetch, { now }).collect(id, "admin")
        assertEquals(1, calls)
        now += 15 * 60_000
        assertEquals("READY", catalog.fetchRequestStatus(id, now))
        catalog.setProcessing(id, false, true, "admin", now)
        collector.collect(id, "admin")
        assertEquals("DISABLED", catalog.fetchRequestStatus(id, now))
        assertEquals(1, calls)
        catalog.setProcessing(id, true, true, "admin", now)
        collector.collect(id, "admin")
        assertEquals(2, calls)
        assertFalse(catalog.sources(now).single().publicationEnabled)
        assertEquals(draft.permissionEvidence, catalog.sources(now).single().permissionEvidence)
    }

    @Test fun deduplicatesSourcesAndHoldsConflictingCredentials() {
        val path = Files.createTempDirectory("spd-free-dedup").resolve("catalog.sqlite")
        val catalog = FreeXrayCatalog(path, ByteArray(32) { 3 }, json)
        val ids = (1..2).map { catalog.create(draft.copy(name = "Fixture $it"), "admin", 0) }
        ids.forEach { catalog.transition(it, SourceState.APPROVED, "admin", 0) }
        val (first, second) = catalog.approved()
        catalog.apply(first, parse(link), 1)
        catalog.apply(second, parse(link), 2)
        val endpoint = catalog.candidates(2).single().endpointId

        catalog.apply(second, parse(link.replace(user, secondUser)), 3)
        assertTrue(catalog.candidates(3).isEmpty())
        catalog.transition(second.id, SourceState.PAUSED, "admin", 4)
        assertEquals(endpoint, catalog.candidates(4).single().endpointId)
        catalog.apply(second, parse(link), 5)
        assertEquals(first.id, catalog.candidates(5).single().sourceId)
    }

    @Test fun sourceFetchPolicyRejectsUnapprovedOriginsAndPrivateAddresses() {
        val fetcher = ApprovedSubscriptionFetcher(setOf("feeds.example.org"))
        fetcher.validate(draft.url)
        for (url in listOf("http://feeds.example.org", "https://feeds.example.org:8443",
            "https://feeds.example.org@another.example.org", "https://feeds.example.org./feed",
            "https://169.254.169.254/latest")) assertFails { fetcher.validate(url) }
    }

    @Test fun publicCatalogHasNoProfilesAndSupportsConditionalRequests() = testApplication {
        application {
            install(ContentNegotiation) { json(json) }
            routing { freeXrayPublicRoutes() }
        }
        val response = client.get("/v2/free/servers")
        assertEquals(HttpStatusCode.OK, response.status)
        val result = json.parseToJsonElement(response.bodyAsText()).jsonObject.getValue("data").jsonObject
        assertTrue(result.getValue("servers").jsonArray.isEmpty())
        assertEquals(0L, result.getValue("generation").jsonPrimitive.long)
        val etag = requireNotNull(response.headers[HttpHeaders.ETag])
        assertEquals(HttpStatusCode.NotModified, client.get("/v2/free/servers") {
            header(HttpHeaders.IfNoneMatch, "W/$etag")
        }.status)
        val profile = client.get("/v2/free/servers/unknown/profile")
        assertEquals(HttpStatusCode.NotFound, profile.status)
        assertEquals("no-store", profile.headers[HttpHeaders.CacheControl])
    }

    private data class Record(val endpoint: String, val revision: Long, val secret: String, val present: Boolean)
    private fun record(path: java.nio.file.Path): Record = DriverManager.getConnection("jdbc:sqlite:$path").use { db ->
        db.createStatement().use { statement ->
            statement.executeQuery("SELECT endpoint_id,revision,profile_secret,present FROM source_profiles").use {
                assertTrue(it.next())
                Record(it.getString(1), it.getLong(2), it.getString(3), it.getBoolean(4)).also { _ -> assertFalse(it.next()) }
            }
        }
    }
}
