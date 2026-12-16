package app.spdvpn.backend.analytics

import app.spdvpn.backend.premium.*
import app.spdvpn.backend.model.ApiResponse
import io.ktor.server.application.*
import io.ktor.server.request.*
import io.ktor.server.response.*
import io.ktor.http.*
import kotlinx.coroutines.*
import kotlinx.serialization.json.Json
import io.ktor.utils.io.readAvailable

internal suspend inline fun <reified T> ApplicationCall.analyticsBody():T=withTimeout(3000) {
    if(request.contentType().withoutParameters()!=ContentType.Application.Json)throw PremiumProblem(400,"ANALYTICS_INVALID","Invalid analytics content type")
    val input=receiveChannel();val bytes=ByteArray(32769);var used=0
    while(used<bytes.size){val n=input.readAvailable(bytes,used,bytes.size-used);if(n<0)break;used+=n}
    if(used>32768)throw PremiumProblem(413,"ANALYTICS_TOO_LARGE","Analytics batch too large")
    try {Json {ignoreUnknownKeys=false}.decodeFromString<T>(bytes.decodeToString(0,used))}
    catch(cancel:CancellationException){throw cancel}catch(_:Exception){throw PremiumProblem(400,"ANALYTICS_INVALID","Invalid analytics batch")}
}
internal suspend fun <T> analyticsIO(block:()->T):T=withContext(Dispatchers.IO) {
    try{block()}catch(cancel:CancellationException){throw cancel}
    catch(_:AnalyticsLimitException){throw PremiumProblem(429,"ANALYTICS_RATE_OR_CAPACITY","Analytics rate or capacity limit reached")}
    catch(e:app.spdvpn.backend.operations.OperationException){throw e}
    catch(e:PremiumProblem){throw e}
    catch(_:java.time.DateTimeException){throw PremiumProblem(400,"ANALYTICS_INVALID","Invalid UTC date range")}
    catch(_:IllegalArgumentException){throw PremiumProblem(400,"ANALYTICS_INVALID","Invalid analytics parameters")}
    catch(_:Exception){throw PremiumProblem(503,"ANALYTICS_UNAVAILABLE","Analytics temporarily unavailable")}
}
internal fun AnalyticsReport.csv():String = "\uFEFFdate,events,connection_successes,connection_failures,client_observed_bytes,provider_observed_bytes,verified_rewards,manual_revenue_micros,estimated_cost_micros,traffic_scope,coverage_start_epoch_ms\r\n"+
    series.joinToString("\r\n") {listOf(it.date,it.events,it.successes,it.failures,
        it.observedBytes.takeIf {metrics["observed_client_bytes"]?.value!=null},
        it.providerBytes.takeIf {metrics["observed_provider_bytes"]?.value!=null},it.rewards,
        it.manualRevenueMicros.takeIf {metrics["manual_revenue_micros"]?.value!=null},
        it.estimatedCostMicros.takeIf {metrics["estimated_cost_micros"]?.value!=null},"OBSERVED_ONLY_NOT_PROVIDER_TOTAL",coverageStart)
        .joinToString(",") {v->"\""+(v?.toString() ?: "").replace("\"","\"\"")+"\""} }
