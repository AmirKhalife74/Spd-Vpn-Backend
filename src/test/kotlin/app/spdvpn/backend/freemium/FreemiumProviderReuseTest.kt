package app.spdvpn.backend.freemium

import app.spdvpn.backend.applicationJson
import app.spdvpn.backend.premium.*
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import java.net.InetSocketAddress
import java.nio.file.Files
import java.time.Instant
import kotlin.test.*

/** Existing provider contract, no administrator/group/template provisioning calls. */
class FreemiumProviderReuseTest {
    @Test fun existingProviderCreatesUniqueUsersAndExtendsAbsoluteQuotaWithoutReset()=runBlocking<Unit> {
        val requests=java.util.Collections.synchronizedList(mutableListOf<Pair<String,JsonObject?>>())
        var user:JsonObject?=null
        val premiumSnapshot=buildJsonObject{put("id",1);put("username","premium-fixture");put("data_limit",999999999)}
        val server=HttpServer.create(InetSocketAddress("127.0.0.1",0),0)
        server.createContext("/"){exchange ->
            val path=exchange.requestURI.path
            val raw=exchange.requestBody.use{it.readBytes().toString(Charsets.UTF_8)}
            val body=runCatching{Json.parseToJsonElement(raw).jsonObject}.getOrNull()
            requests += "${exchange.requestMethod} $path" to body
            var status=200
            val reply=when {
                path=="/api/admin/token" -> """{"access_token":"synthetic_token_long_enough_123456"}"""
                path.startsWith("/api/user/by-username/") -> user?.toString() ?: "{}".also{status=404}
                path=="/api/user" && exchange.requestMethod=="POST" -> {
                    user=buildJsonObject{put("id",100);put("username",body!!["username"]!!);put("note",body["note"]!!);put("status","active");put("used_traffic",0);put("data_limit",body["data_limit"]!!);put("expire",body["expire"]!!)};user.toString()
                }
                path=="/api/user/by-id/100" -> {
                    if(exchange.requestMethod=="DELETE"){user=null;status=204;""}
                    else {
                        if(exchange.requestMethod=="PUT")user=JsonObject(user!!.toMutableMap().apply{putAll(body!!)})
                        user?.toString() ?: "{}".also{status=404}
                    }
                }
                else -> "{}".also{status=404}
            }
            val bytes=reply.toByteArray();exchange.responseHeaders.add("Content-Type","application/json");exchange.sendResponseHeaders(status,if(status==204)-1 else bytes.size.toLong());exchange.responseBody.use{it.write(bytes)}
        };server.start()
        val pg=HttpPasarGuard(PremiumConfig(pasarGuardUrl="http://127.0.0.1:${server.address.port}",pasarGuardUsername="existing-spd-admin",
            pasarGuardPassword="synthetic-only-password",pasarGuardGroupIds=listOf(10),allowLocalPasarGuardHttp=true))
        try {
            val store=FreemiumStore(Files.createTempDirectory("fm-reuse").resolve("catalog.sqlite"),applicationJson())
            store.save(FreemiumSettings(enabled=true,eligibleServers=listOf("server")),"fixture",System.currentTimeMillis())
            val service=FreemiumService(store,pg)
            val session=service.start("owner",FreemiumStart("existing-provider-operation",true),"peer")
            val create=requests.first{it.first=="POST /api/user"}.second!!
            assertEquals(listOf(10),create["group_ids"]!!.jsonArray.map{it.jsonPrimitive.int})
            assertEquals(20_000_000L,create["data_limit"]!!.jsonPrimitive.long)
            assertTrue(create["username"]!!.jsonPrimitive.content.startsWith("fm_"))
            assertEquals("no_reset",create["data_limit_reset_strategy"]!!.jsonPrimitive.content)
            user=JsonObject(user!!.toMutableMap().apply{put("used_traffic",JsonPrimitive(3_000_000))})
            val offer=service.offer(session.id,"owner")
            service.reward(VerifiedReward("verified-fixture",offer.customData,System.currentTimeMillis()))
            val update=requests.last{it.first=="PUT /api/user/by-id/100"}.second!!
            assertEquals(setOf("expire","data_limit","status"),update.keys)
            assertEquals(253_000_000L,update["data_limit"]!!.jsonPrimitive.long)
            assertEquals(3_000_000L,user!!["used_traffic"]!!.jsonPrimitive.long)
            assertEquals("premium-fixture",premiumSnapshot["username"]!!.jsonPrimitive.content)
            assertTrue(requests.none{it.first.contains("template") || it.first.contains("group") || it.first.contains("role") || it.first.contains("/by-id/1 ")})
            assertEquals(1,requests.count{it.first=="POST /api/user"})
            pg.delete(100);assertNull(pg.byId(100))
        }finally{pg.close();server.stop(0)}
    }
    @Test fun runtimeUsesSharedExistingProviderWithoutNewSecretsAndDoesNotCloseIt()=runBlocking<Unit> {
        var closes=0
        val pg=object:PasarGuard {
            override val configured=true
            override suspend fun byId(id:Long):RemoteUser?=error("No provisioning during settings save")
            override suspend fun byUsername(username:String):RemoteUser?=error("No provisioning during settings save")
            override suspend fun create(username:String,marker:String,target:SyncTarget):RemoteUser=error("No provisioning during settings save")
            override suspend fun update(id:Long,target:SyncTarget):RemoteUser=error("No provisioning during settings save")
            override suspend fun profiles(id:Long)=emptyList<IssuedProfile>()
            override fun close(){closes++}
        }
        val runtime=FreemiumRuntime.open(mapOf("FREEMIUM_DATABASE_PATH" to Files.createTempDirectory("fm-existing").resolve("fm.sqlite").toString(),
            "FREEMIUM_REWARDED_SSV_AD_UNIT" to "123456"),PremiumConfig(pasarGuardGroupIds=listOf(10)),emptyList(),applicationJson(),pg)!!
        assertTrue(runtime.saveSettings(FreemiumSettings(enabled=true,eligibleServers=listOf("server")),"fixture",1).enabled)
        runtime.close();assertEquals(0,closes)
    }
}
