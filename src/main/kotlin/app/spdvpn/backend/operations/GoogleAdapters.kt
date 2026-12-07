package app.spdvpn.backend.operations

import com.google.auth.oauth2.GoogleCredentials
import io.ktor.client.HttpClient
import io.ktor.client.request.*
import io.ktor.client.statement.*
import io.ktor.http.*
import io.ktor.utils.io.readAvailable
import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import java.time.LocalDate
import java.time.ZoneId

internal suspend fun HttpResponse.boundedJson(json: Json): JsonObject {
    val bytes=ByteArray(64*1024+1);var offset=0;val channel=bodyAsChannel()
    try {
        while(offset<bytes.size) { val n=channel.readAvailable(bytes,offset,bytes.size-offset);if(n<0) break;offset+=n }
        require(offset<=64*1024) { "GOOGLE_RESPONSE_LIMIT" }
        return json.parseToJsonElement(bytes.decodeToString(0,offset)).jsonObject
    } finally { channel.cancel(null) }
}
fun interface GoogleAccess { suspend fun token(): String }
class AdcAccess(private val scope: String): GoogleAccess, AutoCloseable {
    private val credentials by lazy { GoogleCredentials.getApplicationDefault().createScoped(listOf(scope)) }
    // Blocking credential providers cannot occupy an unbounded IO pool or hold the caller past its budget.
    private val executor=java.util.concurrent.ThreadPoolExecutor(1,1,30,java.util.concurrent.TimeUnit.SECONDS,
        java.util.concurrent.ArrayBlockingQueue<Runnable>(1),java.util.concurrent.ThreadFactory { task ->
            Thread(task,"spd-google-auth").apply { isDaemon=true }
        },java.util.concurrent.ThreadPoolExecutor.AbortPolicy())
    override suspend fun token(): String = withTimeout(3_000) {
        suspendCancellableCoroutine { continuation ->
            try {
                val future=executor.submit {
                    try {
                        synchronized(this@AdcAccess) {
                            credentials.refreshIfExpired()
                            if(continuation.isActive) continuation.resumeWith(Result.success(credentials.accessToken.tokenValue))
                        }
                    } catch(_:Exception) {
                        if(continuation.isActive) continuation.resumeWith(Result.failure(IllegalStateException("GOOGLE_AUTH_UNAVAILABLE")))
                    }
                }
                continuation.invokeOnCancellation { future.cancel(true) }
            } catch(_:java.util.concurrent.RejectedExecutionException) {
                continuation.resumeWith(Result.failure(IllegalStateException("GOOGLE_AUTH_BUSY")))
            }
        }
    }
    override fun close() { executor.shutdownNow() }
}
class HttpV1Messaging(
    private val client: HttpClient, private val project: String,
    private val access: GoogleAccess = AdcAccess("https://www.googleapis.com/auth/firebase.messaging"),
    private val json: Json = Json { ignoreUnknownKeys=true },
): MessagingAdapter, AutoCloseable {
    init { require(project.matches(Regex("[a-z][a-z0-9-]{4,62}"))) { "FCM_PROJECT_INVALID" } }
    override fun close() { (access as? AutoCloseable)?.close() }
    override var retryAfterMillis: Long = 0L
        private set
    override suspend fun send(token: String,payload: Map<String,String>): SendOutcome {
        val response=client.post("https://fcm.googleapis.com/v1/projects/$project/messages:send") {
            bearerAuth(access.token());contentType(ContentType.Application.Json)
            setBody(buildJsonObject { putJsonObject("message") {
                put("token",token);putJsonObject("data") { payload.forEach { (k,v)->put(k,v) } }
                putJsonObject("android") { put("priority","HIGH");put("ttl","3600s") }
            } }.toString())
        }
        if(response.status.value==200) { response.bodyAsChannel().cancel(null);return SendOutcome.ACCEPTED }
        retryAfterMillis=response.headers[HttpHeaders.RetryAfter]?.let { value ->
            (value.toLongOrNull()?.coerceIn(0,86_400)?.times(1000) ?: runCatching {
                java.time.ZonedDateTime.parse(value,java.time.format.DateTimeFormatter.RFC_1123_DATE_TIME).toInstant().toEpochMilli()-System.currentTimeMillis()
            }.getOrDefault(0)).coerceIn(0,86_400_000)
        } ?: 0
        if(response.status.value==429 || response.status.value>=500) { response.bodyAsChannel().cancel(null);return SendOutcome.RETRYABLE }
        val body=try { response.boundedJson(json) } catch(cancel:CancellationException) { throw cancel } catch(_:Exception) { return SendOutcome.CONFIGURATION }
        val details=((body["error"] as? JsonObject)?.get("details") as? JsonArray).orEmpty()
        val codes=details
            .mapNotNull { (it as? JsonObject)?.takeIf { value -> value["@type"]?.jsonPrimitive?.contentOrNull=="type.googleapis.com/google.firebase.fcm.v1.FcmError" }?.get("errorCode")?.jsonPrimitive?.contentOrNull }
        val tokenFields=details.filterIsInstance<JsonObject>().filter {
            it["@type"]?.jsonPrimitive?.contentOrNull=="type.googleapis.com/google.rpc.BadRequest"
        }.flatMap { (it["fieldViolations"] as? JsonArray).orEmpty() }
        val invalidToken=response.status.value==400 && tokenFields.isNotEmpty() && tokenFields.all {
            ((it as? JsonObject)?.get("field") as? JsonPrimitive)?.contentOrNull=="message.token"
        }
        return when {
            invalidToken -> SendOutcome.INVALID_REGISTRATION
            response.status.value==404 && "UNREGISTERED" in codes -> SendOutcome.UNREGISTERED
            response.status.value==429 || response.status.value>=500 -> SendOutcome.RETRYABLE
            response.status.value==400 -> SendOutcome.INVALID_PAYLOAD
            else -> SendOutcome.CONFIGURATION // Generic 404/permission/project mismatch never deletes tokens.
        }
    }
}
/** Optional trusted account service; tokens exist only in transit/memory, never in operations storage. */
class AccountIntrospection(private val client: HttpClient,private val url: String,private val json: Json): AccountAudienceResolver {
    init { require(java.net.URI(url).scheme=="https" && java.net.URI(url).userInfo==null) { "ACCOUNT_INTROSPECTION_HTTPS_REQUIRED" } }
    override suspend fun resolve(authorization: String?): VerifiedAudience = withTimeout(5_000) { resolveBounded(authorization) }
    private suspend fun resolveBounded(authorization: String?): VerifiedAudience {
        if(authorization==null) return VerifiedAudience()
        if(!authorization.startsWith("Bearer ") || authorization.length>8192 || authorization.any { it=='\r'||it=='\n' }) throw OperationException(401,"SESSION_INVALID")
        val response=client.get(url) { header(HttpHeaders.Authorization,authorization) }
        if(response.status.value!=200) {
            response.bodyAsChannel().cancel(null)
            throw OperationException(if(response.status.value in 400..499) 401 else 503,"ACCOUNT_VERIFICATION_UNAVAILABLE")
        }
        val body=response.boundedJson(json)
        if(body["success"]?.jsonPrimitive?.booleanOrNull!=true) throw OperationException(401,"SESSION_INVALID")
        val data=body["data"]?.jsonObject ?: throw OperationException(401,"SESSION_INVALID")
        val subject=data["username"]?.jsonPrimitive?.contentOrNull?.takeIf { it.length in 1..128 } ?: throw OperationException(401,"SESSION_INVALID")
        val active=data["status"]?.jsonPrimitive?.contentOrNull=="ACTIVE"
        val lifetime=data["lifetime"]?.jsonPrimitive?.booleanOrNull==true
        // Short verification lease: account entitlement/revocation must be revalidated regularly.
        val now=System.currentTimeMillis()
        val expiry=if(lifetime) now+900_000 else minOf(data["premiumUntilEpochMillis"]?.jsonPrimitive?.longOrNull ?: 0,now+900_000)
        return VerifiedAudience(if(active && expiry>now) Audience.PREMIUM else Audience.FREE,subject,if(active && expiry>now) expiry else now+900_000)
    }
}
/** Only aggregate, pre-existing event names/tier; no IDs, IPs, endpoints or arbitrary dimensions. */
class Ga4Reporting(
    private val client: HttpClient,private val property: String,private val zone: String="UTC",
    private val access: GoogleAccess=AdcAccess("https://www.googleapis.com/auth/analytics.readonly"),
    private val json: Json=Json { ignoreUnknownKeys=true },
    private val stream: String? = null,
): AnalyticsAdapter, AutoCloseable {
    init { require(property.matches(Regex("[0-9]{1,20}")));require(stream==null || stream.matches(Regex("[0-9]{1,20}")));ZoneId.of(zone) }
    override fun close() { (access as? AutoCloseable)?.close() }
    override val sourceKey: String get() = "ga4:$property:$stream:$zone"
    private suspend fun report(days: Int,metrics: List<String>,dimensions: List<String> = emptyList()): JsonObject {
        val end=LocalDate.now(ZoneId.of(zone)).minusDays(1)
        val response=client.post("https://analyticsdata.googleapis.com/v1beta/properties/$property:runReport") {
            bearerAuth(access.token());contentType(ContentType.Application.Json)
            setBody(buildJsonObject {
                putJsonArray("dateRanges") { add(buildJsonObject { put("startDate",end.minusDays(days.toLong()-1).toString());put("endDate",end.toString()) }) }
                putJsonArray("metrics") { metrics.forEach { add(buildJsonObject { put("name",it) }) } }
                putJsonArray("dimensions") { dimensions.forEach { add(buildJsonObject { put("name",it) }) } }
                stream?.let { streamId -> putJsonObject("dimensionFilter") { putJsonObject("filter") {
                    put("fieldName","streamId");putJsonObject("stringFilter") { put("value",streamId);put("matchType","EXACT") }
                } } }
                put("limit",1000);put("returnPropertyQuota",false)
            }.toString())
        }
        if(response.status.value!=200) { response.bodyAsChannel().cancel(null);throw IllegalArgumentException("GA4_UNAVAILABLE") }
        val body=response.boundedJson(json)
        require(body["metricHeaders"]?.jsonArray?.map { it.jsonObject["name"]?.jsonPrimitive?.content } == metrics) { "GA4_SCHEMA_INVALID" }
        val reportedZone=(body["metadata"] as? JsonObject)?.get("timeZone")?.jsonPrimitive?.contentOrNull
        require(reportedZone==null || reportedZone==zone) { "GA4_TIME_ZONE_MISMATCH" }
        // Do not silently summarize a truncated report.
        val rowCount=body["rowCount"]?.jsonPrimitive?.intOrNull ?: 0
        require(rowCount in 0..1000) { "GA4_REPORT_TRUNCATED" }
        val rows=(body["rows"] as? JsonArray).orEmpty()
        require(rows.size==rowCount) { "GA4_ROWS_INCOMPLETE" }
        rows.forEach { row ->
            val values=(row as? JsonObject)?.get("metricValues") as? JsonArray
            require(values?.size==metrics.size && values.all { value ->
                ((value as? JsonObject)?.get("value") as? JsonPrimitive)?.contentOrNull?.toLongOrNull()?.let { it>=0 }==true
            }) { "GA4_METRICS_INVALID" }
            val dimensionsInRow=(row as? JsonObject)?.get("dimensionValues") as? JsonArray
            require(dimensionsInRow.orEmpty().size==dimensions.size) { "GA4_DIMENSIONS_INVALID" }
        }
        return body
    }
    override suspend fun fetch(days: Int): AnalyticsSnapshot {
        fun JsonObject.rows()=this["rows"]?.jsonArray.orEmpty()
        fun JsonElement.metrics()=jsonObject["metricValues"]!!.jsonArray.map { it.jsonObject["value"]!!.jsonPrimitive.content.toLong() }
        fun JsonElement.dimensions()=jsonObject["dimensionValues"]!!.jsonArray.map { it.jsonObject["value"]!!.jsonPrimitive.content }
        val dau=report(1,listOf("activeUsers")).rows().firstOrNull()?.metrics()?.first() ?: 0
        val wau=report(7,listOf("activeUsers")).rows().firstOrNull()?.metrics()?.first() ?: 0
        val mau=report(30,listOf("activeUsers")).rows().firstOrNull()?.metrics()?.first() ?: 0
        val events=report(days,listOf("eventCount"),listOf("eventName")).rows().associate { it.dimensions().single() to it.metrics().single() }
        val daily=report(days,listOf("activeUsers"),listOf("date")).rows().map { ChartPoint(it.dimensions().single(),it.metrics().single()) }.sortedBy { it.date }
        // tier requires a configured custom dimension. Failure leaves only that breakdown unavailable.
        val tiers=try { report(days,listOf("eventCount"),listOf("customEvent:tier")).rows().associate { it.dimensions().single() to it.metrics().single() } } catch(cancel:CancellationException) { throw cancel } catch(_:Exception) { null }
        return AnalyticsSnapshot("FRESH",timeZone=zone,dailyActiveUsers=dau,weeklyActiveUsers=wau,monthlyActiveUsers=mau,
            connectionSuccesses=events["vpn_connect_success"] ?: 0,connectionFailures=events["vpn_connect_failure"] ?: 0,
            freeEvents=tiers?.let { it["free"] ?: 0 },premiumEvents=tiers?.let { it["premium"] ?: 0 },daily=daily)
    }
}
