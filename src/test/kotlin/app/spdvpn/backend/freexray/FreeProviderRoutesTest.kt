package app.spdvpn.backend.freexray

import app.spdvpn.backend.applicationJson
import io.ktor.server.testing.testApplication
import io.ktor.server.application.install
import io.ktor.server.routing.routing
import io.ktor.server.plugins.contentnegotiation.ContentNegotiation
import io.ktor.serialization.kotlinx.json.json
import io.ktor.client.request.get
import io.ktor.client.statement.bodyAsText
import io.ktor.http.HttpStatusCode
import kotlin.test.*

class FreeProviderRoutesTest {
    @Test fun absentXrayRuntimeDefaultsToLegacyProviderWithoutLeakingConfiguration() = testApplication {
        application { install(ContentNegotiation) { json(applicationJson()) }; routing { freeXrayPublicRoutes() } }
        val response=client.get("/v2/free/provider")
        assertEquals(HttpStatusCode.OK,response.status)
        assertEquals("no-store",response.headers["Cache-Control"])
        assertContains(response.bodyAsText(),"\"provider\":\"VPN_GATE\"")
        assertContains(response.bodyAsText(),"\"vpnGateProbingEnabled\":true")
        assertFalse(response.bodyAsText().contains("source"))
    }
}
