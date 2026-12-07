package app.spdvpn.backend.premium

import app.spdvpn.backend.cache.InMemoryCatalogCacheStore
import app.spdvpn.backend.config.AppConfig
import app.spdvpn.backend.configureApplication
import app.spdvpn.backend.service.CatalogService
import app.spdvpn.backend.source.VpnGateCsvParser
import app.spdvpn.backend.source.VpnGateSource
import app.spdvpn.backend.vpnGateCsv
import io.ktor.client.request.*
import io.ktor.client.statement.*
import io.ktor.http.*
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.*
import java.nio.file.Path
import kotlin.test.*
import kotlin.time.Duration.Companion.seconds

class AnnouncementRoutesTest {
    @Test fun `admin publishes and deletes messages without replaying history through bootstrap`() = testApplication {
        val f = PremiumFixture()
        f.open()
        f.service.security.bootstrap("test-admin", "admin-test-password-123")
        f.create()
        val account = f.service.login(CredentialsRequest("sample-user", "test-password-12345"), "peer")
        val catalog = CatalogService(VpnGateSource { vpnGateCsv() }, VpnGateCsvParser(),
            InMemoryCatalogCacheStore(), 300.seconds, 86_400.seconds).also { it.refresh() }
        val config = AppConfig("https://example.test/", refreshInterval = 300.seconds, fetchTimeout = 5.seconds,
            cachePath = Path.of("unused-test-cache"), maxStaleAge = 86_400.seconds, rateLimitRequests = 10_000,
            rateLimitWindow = 60.seconds, corsAllowedHosts = listOf("*"))
        application { configureApplication(catalog, config, premium = f.runtime) }

        val route = "/admin/api/announcements"
        suspend fun bootstrap(platform: String = "ANDROID_DIRECT"): JsonArray {
            val response = client.get("/v1/app/bootstrap?platform=$platform&versionCode=1")
            assertEquals(HttpStatusCode.OK, response.status)
            assertEquals("no-store", response.headers[HttpHeaders.CacheControl])
            return response.data().jsonObject.getValue("announcements").jsonArray
        }
        assertTrue(bootstrap().isEmpty())
        assertEquals(HttpStatusCode.Unauthorized, client.get("$route?limit=1").status)
        assertEquals(HttpStatusCode.Unauthorized, client.get(route) { bearerAuth(account.accessToken) }.status)
        assertEquals(HttpStatusCode.Unauthorized, client.delete("$route/missing") {
            header(HttpHeaders.Origin, f.config.adminOrigin)
            bearerAuth(account.accessToken)
        }.status)

        val login = client.post("/admin/api/login") {
            header(HttpHeaders.Origin, f.config.adminOrigin)
            contentType(ContentType.Application.Json)
            setBody("""{"username":"test-admin","password":"admin-test-password-123"}""")
        }
        val cookie = login.headers[HttpHeaders.SetCookie]!!.substringBefore(';')
        val csrf = login.data().jsonObject.getValue("csrfToken").jsonPrimitive.content
        suspend fun publish(title: String, targeted: Boolean = false): String = client.post(route) {
            header(HttpHeaders.Origin, f.config.adminOrigin)
            header(HttpHeaders.Cookie, cookie)
            header("X-CSRF-Token", csrf)
            contentType(ContentType.Application.Json)
            val platforms = if (targeted) """["ANDROID_DIRECT"]""" else "[]"
            setBody("""{"title":"$title","message":"Complete body","platforms":$platforms}""")
        }.data().id()
        suspend fun delete(id: String, token: String? = csrf, origin: String = f.config.adminOrigin) =
            client.delete("$route/$id") {
                header(HttpHeaders.Origin, origin)
                header(HttpHeaders.Cookie, cookie)
                token?.let { header("X-CSRF-Token", it) }
            }
        suspend fun list(query: String = "") = client.get(route + query) { header(HttpHeaders.Cookie, cookie) }.data()

        val first = publish("First")
        assertEquals(first, bootstrap().single().id())
        val second = publish("Second", targeted = true)
        assertEquals(second, bootstrap().single().id())
        assertTrue(bootstrap("ANDROID_PLAY").isEmpty())

        val history = list().jsonArray
        assertEquals(listOf(second, first), history.map { it.id() })
        assertFalse(history[1].jsonObject.getValue("enabled").jsonPrimitive.boolean)
        val page = list("?offset=1&limit=1").jsonObject
        assertEquals(2, page.getValue("total").jsonPrimitive.int)
        val old = page.getValue("items").jsonArray.single().jsonObject
        assertFalse(old.getValue("active").jsonPrimitive.boolean)
        assertEquals("Complete body", old.getValue("announcement").jsonObject.getValue("message").jsonPrimitive.content)

        assertEquals(HttpStatusCode.Forbidden, delete(second, token = null).status)
        assertEquals(HttpStatusCode.Forbidden, delete(second, token = "incorrect").status)
        assertEquals(HttpStatusCode.Forbidden, delete(second, origin = "https://foreign.test").status)
        assertEquals(second, bootstrap().single().id())
        assertEquals(HttpStatusCode.OK, delete(first).status)
        assertEquals(second, bootstrap().single().id())
        val third = publish("Third")
        assertEquals(third, bootstrap().single().id())
        assertEquals(HttpStatusCode.OK, delete(third).status)
        assertTrue(bootstrap().isEmpty())
        assertEquals(listOf(second), list().jsonArray.map { it.id() })
        assertEquals(HttpStatusCode.NotFound, delete(third).status)
        assertEquals(HttpStatusCode.NotFound, client.put("$route/$third") {
            header(HttpHeaders.Origin, f.config.adminOrigin)
            header(HttpHeaders.Cookie, cookie)
            header("X-CSRF-Token", csrf)
            contentType(ContentType.Application.Json)
            setBody("""{"title":"Replaced","message":"Should never reappear"}""")
        }.status)
        assertTrue(bootstrap().isEmpty())
    }

    private suspend fun HttpResponse.data(): JsonElement {
        assertEquals(HttpStatusCode.OK, status)
        return Json.parseToJsonElement(bodyAsText()).jsonObject.getValue("data")
    }

    private fun JsonElement.id() = jsonObject.getValue("id").jsonPrimitive.content
}
