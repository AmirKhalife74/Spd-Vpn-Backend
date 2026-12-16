package app.spdvpn.backend.analytics

import app.spdvpn.backend.premium.*
import app.spdvpn.backend.operations.*
import app.spdvpn.backend.configureApplication
import app.spdvpn.backend.applicationJson
import app.spdvpn.backend.cache.InMemoryCatalogCacheStore
import app.spdvpn.backend.config.AppConfig
import app.spdvpn.backend.service.CatalogService
import app.spdvpn.backend.source.*
import app.spdvpn.backend.vpnGateCsv
import io.ktor.server.testing.testApplication
import io.ktor.client.request.*
import io.ktor.client.statement.*
import io.ktor.http.*
import kotlinx.serialization.json.*
import java.nio.file.Path
import kotlin.time.Duration.Companion.seconds
import kotlin.test.*

class AnalyticsRoutesTest {
 @Test fun authCsrfClosedSchemaAggregateExportAndAudit()=testApplication {
    val f=PremiumFixture();f.open();f.service.security.bootstrap("analytics-admin","local-test-password-123")
    val source=CatalogService(VpnGateSource{vpnGateCsv()},VpnGateCsvParser(),InMemoryCatalogCacheStore(),300.seconds,86400.seconds);source.refresh()
    val db=OperationsDatabase("jdbc:sqlite::memory:",ByteArray(32){1})
    val ops=OperationsService(db,f.runtime.panel,deliveryMode=DeliveryMode.PAUSED)
    val config=AppConfig("https://example.test/",refreshInterval=300.seconds,fetchTimeout=5.seconds,cachePath=Path.of("unused-analytics"),maxStaleAge=86400.seconds,rateLimitRequests=10000,rateLimitWindow=60.seconds,corsAllowedHosts=listOf("*"))
    application{configureApplication(source,config,premium=f.runtime,operations=ops)}
    assertEquals(401,client.get("/admin/api/analytics/report").status.value)
    val login=client.post("/admin/api/login"){contentType(ContentType.Application.Json);header(HttpHeaders.Origin,"http://localhost");setBody("""{"username":"analytics-admin","password":"local-test-password-123"}""")}
    val cookie=login.headers[HttpHeaders.SetCookie]!!.substringBefore(';')
    val csrf=applicationJson().parseToJsonElement(login.bodyAsText()).jsonObject["data"]!!.jsonObject["csrfToken"]!!.jsonPrimitive.content
    val date=AnalyticsService.day(System.currentTimeMillis())
    val params="from=$date&to=$date"
    val report=client.get("/admin/api/analytics/report?$params"){header(HttpHeaders.Cookie,cookie)}
    assertEquals(200,report.status.value)
    val text=report.bodyAsText();assertFalse(text.contains("password"));assertFalse(text.contains("token_cipher"));assertFalse(text.contains("local-test-password"))
    val invalid=client.put("/admin/api/analytics/settings"){header(HttpHeaders.Cookie,cookie);header(HttpHeaders.Origin,"http://localhost");contentType(ContentType.Application.Json);setBody("{}")}
    assertEquals(403,invalid.status.value)
    val exported=client.get("/admin/api/analytics/export?$params"){header(HttpHeaders.Cookie,cookie)}
    assertEquals(200,exported.status.value);assertTrue(exported.bodyAsText().contains("provider_observed_bytes"))
    assertTrue(f.service.audit(0,100).items.any {it.action=="ANALYTICS_EXPORT"})
    assertEquals(401,client.post("/v2/analytics/events"){contentType(ContentType.Application.Json);setBody("""{"events":[],"channel":"ANDROID_DIRECT","versionCode":13,"androidSdk":30,"consent":true}""")}.status.value)
    val enrolled=client.post("/v2/analytics/installations"){contentType(ContentType.Application.Json);setBody("""{"accepted":true}""")}
    assertEquals(200,enrolled.status.value)
    val identity=applicationJson().parseToJsonElement(enrolled.bodyAsText()).jsonObject["data"]!!.jsonObject
    val id=identity["installationId"]!!.jsonPrimitive.content;val key=identity["credential"]!!.jsonPrimitive.content
    val batch="""{"events":[{"id":"event-one","at":${System.currentTimeMillis()},"kind":"APP_OPEN"}],"channel":"ANDROID_DIRECT","versionCode":13,"androidSdk":30,"consent":true}"""
    repeat(2){assertEquals(200,client.post("/v2/analytics/events"){header("X-Installation-Id",id);header("X-Installation-Key",key);contentType(ContentType.Application.Json);setBody(batch)}.status.value)}
    val hostile=batch.replace("\"kind\":\"APP_OPEN\"","\"kind\":\"APP_OPEN\",\"visitedDomain\":\"private.example\"")
    assertEquals(400,client.post("/v2/analytics/events"){header("X-Installation-Id",id);header("X-Installation-Key",key);contentType(ContentType.Application.Json);setBody(hostile)}.status.value)
    f.runtime.close();ops.close();db.close()
 }
}
