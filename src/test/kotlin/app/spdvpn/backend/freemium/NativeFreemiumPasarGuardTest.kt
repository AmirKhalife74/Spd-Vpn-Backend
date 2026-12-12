package app.spdvpn.backend.freemium

import app.spdvpn.backend.premium.*
import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import java.net.InetSocketAddress
import java.time.Instant
import kotlin.test.*

/** Synthetic loopback API contract; never contacts or mutates a deployed PasarGuard. */
class NativeFreemiumPasarGuardTest {
    @Test fun nativeTemplatesAndAbsoluteUserUpdatePreserveProxySettingsAndUsedTraffic()=runBlocking<Unit> {
        fixture { base,requests,settings,mutate ->
            val native=adapter(base,settings)
            val target=SyncTarget(System.currentTimeMillis()+110_000,20_000_000)
            val username="fm_"+"a".repeat(28)
            val created=native.create(username,"SPD_FREEMIUM:fixture",target)
            assertEquals(100L,created.id)
            assertTrue(requests.any { it.first=="POST /api/user/from_template" && it.second?.get("user_template_id")?.jsonPrimitive?.long==21L })
            mutate(3_000_000L)
            val upgraded=native.update(100,SyncTarget(System.currentTimeMillis()+1_790_000,253_000_000))
            assertEquals(3_000_000L,upgraded.usedBytes)
            assertEquals(created.username,upgraded.username)
            val update=requests.last { it.first=="PUT /api/user/by-id/100" }.second!!
            assertEquals(setOf("expire","data_limit","status"),update.keys)
            assertFalse("proxy_settings" in update || "reset_usages" in update || "group_ids" in update)
            assertEquals(253_000_000L,update["data_limit"]!!.jsonPrimitive.long)
            native.close()
        }
    }
    @Test fun broadPremiumScopeAndResettingTemplatesAreRejectedBeforeWrites()=runBlocking<Unit> {
        fixture(broadRole=true) { base,requests,settings,_ ->
            val native=adapter(base,settings)
            assertFailsWith<FreemiumProblem>{native.create("fm_"+"a".repeat(28),"SPD_FREEMIUM:fixture",SyncTarget(System.currentTimeMillis()+110_000,20_000_000))}
            assertTrue(requests.none{it.first.startsWith("POST /api/user")});native.close()
        }
        fixture(resetUsages=true) { base,requests,settings,_ ->
            val native=adapter(base,settings)
            assertFailsWith<FreemiumProblem>{native.create("fm_"+"a".repeat(28),"SPD_FREEMIUM:fixture",SyncTarget(System.currentTimeMillis()+110_000,20_000_000))}
            assertTrue(requests.none{it.first.startsWith("POST /api/user")});native.close()
        }
    }
    private fun adapter(base:String,settings:FreemiumSettings)=NativeFreemiumPasarGuard(HttpPasarGuard(PremiumConfig(
        pasarGuardUrl=base,pasarGuardUsername="synthetic_freemium_admin",pasarGuardPassword="synthetic-only-password",
        pasarGuardGroupIds=listOf(20),allowLocalPasarGuardHttp=true)),setOf(20),21,22,{settings})
    private suspend fun fixture(broadRole:Boolean=false,resetUsages:Boolean=false,block:suspend(String,MutableList<Pair<String,JsonObject?>>,FreemiumSettings,(Long)->Unit)->Unit) {
        val requests=java.util.Collections.synchronizedList(mutableListOf<Pair<String,JsonObject?>>())
        var used=0L;var quota=20_000_000L;var expiry=System.currentTimeMillis()+120_000
        val settings=FreemiumSettings(enabled=true,eligibleServers=listOf("server"))
        val server=HttpServer.create(InetSocketAddress("127.0.0.1",0),0)
        server.createContext("/"){exchange ->
            val path=exchange.requestURI.path
            val raw=exchange.requestBody.use{it.readBytes().toString(Charsets.UTF_8)}
            val body=runCatching{Json.parseToJsonElement(raw).jsonObject}.getOrNull()
            requests += "${exchange.requestMethod} $path" to body
            fun user()=buildJsonObject{put("id",100);put("username","fm_"+"a".repeat(28));put("note","SPD_FREEMIUM:fixture");put("status","active");put("used_traffic",used);put("data_limit",quota);put("expire",Instant.ofEpochMilli(expiry).toString())}.toString()
            val reply=when {
                path=="/api/admin/token" -> """{"access_token":"synthetic_token_long_enough_123456"}"""
                path=="/api/admin" -> """{"role":{"name":"SPD_Freemium_Runtime","limits":{"max_users":5000,"expire_max":1800,"data_limit_max":5000000000},"is_owner":false,"permissions":{"users":{"create":true,"read":{"scope":${if(broadRole)2 else 1}},"update":{"scope":1}}},"access":{"require_template":false,"allowed_group_ids":[20],"allowed_template_ids":[21,22]},"features":{"can_use_reset_strategy":false,"can_use_next_plan":false}}}"""
                path=="/api/group/20" -> """{"id":20,"name":"SPD_Freemium","is_disabled":false,"inbound_tags":["test-vless-reality"]}"""
                path.startsWith("/api/user_template/") -> {
                    val temporary=path.endsWith("/21")
                    """{"name":"${if(temporary)"SPD_Freemium_Temporary" else "SPD_Freemium_Rewarded"}","id":${if(temporary)21 else 22},"group_ids":[20],"is_disabled":false,"reset_usages":$resetUsages,"status":"active","data_limit_reset_strategy":"no_reset","expire_duration":${if(temporary)120 else 1800},"data_limit":${if(temporary)20000000 else 250000000}}"""
                }
                path=="/api/user/from_template" -> user()
                path=="/api/user/by-id/100" -> {
                    if(exchange.requestMethod=="PUT"){quota=body!!["data_limit"]!!.jsonPrimitive.long;expiry=Instant.parse(body["expire"]!!.jsonPrimitive.content).toEpochMilli()};user()
                }
                else -> "{}"
            }
            val bytes=reply.toByteArray();exchange.responseHeaders.add("Content-Type","application/json");exchange.sendResponseHeaders(200,bytes.size.toLong());exchange.responseBody.use{it.write(bytes)}
        }
        server.start()
        try{block("http://127.0.0.1:${server.address.port}",requests,settings,{used=it})}finally{server.stop(0)}
    }
}
