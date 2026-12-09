package app.spdvpn.backend.freexray

import app.spdvpn.backend.applicationJson
import io.ktor.client.request.*
import io.ktor.client.statement.*
import io.ktor.http.*
import io.ktor.serialization.kotlinx.json.json
import io.ktor.server.plugins.contentnegotiation.ContentNegotiation
import io.ktor.server.application.install
import io.ktor.server.routing.routing
import io.ktor.server.testing.testApplication
import java.nio.file.Files
import java.util.Base64
import kotlinx.serialization.json.*
import kotlin.test.*

class FreeXrayClientHealthRoutesTest {
    @Test fun strictAnonymousRouteRejectsPrivateFieldsAndOversizedBodies() = testApplication {
        val json=applicationJson()
        val runtime=FreeXrayRuntime.open(mapOf(
            "FREE_XRAY_DATABASE_PATH" to Files.createTempDirectory("health-http").resolve("catalog.sqlite").toString(),
            "FREE_XRAY_SOURCE_HOSTS" to "feeds.example.org",
            "FREE_XRAY_CATALOG_KEY" to Base64.getEncoder().encodeToString(ByteArray(32){7}),
        ),emptyList(),json)!!
        val now=System.currentTimeMillis()
        val source=runtime.catalog.create(FreeXraySourceDraft("Fixture","https://feeds.example.org/feed","authorized fixture",1440),"fixture",now)
        runtime.catalog.transition(source,SourceState.APPROVED,"fixture",now)
        val link="vless://b1668f83-e366-4a05-83c0-02811fba63fc@relay.example.org:443?security=reality&type=tcp&encryption=none&sni=example.org&fp=chrome&pbk="+Base64.getUrlEncoder().withoutPadding().encodeToString(ByteArray(32){8})
        runtime.catalog.apply(runtime.catalog.approved().single(),VlessSubscriptionParser.parse(link.toByteArray()),now)
        val c=runtime.catalog.candidates(now).single()
        val receipt=runtime.catalog.clientHealth.issue(c.endpointId,c.revision,now-61000)
        val report=FreeClientReport(receipt,c.endpointId,c.revision,"SUCCESS",200,60,65536,262144,"WIFI")
        val body=json.encodeToString(FreeClientReport.serializer(),report)
        application {
            install(ContentNegotiation){json(json)}
            routing{freeXrayPublicRoutes(runtime)}
        }
        suspend fun send(value:String)=client.post("/v2/free/client-health") { contentType(ContentType.Application.Json);setBody(value) }
        assertEquals(HttpStatusCode.BadRequest,send(body.dropLast(1)+",\"browsingUrl\":\"https://private.invalid/\"}").status)
        assertEquals(HttpStatusCode.PayloadTooLarge,send(" ".repeat(4097)).status)
        assertEquals(HttpStatusCode.BadRequest,client.post("/v2/free/client-health"){setBody(body)}.status)
        val accepted=send(body)
        assertEquals(HttpStatusCode.Accepted,accepted.status)
        assertEquals("no-store",accepted.headers[HttpHeaders.CacheControl])
        assertTrue(accepted.bodyAsText().contains("\"accepted\":true"))
        assertTrue(send(body).bodyAsText().contains("\"accepted\":false"))
        assertEquals(1,runtime.catalog.clientHealth.signals(now+1000).single().successfulSessions)
        // Accepted evidence alone never publishes an unprobed profile.
        assertTrue(runtime.catalog.published(now+1000).isEmpty())
        assertEquals(HttpStatusCode.NotFound,client.get("/v2/free/servers/${c.endpointId}/profile").status)
    }
}
