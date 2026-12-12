package app.spdvpn.backend.freexray

import app.spdvpn.backend.applicationJson
import app.spdvpn.prober.process.ManagedProcess
import app.spdvpn.prober.process.ProcessStarter
import io.ktor.client.request.*
import io.ktor.client.statement.*
import io.ktor.http.*
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.application.*
import io.ktor.server.plugins.contentnegotiation.ContentNegotiation
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import okhttp3.HttpUrl.Companion.toHttpUrl
import org.junit.Assume.assumeTrue
import java.io.ByteArrayInputStream
import java.net.InetAddress
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.util.Base64
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.*

class FreeXrayPhaseTwoTest {
    private val json = applicationJson()
    private val profile = RealityProfile("relay.example.org", 443, "b1668f83-e366-4a05-83c0-02811fba63fc",
        "example.org", "chrome", Base64.getUrlEncoder().withoutPadding().encodeToString(ByteArray(32) { 7 }),
        "1234", "xtls-rprx-vision", "")
    private val success = ProbeOutcome.Passed(ProbeMetrics(250, 256_000, 3, "JP"), "1.1.1.1")

    @Test fun globalPauseIsPersistedAndDoesNotDeleteProfilesOrSourceApproval(): Unit = runBlocking {
        val catalog = catalog()
        val source = seed(catalog)
        val candidate = catalog.candidates(10).single()
        catalog.recordProbe(candidate, 11, 12, success)
        val before = catalog.sources(13).single()
        val paused = catalog.settings().copy(freeProvider="VPN_GATE", xrayCollectionEnabled=false,
            xrayProbingEnabled=false, xrayPublicationEnabled=false)
        catalog.saveSettings(paused, "fixture-admin", 14)
        assertEquals(paused, catalog.settings())
        assertEquals("DISABLED", catalog.fetchRequestStatus(source.id, 15))
        assertFalse(catalog.beginFetch(source, 1_000_000, "collector"))
        assertTrue(catalog.claimCandidates(15, 2, false).isEmpty())
        assertFalse(catalog.isCurrent(candidate, 15))
        assertTrue(catalog.published(15).isEmpty())
        var fetched = false
        FreeXrayCollector(catalog, { _: String -> fetched=true; byteArrayOf() }, { 15L }).collect()
        FreeXrayProber(catalog, { error("Paused prober executed") }, { 15L }, {}).sweep()
        assertFalse(fetched)
        assertEquals(before.state, catalog.sources(15).single().state)
        assertEquals(before.id, catalog.sources(15).single().id)
        assertEquals(1,catalog.candidates(15).size)
        catalog.saveSettings(paused.copy(xrayPublicationEnabled=true, xrayProbingEnabled=true), "fixture-admin",16)
        assertEquals(1,catalog.published(17).size)
        assertTrue(catalog.published(12+HEALTH_TTL_MS).isEmpty())
    }

    @Test fun stoppingCollectionDoesNotStopProbingAndStoppingProbingDoesNotRevokeFreshPublication() {
        val catalog = catalog()
        val source = seed(catalog)
        val candidate = catalog.candidates(10).single()
        catalog.recordProbe(candidate, 11, 12, success)
        catalog.setProcessing(source.id, false, true, "fixture-admin", 13)
        assertTrue(catalog.approved().isEmpty())
        assertEquals(1, catalog.candidates(14).size)
        assertEquals(1, catalog.published(14).size)
        catalog.setProcessing(source.id, true, false, "fixture-admin", 15)
        assertEquals(1, catalog.approved().size)
        assertTrue(catalog.candidates(16).isEmpty())
        assertEquals(1, catalog.published(16).size)
        assertTrue(catalog.published(12 + HEALTH_TTL_MS).isEmpty())
        catalog.recordProbe(candidate, 17, 18, success)
        catalog.setPublication(source.id, false, "fixture-admin", 19)
        assertTrue(catalog.published(20).isEmpty())
    }

    @Test fun publicationIsIndependentFromCollectionAndRechecks() {
        val catalog = catalog()
        val source = seed(catalog)
        val candidate = catalog.candidates(10).single()
        catalog.setPublication(source.id, false, "fixture-admin", 10)
        catalog.recordProbe(candidate, 11, 12, success)
        assertTrue(catalog.published(13).isEmpty())
        assertEquals(1, catalog.approved().size)
        assertEquals(1, catalog.candidates(13).size)
        assertFalse(catalog.sources(13).single().publicationEnabled)
        catalog.setPublication(source.id, true, "fixture-admin", 14)
        assertEquals(1, catalog.published(15).size)
        catalog.setPublication(source.id, false, "fixture-admin", 16)
        assertTrue(catalog.published(17).isEmpty())
        catalog.transition(source.id, SourceState.PAUSED, "fixture-admin", 18)
        assertFailsWith<IllegalArgumentException> { catalog.setPublication(source.id, true, "fixture-admin", 19) }
    }

    @Test fun publishesOnlyCurrentHealthyRevisionAndExpiresResults() {
        val catalog = catalog()
        val source = seed(catalog)
        val original = catalog.candidates(10).single()
        assertTrue(catalog.published(10).isEmpty())
        catalog.recordProbe(original, 10, 11, success)
        assertEquals("1.1.1.1", catalog.published(12).single().first.profile.host)
        assertEquals("JP", catalog.published(12).single().first.countryCode)
        assertTrue(catalog.published(11 + HEALTH_TTL_MS).isEmpty())

        catalog.apply(source, ParsedSubscription(listOf(profile.copy(fingerprint = "firefox")), 0), 20)
        val revised = catalog.candidates(21).single()
        assertNotEquals(original.revision, revised.revision)
        catalog.recordProbe(original, 21, 22, success)
        assertTrue(catalog.published(22).isEmpty())
        catalog.recordProbe(revised, 23, 24, success)
        assertEquals(revised.revision, catalog.published(24).single().first.revision)

        catalog.recordProbe(revised, 25, 26, ProbeOutcome.InfrastructureFailure)
        assertEquals(24 + HEALTH_TTL_MS, catalog.published(26).single().first.expiresAt)
        catalog.recordProbe(revised, 27, 28, ProbeOutcome.Failed("PROXIED_HTTPS"))
        assertTrue(catalog.published(28).isEmpty())
        catalog.recordProbe(revised, 27, 30, success)
        assertTrue(catalog.published(30).isEmpty())
        catalog.transition(source.id, SourceState.PAUSED, "fixture-admin", 31)
        catalog.recordProbe(revised, 32, 33, success)
        assertTrue(catalog.published(33).isEmpty())
    }

    @Test fun phaseOneDatabaseUpgradesWithoutPublishingUnprobedProfiles() {
        val path = Files.createTempDirectory("spd-xray-migration").resolve("catalog.sqlite")
        val key = ByteArray(32)
        val before = FreeXrayCatalog(path, key, json)
        seed(before)
        java.sql.DriverManager.getConnection("jdbc:sqlite:$path").use { db ->
            db.createStatement().use {
                it.execute("DROP TABLE healthy_pool_control")
                it.execute("DROP TABLE healthy_pool")
                it.execute("DROP TABLE client_health_reports")
                it.execute("DROP TABLE candidate_queue")
                it.execute("DROP TABLE collection_stage")
                it.execute("DROP TABLE free_xray_settings")
                it.execute("DROP INDEX source_profiles_endpoint")
                it.execute("DROP TABLE probe_health")
                it.execute("ALTER TABLE sources DROP COLUMN accepted_count")
                it.execute("ALTER TABLE sources DROP COLUMN fetch_status")
                it.execute("ALTER TABLE sources DROP COLUMN fetch_error_code")
                it.execute("ALTER TABLE sources DROP COLUMN publication_enabled")
                it.execute("ALTER TABLE sources DROP COLUMN collection_enabled")
                it.execute("ALTER TABLE sources DROP COLUMN probing_enabled")
                it.execute("PRAGMA user_version=1")
            }
        }
        val after = FreeXrayCatalog(path, key, json)
        assertEquals(before.sources(10), after.sources(10))
        assertEquals(profile, after.candidates(10).single().profile)
        assertTrue(after.published(10).isEmpty())
    }

    @Test fun boundedSweepRetriesOnceAndRechecksOnSchedule(): Unit = runBlocking {
        val catalog = catalog()
        val source = seed(catalog)
        catalog.apply(source, ParsedSubscription((1..6).map { profile.copy(port = 440 + it) }, 0), 1)
        var now = 200L
        val inFlight = AtomicInteger()
        val max = AtomicInteger()
        val tries = AtomicInteger()
        val worker = FreeXrayProber(catalog, {
            val count = inFlight.incrementAndGet()
            max.updateAndGet { n -> maxOf(n, count) }
            try {
                delay(10)
                if (tries.incrementAndGet() <= 2) ProbeOutcome.Failed("PROXIED_HTTPS") else success
            } finally {
                inFlight.decrementAndGet()
            }
        }, { now }, {})
        worker.sweep()
        assertEquals(2, max.get())
        assertEquals(4, tries.get())
        assertEquals(2, catalog.published(now).size)
        worker.sweep()
        assertEquals(6, tries.get())
        worker.sweep()
        assertEquals(8, tries.get())
        assertEquals(6, catalog.published(now).size)
        now += RECHECK_MS
        worker.sweep()
        assertEquals(14, tries.get())
    }

    @Test fun blocksPrivateMixedDnsAndCleansUpProcessOnStartupFailure(): Unit = runBlocking {
        val root = Files.createTempDirectory("spd-xray-process-fixture")
        val url = "https://bench.example.org/health".toHttpUrl()
        val config = XrayProbeConfig(Path.of("/fixture/xray"), url, url, url, "1.1.1.1", 1)
        var started = 0
        val starter = ProcessStarter { command, directory ->
            started++
            assertFalse(command.any { it.contains(profile.userId) })
            assertTrue(Files.readString(directory.resolve("client.json")).contains(profile.userId))
            object : ManagedProcess {
                override val output = ByteArrayInputStream(byteArrayOf())
                override val isAlive = false
                override fun waitFor(timeoutMillis: Long) = true
                override fun exitValue() = 1
                override fun destroy() = Unit
                override fun destroyForcibly() = Unit
                override fun closeStreams() = Unit
            }
        }
        val blocked = XrayProcessRunner(config, starter, root) {
            arrayOf(InetAddress.getByName("1.1.1.1"), InetAddress.getByName("127.0.0.1"))
        }
        assertEquals(ProbeOutcome.Failed("ENDPOINT_ADDRESS"), blocked.use { it.run(profile) })
        assertEquals(0, started)
        val runner = XrayProcessRunner(config, starter, root) { arrayOf(InetAddress.getByName("1.1.1.1")) }
        assertEquals(ProbeOutcome.InfrastructureFailure, runner.use { it.run(profile) })
        assertEquals(1, started)
        assertEquals(0L, Files.list(root).use { it.count() })
    }

    @Test fun xrayConfigUsesOnlyPinnedVlessForBenchmarkHosts() {
        val config = xrayProbeJson(profile, "1.1.1.1", 12000, "fixture-password", setOf("bench.example.org"))
        val parsed = json.parseToJsonElement(config).jsonObject
        val outbounds = parsed.getValue("outbounds").jsonArray
        assertEquals(listOf("blackhole", "vless"), outbounds.map { it.jsonObject.getValue("protocol").jsonPrimitive.content })
        assertContains(config, "full:bench.example.org")
        assertContains(config, "127.0.0.1")
        assertFalse(config.contains("relay.example.org"))
        assertTrue(validDnsAnswer("""{"Status":0,"Answer":[{"type":1,"name":"fixture.example.org.","data":"1.1.1.1"}]}""", "fixture.example.org", "1.1.1.1"))
        assertFalse(validDnsAnswer("""{"Status":3,"Answer":[{"type":1,"name":"fixture.example.org.","data":"1.1.1.1"}]}""", "fixture.example.org", "1.1.1.1"))
        assertFalse(validDnsAnswer("<html>", "fixture.example.org", "1.1.1.1"))
        assertFails { approvedBenchmarkUrl("https://127.0.0.1/") }
        assertFails { xrayProbeJson(profile, "127.0.0.1", 12000, "fixture-password", emptySet()) }
    }

    @Test fun publishedApiExcludesCredentialsUntilExactRevisionPasses() = testApplication {
        val runtime = fixtureRuntime()
        val source = seed(runtime.catalog, System.currentTimeMillis() - 1000)
        val candidate = runtime.catalog.candidates(System.currentTimeMillis()).single()
        val list = "/v2/free/servers"
        val profilePath = "$list/${candidate.endpointId}/profile"
        application {
            install(ContentNegotiation) { json(json) }
            routing { freeXrayPublicRoutes(runtime) }
        }
        val empty = client.get(list)
        assertFalse(empty.bodyAsText().contains(candidate.endpointId))
        assertEquals(HttpStatusCode.NotFound, client.get(profilePath).status)
        val now = System.currentTimeMillis()
        runtime.catalog.recordProbe(candidate, now - 1, now, success)
        val qualified = client.get(list)
        assertContains(qualified.bodyAsText(), candidate.endpointId)
        assertFalse(qualified.bodyAsText().contains(profile.userId))
        assertNotEquals(empty.headers[HttpHeaders.ETag], qualified.headers[HttpHeaders.ETag])
        val delivered = client.get(profilePath)
        assertEquals(HttpStatusCode.OK, delivered.status)
        assertEquals("no-store", delivered.headers[HttpHeaders.CacheControl])
        assertContains(delivered.bodyAsText(), "1.1.1.1")
        runtime.catalog.transition(source.id, SourceState.WITHDRAWN, "fixture-admin", System.currentTimeMillis())
        assertEquals(HttpStatusCode.NotFound, client.get(profilePath).status)
    }

    @Test fun authorizedLoopbackBenchmark(): Unit = runBlocking {
        val fixturePort = System.getenv("FREE_XRAY_LOOPBACK_FIXTURE_PORT")?.toInt()
        assumeTrue("An isolated REALITY fixture is required", fixturePort != null)
        val config = requireNotNull(XrayProbeConfig.open(System.getenv()))
        val fixtureKey = requireNotNull(System.getenv("FREE_XRAY_LOOPBACK_FIXTURE_KEY"))
        val processStarter = app.spdvpn.prober.process.JvmProcessStarter()
        val runner = XrayProcessRunner(config, starter = ProcessStarter { command, directory ->
            // This test-only adaptation sends the subprocess to our local REALITY fixture.
            // Production resolution and config generation still enforce the public-IP restriction.
            val path = directory.resolve("client.json")
            Files.writeString(path, Files.readString(path).replace(
                "\"address\":\"1.1.1.1\",\"port\":$fixturePort",
                "\"address\":\"127.0.0.1\",\"port\":$fixturePort",
            ))
            processStarter.start(command, directory)
        }, resolve = { arrayOf(InetAddress.getByName("1.1.1.1")) })
        val result = runner.use {
            it.run(profile.copy(serverName = "bench.example.org", port = fixturePort!!,
                publicKey = fixtureKey, shortId = "1234"))
        }
        assertTrue(result is ProbeOutcome.Passed, "Loopback REALITY probe failed: ${(result as? ProbeOutcome.Failed)?.reason}")
        val metrics = result.metrics
        println("Loopback REALITY benchmark: median ${metrics.latencyMs} ms, ${metrics.bytesPerSecond} B/s, ${metrics.successfulSamples}/3 samples")
        assertTrue(metrics.qualifies)
    }

    @Test fun authorizedLiveBenchmark(): Unit = runBlocking {
        val file = System.getenv("FREE_XRAY_AUTHORIZED_PROFILE_FILE")
        assumeTrue("An operator-authorized single profile file is required", !file.isNullOrBlank())
        val config = requireNotNull(XrayProbeConfig.open(System.getenv()))
        val input = Files.newInputStream(Path.of(file!!)).use { it.readNBytes(4097) }
        require(input.size <= 4096)
        val endpoint = VlessSubscriptionParser.parse(input).profiles.single()
        val outcome = XrayProcessRunner(config).use { it.run(endpoint) }
        if (outcome is ProbeOutcome.Passed) {
            val metrics = outcome.metrics
            println("Authorized Free Xray benchmark: median ${metrics.latencyMs} ms, ${metrics.bytesPerSecond} B/s, ${metrics.successfulSamples}/3 samples")
            assertTrue(metrics.qualifies)
        } else {
            fail("Authorized benchmark failed: " + (outcome as? ProbeOutcome.Failed)?.reason.orEmpty())
        }
    }

    private fun catalog() = FreeXrayCatalog(Files.createTempDirectory("spd-xray-health").resolve("catalog.sqlite"), ByteArray(32), json)

    private fun seed(catalog: FreeXrayCatalog, now: Long = 0): ApprovedSource {
        val id = catalog.create(FreeXraySourceDraft("Fixture", "https://feeds.example.org/feed", "authorized fixture"), "fixture-admin", now)
        catalog.transition(id, SourceState.APPROVED, "fixture-admin", now)
        return catalog.approved().single().also { catalog.apply(it, ParsedSubscription(listOf(profile), 0), now) }
    }

    private fun fixtureRuntime(): FreeXrayRuntime {
        val root = Files.createTempDirectory("spd-xray-api")
        val binary = Path.of("/bin/sh")
        val sha = MessageDigest.getInstance("SHA-256").digest(Files.readAllBytes(binary)).joinToString("") { "%02x".format(it) }
        return requireNotNull(FreeXrayRuntime.open(mapOf(
            "FREE_XRAY_DATABASE_PATH" to root.resolve("catalog.sqlite").toString(),
            "FREE_XRAY_CATALOG_KEY" to Base64.getEncoder().encodeToString(ByteArray(32)),
            "FREE_XRAY_SOURCE_HOSTS" to "feeds.example.org",
            "FREE_XRAY_PROBE_EXECUTABLE" to binary.toString(),
            "FREE_XRAY_PROBE_CORE_SHA256" to sha,
            "FREE_XRAY_PROBE_HTTPS_URL" to "https://bench.example.org/health",
            "FREE_XRAY_PROBE_DOWNLOAD_URL" to "https://bench.example.org/download",
            "FREE_XRAY_PROBE_DNS_URL" to "https://bench.example.org/dns?name=fixture.example.org&type=A",
            "FREE_XRAY_PROBE_DNS_EXPECTED_A" to "1.1.1.1",
        ), emptyList(), json))
    }
}
