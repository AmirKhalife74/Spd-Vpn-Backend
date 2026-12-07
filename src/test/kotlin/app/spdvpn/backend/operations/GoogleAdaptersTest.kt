package app.spdvpn.backend.operations

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.*
import io.ktor.http.*
import io.ktor.http.content.TextContent
import kotlinx.serialization.json.*
import kotlinx.coroutines.runBlocking
import kotlin.test.*

class GoogleAdaptersTest {
    private suspend fun outcome(status: HttpStatusCode,body: String): SendOutcome {
        val client=HttpClient(MockEngine { respond(body,status,headersOf(HttpHeaders.ContentType,"application/json")) })
        return try { HttpV1Messaging(client,"test-project",GoogleAccess { "synthetic-access" }).send("synthetic-device",mapOf("route" to "announcement")) } finally { client.close() }
    }
    @Test fun `only explicit UNREGISTERED invalidates registration`() = runBlocking {
        assertEquals(SendOutcome.CONFIGURATION,outcome(HttpStatusCode.NotFound,"""{"error":{"status":"NOT_FOUND"}}"""))
        assertEquals(SendOutcome.UNREGISTERED,outcome(HttpStatusCode.NotFound,"""{"error":{"details":[{"@type":"type.googleapis.com/google.firebase.fcm.v1.FcmError","errorCode":"UNREGISTERED"}]}}"""))
        assertEquals(SendOutcome.CONFIGURATION,outcome(HttpStatusCode.Forbidden,"""{"error":{"details":[{"errorCode":"SENDER_ID_MISMATCH"}]}}"""))
        assertEquals(SendOutcome.RETRYABLE,outcome(HttpStatusCode.TooManyRequests,"{}"))
        assertEquals(SendOutcome.RETRYABLE,outcome(HttpStatusCode.ServiceUnavailable,"{}"))
        assertEquals(SendOutcome.INVALID_PAYLOAD,outcome(HttpStatusCode.BadRequest,"{}"))
        assertEquals(SendOutcome.INVALID_REGISTRATION,outcome(HttpStatusCode.BadRequest,"""{"error":{"details":[{"@type":"type.googleapis.com/google.rpc.BadRequest","fieldViolations":[{"field":"message.token"}]}]}}"""))
        assertEquals(SendOutcome.ACCEPTED,outcome(HttpStatusCode.OK,"{}"))
    }
    @Test fun `GA4 uses configured stream and returns only requested aggregate counts`() = runBlocking {
        val client=HttpClient(MockEngine { request ->
            val body=Json.parseToJsonElement((request.body as TextContent).text).jsonObject
            assertEquals("456",body["dimensionFilter"]!!.jsonObject["filter"]!!.jsonObject["stringFilter"]!!.jsonObject["value"]!!.jsonPrimitive.content)
            val dimensions=body["dimensions"]!!.jsonArray.map { it.jsonObject["name"]!!.jsonPrimitive.content }
            val metric=body["metrics"]!!.jsonArray.single().jsonObject["name"]!!.jsonPrimitive.content
            val rows=when(dimensions.singleOrNull()) {
                "eventName"->listOf("vpn_connect_success" to 7,"vpn_connect_failure" to 2)
                "customEvent:tier"->listOf("free" to 4,"premium" to 3)
                "date"->listOf("20261103" to 5)
                else->listOf("" to 5)
            }
            val result=buildJsonObject {
                putJsonArray("metricHeaders") { add(buildJsonObject { put("name",metric) }) }
                put("rowCount",rows.size)
                putJsonArray("rows") { rows.forEach { (dimension,count)->add(buildJsonObject {
                    putJsonArray("dimensionValues") { if(dimensions.isNotEmpty()) add(buildJsonObject { put("value",dimension) }) }
                    putJsonArray("metricValues") { add(buildJsonObject { put("value",count.toString()) }) }
                }) } }
            }
            respond(result.toString(),HttpStatusCode.OK,headersOf(HttpHeaders.ContentType,"application/json"))
        })
        try {
            val data=Ga4Reporting(client,"123",access=GoogleAccess { "synthetic" },stream="456").fetch(7)
            assertEquals(5,data.dailyActiveUsers);assertEquals(7,data.connectionSuccesses);assertEquals(2,data.connectionFailures)
            assertEquals(4,data.freeEvents);assertEquals(3,data.premiumEvents);assertEquals(1,data.daily.size)
        } finally { client.close() }
    }
    @Test fun `GA4 malformed successful response is unavailable rather than invented zeros`() = runBlocking {
        val client=HttpClient(MockEngine { respond("{}",HttpStatusCode.OK,headersOf(HttpHeaders.ContentType,"application/json")) })
        try { assertFailsWith<IllegalArgumentException> { Ga4Reporting(client,"123",access=GoogleAccess { "synthetic" }).fetch(7) } }
        finally { client.close() }
        Unit
    }
    @Test fun `GA4 incomplete successful report cannot become zero activity`() = runBlocking {
        val client=HttpClient(MockEngine { respond("""{"metricHeaders":[{"name":"activeUsers"}],"rowCount":1}""",HttpStatusCode.OK,headersOf(HttpHeaders.ContentType,"application/json")) })
        try { assertFailsWith<IllegalArgumentException> { Ga4Reporting(client,"123",access=GoogleAccess { "synthetic" }).fetch(7) } }
        finally { client.close() }
        Unit
    }
    @Test fun `account audience comes from verified active entitlement not submitted identity`() = runBlocking {
        var requests=0
        var response="""{"success":true,"data":{"username":"synthetic-member","status":"INACTIVE","lifetime":true}}"""
        val client=HttpClient(MockEngine { requests++;respond(response,HttpStatusCode.OK,headersOf(HttpHeaders.ContentType,"application/json")) })
        try {
            val resolver=AccountIntrospection(client,"https://account.invalid/v1/account/me",Json)
            assertEquals(Audience.FREE,resolver.resolve(null).tier);assertEquals(0,requests)
            assertEquals(401,assertFailsWith<OperationException> { resolver.resolve("not-a-session") }.status);assertEquals(0,requests)
            assertEquals(Audience.FREE,resolver.resolve("Bearer synthetic-session").tier)
            response="""{"success":true,"data":{"username":"synthetic-member","status":"ACTIVE","premiumUntilEpochMillis":1}}"""
            assertEquals(Audience.FREE,resolver.resolve("Bearer synthetic-session").tier)
            response="""{"success":true,"data":{"username":"synthetic-member","status":"ACTIVE","lifetime":true}}"""
            val member=resolver.resolve("Bearer synthetic-session")
            assertEquals(Audience.PREMIUM,member.tier);assertEquals("synthetic-member",member.subject)
            assertTrue(member.validUntil<=System.currentTimeMillis()+900_000)
        } finally { client.close() }
    }

}
