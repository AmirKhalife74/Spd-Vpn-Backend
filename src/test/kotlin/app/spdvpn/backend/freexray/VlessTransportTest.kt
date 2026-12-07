package app.spdvpn.backend.freexray

import app.spdvpn.backend.applicationJson
import kotlinx.serialization.json.*
import org.junit.Assume.assumeTrue
import java.nio.file.Files
import java.nio.file.Path
import java.util.Base64
import java.util.concurrent.TimeUnit
import kotlin.test.*

class VlessTransportTest {
    private val key = Base64.getUrlEncoder().withoutPadding().encodeToString(ByteArray(32) { 7 })
    private val user = "b1668f83-e366-4a05-83c0-02811fba63fc"
    private val endpoint = "vless://$user@relay.example.org:443?"
    private val reality = "security=reality&pbk=$key&sni=example.org"
    private val tls = "security=tls"
    private fun parse(query: String) = VlessSubscriptionParser.parse((endpoint + query).toByteArray())
    private fun profile(query: String) = parse(query).profiles.single()

    private val matrix get() = listOf(
        "$reality&fp=&headerType=none&host=example.org&path=%2F&flow=xtls-rprx-vision&packetEncoding=xudp",
        "$reality&type=grpc&serviceName=relay%2Fservice&authority=example.org&mode=multi",
        "$reality&type=xhttp&host=example.org&path=%2Ftunnel&mode=packet-up",
        "$tls&type=tcp&flow=xtls-rprx-vision",
        "$tls&type=ws&host=example.org&path=%2Fwebsocket",
        "$tls&type=httpupgrade&host=example.org&path=%2Fupgrade",
        "$tls&type=grpc&serviceName=relay&alpn=h2",
        "$tls&type=xhttp&host=example.org&path=%2Fx&mode=stream-up",
    )

    @Test fun rawDefaultsAndInertHintsKeepTheLegacyIdentity() {
        val original = profile("$reality&type=tcp&encryption=none&fp=chrome&sid=&flow=xtls-rprx-vision")
        val normalized = profile(matrix.first())
        assertEquals(original, normalized)
        assertEquals(original.identity, normalized.identity)
        val json = applicationJson()
        val legacy = JsonObject(json.encodeToJsonElement(RealityProfile.serializer(), original).jsonObject
            .filterKeys { it !in setOf("transport", "security", "transportHost", "path", "serviceName", "mode", "alpn") })
        val restored = json.decodeFromJsonElement(RealityProfile.serializer(), legacy)
        assertEquals(original.revision, restored.revision)
        assertEquals("qq", profile("$reality&fp=qq").fingerprint)
        assertEquals("random", profile("$reality&fp=random").fingerprint)
    }

    @Test fun transportAndSecuritySurviveNormalizationAndReachNativeConfig() {
        val profiles = matrix.map(::profile)
        assertEquals(listOf("raw", "grpc", "xhttp", "raw", "ws", "httpupgrade", "grpc", "xhttp"), profiles.map { it.transport })
        assertEquals(profiles.size, profiles.map { it.identity }.distinct().size)
        val grpc = vlessStreamSettings(profiles[1]).getValue("grpcSettings").jsonObject
        assertEquals("relay/service", grpc.getValue("serviceName").jsonPrimitive.content)
        assertTrue(grpc.getValue("multiMode").jsonPrimitive.boolean)
        val xhttp = vlessStreamSettings(profiles[2]).getValue("xhttpSettings").jsonObject
        assertEquals("packet-up", xhttp.getValue("mode").jsonPrimitive.content)
        val tlsSettings = vlessStreamSettings(profiles[4]).getValue("tlsSettings").jsonObject
        assertEquals("relay.example.org", tlsSettings.getValue("serverName").jsonPrimitive.content)
        assertFalse(tlsSettings.containsKey("allowInsecure"))
    }

    @Test fun unsafeAndUnsupportedInputsHaveSanitizedReasons() {
        val rejected = mapOf(
            "$tls&type=ws&allowInsecure=1" to VlessRejection.INSECURE_TLS,
            "$reality&insecure=true" to VlessRejection.INSECURE_TLS,
            "security=none&type=tcp" to VlessRejection.UNSUPPORTED_SECURITY,
            "$reality&type=ws" to VlessRejection.UNSUPPORTED_TRANSPORT,
            "$tls&type=grpc&flow=xtls-rprx-vision" to VlessRejection.UNSUPPORTED_FLOW,
            "$tls&type=ws&path=%2F%2Fexample.org" to VlessRejection.INVALID_TRANSPORT_OPTIONS,
            "$tls&type=xhttp&extra=%7B%7D" to VlessRejection.UNSUPPORTED_PARAMETER,
            "$reality&encryption=unsupported" to VlessRejection.UNSUPPORTED_ENCRYPTION,
            "$reality&sid=f" to VlessRejection.INVALID_SHORT_ID,
            "$reality&fp=unsafe" to VlessRejection.INVALID_FINGERPRINT,
            "$reality&pbk=duplicate" to VlessRejection.DUPLICATE_PARAMETER,
            "$tls&type=raw&packetEncoding=xudp" to VlessRejection.INVALID_TRANSPORT_OPTIONS,
            "$reality&type=raw&host=%2F%3F" to VlessRejection.INVALID_TRANSPORT_OPTIONS,
        )
        rejected.forEach { (query, reason) ->
            val result = parse(query)
            assertTrue(result.profiles.isEmpty())
            assertEquals(mapOf(reason to 1), result.rejectionCounts)
        }
        val private = VlessSubscriptionParser.parse((endpoint.replace("relay.example.org", "127.0.0.1") + tls).toByteArray())
        assertEquals(mapOf(VlessRejection.UNSAFE_ENDPOINT to 1), private.rejectionCounts)
    }

    @Test fun pinnedCoreAcceptsGeneratedTransportMatrix() {
        val cli = System.getenv("FREE_XRAY_TEST_CORE")
        assumeTrue("Provide the Android-pinned Xray CLI", !cli.isNullOrBlank())
        val path = Files.createTempFile("spd-xray-fixture-", ".json")
        try {
            for (query in matrix) {
                val profile = profile(query)
                Files.writeString(path, xrayProbeJson(profile, "1.1.1.1", 21080, "offline", setOf("bench.example.org")))
                val process = ProcessBuilder(Path.of(cli!!).toString(), "run", "-test", "-c", path.toString())
                    .redirectOutput(ProcessBuilder.Redirect.DISCARD).redirectError(ProcessBuilder.Redirect.DISCARD).start()
                try {
                    assertTrue(process.waitFor(5, TimeUnit.SECONDS), "Xray validation timed out")
                    assertEquals(0, process.exitValue(), "${profile.transport}/${profile.security} did not validate")
                } finally {
                    if (process.isAlive) process.destroyForcibly().waitFor(2, TimeUnit.SECONDS)
                }
            }
        } finally {
            Files.deleteIfExists(path)
        }
    }
}
