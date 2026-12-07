package app.spdvpn.backend.premium

import app.spdvpn.backend.applicationJson
import app.spdvpn.backend.configureApplication
import app.spdvpn.backend.cache.InMemoryCatalogCacheStore
import app.spdvpn.backend.config.AppConfig
import app.spdvpn.backend.operations.*
import app.spdvpn.backend.service.CatalogService
import app.spdvpn.backend.source.*
import app.spdvpn.backend.vpnGateCsv
import io.ktor.client.request.*
import io.ktor.client.statement.*
import io.ktor.http.*
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.*
import java.nio.file.Path
import kotlin.test.*
import kotlin.time.Duration.Companion.seconds

class NotificationRoutesTest {
    private suspend fun catalog()=CatalogService(VpnGateSource { vpnGateCsv() },VpnGateCsvParser(),InMemoryCatalogCacheStore(),300.seconds,86400.seconds).also { it.refresh() }
    private fun config()=AppConfig("https://example.test/",refreshInterval=300.seconds,fetchTimeout=5.seconds,cachePath=Path.of("unused-test-cache"),maxStaleAge=86400.seconds,rateLimitRequests=10_000,rateLimitWindow=60.seconds,corsAllowedHosts=listOf("*"))
    @Test fun `new endpoints stay present with operations disabled and legacy APIs still work`() = testApplication {
        val f=PremiumFixture();f.open();val catalog=catalog()
        application { configureApplication(catalog,config(),premium=f.runtime) }
        for(path in listOf("push-tokens/register","push-tokens/delete")) {
            val r=client.post("/v1/app/$path") { contentType(ContentType.Application.Json);setBody("""{"token":"synthetic_registration_token_123456","installationId":"00000000-0000-0000-0000-000000000001","platform":"ANDROID_DIRECT","appVersionCode":1,"appVersionName":"1.0"}""") }
            assertEquals(503,r.status.value);assertTrue(r.bodyAsText().contains("PUSH_NOT_CONFIGURED"))
        }
        assertEquals(200,client.get("/v1/app/bootstrap?platform=ANDROID_DIRECT&versionCode=1").status.value)
        assertEquals(200,client.get("/v1/product").status.value)
        assertEquals(401,client.get("/admin/api/users").status.value)
        assertEquals(401,client.get("/admin/api/notifications").status.value)
    }
    @Test fun `issuance consent and proof are independent from admin origin csrf and account fields`() = testApplication {
        val f=PremiumFixture();f.open();f.service.security.bootstrap("test-admin","admin-test-password-123")
        val db=OperationsDatabase("jdbc:sqlite::memory:",ByteArray(32){1});val ops=OperationsService(db,f.runtime.panel,deliveryMode=DeliveryMode.PAUSED)
        val catalog=catalog();application { configureApplication(catalog,config(),premium=f.runtime,operations=ops) }
        try {
            suspend fun post(path:String,body:String,key:String?=null)=client.post(path) { contentType(ContentType.Application.Json);setBody(body);key?.let { header("X-Installation-Key",it) } }
            assertEquals(400,post("/v1/app/installations/enroll","{}").status.value)
            val issued=post("/v1/app/installations/enroll","""{"notificationsAllowed":true,"installationId":"attacker-chosen"}""")
            assertEquals(200,issued.status.value);assertEquals("no-store",issued.headers[HttpHeaders.CacheControl])
            val data=Json.parseToJsonElement(issued.bodyAsText()).jsonObject["data"]!!.jsonObject
            val id=data["installationId"]!!.jsonPrimitive.content;val key=data["credential"]!!.jsonPrimitive.content
            assertNotEquals("attacker-chosen",id)
            val body="""{"token":"synthetic_registration_token_123456","installationId":"$id","platform":"ANDROID_DIRECT","appVersionCode":1,"appVersionName":"1.0","notificationsAllowed":true,"tier":"PREMIUM"}"""
            assertEquals(401,post("/v1/app/push-tokens/register",body).status.value)
            val ack=post("/v1/app/push-tokens/register",body,key);assertEquals(200,ack.status.value)
            assertFalse(ack.bodyAsText().contains(key));assertFalse(ack.bodyAsText().contains("synthetic_registration"))
            assertEquals(0,db.transaction { query("SELECT count(*) FROM registrations WHERE tier='PREMIUM'") { it.getInt(1) }.single() })
            val login=client.post("/admin/api/login") { header(HttpHeaders.Origin,"http://localhost");contentType(ContentType.Application.Json);setBody("""{"username":"test-admin","password":"admin-test-password-123"}""") }
            val cookie=login.headers[HttpHeaders.SetCookie]!!.substringBefore(';');val csrf=Json.parseToJsonElement(login.bodyAsText()).jsonObject["data"]!!.jsonObject["csrfToken"]!!.jsonPrimitive.content
            suspend fun draft(token:String?=csrf,origin:String="http://localhost")=client.post("/admin/api/notifications") { header(HttpHeaders.Cookie,cookie);header(HttpHeaders.Origin,origin);token?.let { header("X-CSRF-Token",it) };contentType(ContentType.Application.Json);setBody("""{"title":"Safe notice","message":"Plain message"}""") }
            assertEquals(403,draft(null).status.value);assertEquals(403,draft(origin="https://foreign.test").status.value);assertEquals(201,draft().status.value)
            assertEquals(403,post("/v1/app/push-tokens/delete",body,"x".repeat(43)).status.value)
            assertEquals(200,post("/v1/app/push-tokens/delete",body,key).status.value)
        } finally { db.close() }
    }
}
