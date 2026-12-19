package app.spdvpn.backend.freemium

import app.spdvpn.backend.*
import app.spdvpn.backend.cache.InMemoryCatalogCacheStore
import app.spdvpn.backend.config.AppConfig
import app.spdvpn.backend.operations.*
import app.spdvpn.backend.premium.*
import app.spdvpn.backend.service.CatalogService
import app.spdvpn.backend.source.*
import io.ktor.client.request.*
import io.ktor.client.statement.bodyAsText
import io.ktor.http.*
import io.ktor.server.testing.testApplication
import kotlinx.serialization.json.*
import java.nio.file.Path
import java.nio.file.Files
import java.security.KeyPairGenerator
import java.security.Signature
import java.util.Base64
import kotlin.test.*
import kotlin.time.Duration.Companion.seconds

class FreemiumRoutesTest {
    @Test fun anonymousConsentOwnershipSignedRewardAndPremiumIsolation()=testApplication {
        val premium=PremiumFixture();premium.open()
        val user=premium.create();premium.service.synchronizePending()
        val premiumBefore=premium.pg.users.toMap()
        val json=applicationJson();val store=FreemiumStore(Files.createTempDirectory("fm-http").resolve("freemium.sqlite"),json)
        store.save(FreemiumSettings(enabled=true,eligibleServers=listOf("server")),"fixture",premium.now)
        val pg=object:PasarGuard {
            override val configured=true
            var remote:RemoteUser?=null
            override suspend fun byId(id:Long)=remote
            override suspend fun byUsername(username:String)=remote?.takeIf{it.username==username}
            override suspend fun create(username:String,marker:String,target:SyncTarget)=RemoteUser(100,username,"active",target.expiresAtEpochMillis,target.quotaBytes,0,marker).also{remote=it}
            override suspend fun update(id:Long,target:SyncTarget)=remote!!.copy(status=if(target.disabled)"disabled" else "active",expiresAtEpochMillis=target.expiresAtEpochMillis,quotaBytes=target.quotaBytes).also{remote=it}
            override suspend fun profiles(id:Long)=emptyList<IssuedProfile>()
        }
        val service=FreemiumService(store,pg){premium.now}
        val keys=KeyPairGenerator.getInstance("EC").apply{initialize(256)}.generateKeyPair()
        val runtime=FreemiumRuntime(service,AdMobSsv("123456",{keys.public}){premium.now},pg)
        val db=OperationsDatabase("jdbc:sqlite::memory:",ByteArray(32){1})
        val operations=OperationsService(db,premium.runtime.panel,now={premium.now})
        val catalog=CatalogService(VpnGateSource{vpnGateCsv()},VpnGateCsvParser(),InMemoryCatalogCacheStore(),300.seconds,86400.seconds).also{it.refresh()}
        val config=AppConfig("https://example.test/",refreshInterval=300.seconds,fetchTimeout=5.seconds,cachePath=Path.of("unused-fm-cache"),maxStaleAge=86400.seconds,rateLimitRequests=10000,rateLimitWindow=60.seconds,corsAllowedHosts=listOf("*"))
        application{configureApplication(catalog,config,premium=premium.runtime,operations=operations,freemium=runtime)}
        try {
            assertEquals(401,client.get("/admin/api/freemium/settings").status.value)
            assertEquals(400,client.post("/v2/freemium/installation"){contentType(ContentType.Application.Json);setBody("""{"accepted":false}""")}.status.value)
            val enrollment=client.post("/v2/freemium/installation"){contentType(ContentType.Application.Json);setBody("""{"accepted":true}""")}
            assertEquals(200,enrollment.status.value)
            val identity=Json.parseToJsonElement(enrollment.bodyAsText()).jsonObject["data"]!!.jsonObject
            val id=identity["installationId"]!!.jsonPrimitive.content;val key=identity["credential"]!!.jsonPrimitive.content
            suspend fun post(path:String,body:String="",proof:String=key)=client.post(path){header("X-Installation-Id",id);header("X-Installation-Key",proof);contentType(ContentType.Application.Json);setBody(body)}
            val body="""{"operation":"operation-key-http-1","accepted":true}"""
            assertEquals(403,post("/v2/freemium/sessions",body,"x".repeat(43)).status.value)
            val start=post("/v2/freemium/sessions",body)
            assertEquals(200,start.status.value);assertEquals("no-store",start.headers[HttpHeaders.CacheControl])
            val session=Json.parseToJsonElement(start.bodyAsText()).jsonObject["data"]!!.jsonObject["id"]!!.jsonPrimitive.content
            val offer=post("/v2/freemium/sessions/$session/offer")
            val data=Json.parseToJsonElement(offer.bodyAsText()).jsonObject["data"]!!.jsonObject["customData"]!!.jsonPrimitive.content
            val signed="ad_network=1&ad_unit=123456&custom_data=$data&reward_amount=1&reward_item=freemium&timestamp=${premium.now}&transaction_id=http-fixture-transaction"
            val signature=Signature.getInstance("SHA256withECDSA").run{initSign(keys.private);update(signed.toByteArray());Base64.getUrlEncoder().withoutPadding().encodeToString(sign())}
            val callback="$signed&signature=$signature&key_id=1"
            val setup=signed.replace("ad_unit=123456&","ad_unit=1234567890&")
                .replace("transaction_id=http-fixture-transaction","transaction_id=console-setup")
            val setupSignature=Signature.getInstance("SHA256withECDSA").run {
                initSign(keys.private);update(setup.toByteArray());Base64.getUrlEncoder().withoutPadding().encodeToString(sign())
            }
            assertEquals(200,client.get("/v2/freemium/ssv?$setup&signature=$setupSignature&key_id=1").status.value)
            assertEquals(0,service.status(session,id).rewardCount)
            assertEquals(50_000_000L,pg.remote!!.quotaBytes)
            // Setup acknowledgement must not consume this real offer or create a grant.
            premium.runtime.panel.updateVpnFeatures(app.spdvpn.backend.panel.VpnFeatureUpdate(true,false,0))
            assertEquals(503,client.post("/v2/freemium/installation"){contentType(ContentType.Application.Json);setBody("""{"accepted":true}""")}.status.value)
            assertEquals(503,post("/v2/freemium/sessions",body.replace("http-1","http-2")).status.value)
            assertEquals(503,post("/v2/freemium/sessions/$session/offer").status.value)
            assertEquals(200,post("/v2/freemium/sessions",body).status.value) // same owned session, no new grant
            assertEquals(200,client.get("/v2/freemium/sessions/$session"){header("X-Installation-Id",id);header("X-Installation-Key",key)}.status.value)
            // Valid signed completion for the previously-issued offer must still be honored.


            assertEquals(403,client.get("/v2/freemium/ssv?"+callback.replace("reward_amount=1","reward_amount=2")).status.value)
            assertEquals(200,client.get("/v2/freemium/ssv?$callback").status.value)
            assertEquals(200,client.get("/v2/freemium/ssv?$callback").status.value)
            assertEquals(1,service.status(session,id).rewardCount)
            assertEquals(250_000_000L,pg.remote!!.quotaBytes)
            assertEquals(premiumBefore,premium.pg.users)
            assertEquals(0,operations.dashboard(7).activeNotificationRegistrations)
            assertEquals(200,client.get("/v1/servers").status.value)
        }finally{operations.close();db.close();premium.runtime.close()}
    }
}
