package app.spdvpn.backend.premium

import app.spdvpn.backend.*
import app.spdvpn.backend.cache.InMemoryCatalogCacheStore
import app.spdvpn.backend.config.AppConfig
import app.spdvpn.backend.service.CatalogService
import app.spdvpn.backend.source.*
import io.ktor.server.testing.testApplication
import io.ktor.client.request.*
import io.ktor.client.statement.*
import io.ktor.http.*
import kotlinx.serialization.json.*
import java.nio.file.Path
import kotlin.test.*
import kotlin.time.Duration.Companion.seconds

class VpnFeatureRoutesTest {
 @Test fun authCsrfAllCombinationsPublicDenialAndAudit()=testApplication {
  val f=PremiumFixture();f.open();val premium=f.create("feature-member");f.service.synchronizePending();f.service.security.bootstrap("feature-admin","fixture-admin-password")
  val catalog=CatalogService(VpnGateSource{vpnGateCsv()},VpnGateCsvParser(),InMemoryCatalogCacheStore(),300.seconds,86400.seconds);catalog.refresh()
  val config=AppConfig("https://example.test/",refreshInterval=300.seconds,fetchTimeout=5.seconds,cachePath=Path.of("unused-features"),maxStaleAge=86400.seconds,rateLimitRequests=10000,rateLimitWindow=60.seconds,corsAllowedHosts=listOf("*"))
  application {configureApplication(catalog,config,premium=f.runtime)}
  assertEquals(401,client.get("/admin/api/vpn-features").status.value)
  val login=client.post("/admin/api/login"){contentType(ContentType.Application.Json);header(HttpHeaders.Origin,"http://localhost");setBody("""{"username":"feature-admin","password":"fixture-admin-password"}""")}
  val cookie=login.headers[HttpHeaders.SetCookie]!!.substringBefore(';')
  val csrf=applicationJson().parseToJsonElement(login.bodyAsText()).jsonObject["data"]!!.jsonObject["csrfToken"]!!.jsonPrimitive.content
  assertEquals(403,client.put("/admin/api/vpn-features"){header(HttpHeaders.Cookie,cookie);contentType(ContentType.Application.Json);setBody("{}")}.status.value)
  val member=client.post("/v1/account/login"){contentType(ContentType.Application.Json);setBody("""{"username":"feature-member","password":"test-password-12345"}""")}
  assertEquals(200,member.status.value)
  val token=applicationJson().parseToJsonElement(member.bodyAsText()).jsonObject["data"]!!.jsonObject["accessToken"]!!.jsonPrimitive.content
  var revision=0
  for((free,fm) in listOf(false to true,false to false,true to false,true to true)) {
   val saved=client.put("/admin/api/vpn-features"){header(HttpHeaders.Cookie,cookie);header(HttpHeaders.Origin,"http://localhost");header("X-CSRF-Token",csrf);contentType(ContentType.Application.Json);setBody("""{"freeEnabled":$free,"freemiumEnabled":$fm,"expectedRevision":${revision++}}""")};assertEquals(200,saved.status.value)
   val bootstrap=client.get("/v1/app/bootstrap?platform=ANDROID_DIRECT&versionCode=13");assertEquals(200,bootstrap.status.value)
   val flags=applicationJson().parseToJsonElement(bootstrap.bodyAsText()).jsonObject["data"]!!.jsonObject["vpnFeatures"]!!.jsonObject
   assertEquals(free,flags["freeEnabled"]!!.jsonPrimitive.boolean);assertEquals(fm,flags["freemiumEnabled"]!!.jsonPrimitive.boolean)
   for(path in listOf("/v1/countries","/v1/servers","/v2/free/servers"))assertEquals(if(free)200 else 403,client.get(path).status.value,path)
   assertEquals(if(free)404 else 403,client.get("/v1/servers/missing/config").status.value)
   assertEquals(if(free)404 else 403,client.get("/v2/free/servers/missing/profile").status.value)
   assertEquals(200,client.get("/v1/product").status.value)
   assertEquals(200,client.get("/v1/account/me"){bearerAuth(token)}.status.value)
   assertEquals(200,client.get("/v1/premium/servers"){bearerAuth(token)}.status.value)
  }
  assertEquals(4,f.service.audit(0,100).items.count {it.action.startsWith("VPN_FEATURES_CHANGED:")})
  f.runtime.close()
 }
}
