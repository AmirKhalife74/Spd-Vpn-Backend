package app.spdvpn.backend.analytics

import kotlinx.serialization.Serializable

@Serializable data class AnalyticsSettings(val enabled:Boolean=true,val rawRetentionDays:Int=30,val aggregateRetentionDays:Int=730,
    val bandwidthCostMicrosPerGb:Long=0,val monthlyFixedCostMicros:Long=0,val currency:String="USD",val costsConfigured:Boolean=false,val maxRawEvents:Long=1_000_000) {
    fun validate(){require(maxRawEvents in 1000..5_000_000);require(rawRetentionDays in 7..90 && aggregateRetentionDays in 90..1825 && bandwidthCostMicrosPerGb in 0..1_000_000_000_000 && monthlyFixedCostMicros in 0..1_000_000_000_000 && currency.matches(Regex("[A-Z]{3}")))}
}
@Serializable data class AnalyticsEvent(val id:String,val at:Long,val kind:String,val tier:String="FREE",val sessionId:String?=null,
    val durationSeconds:Long=0,val uploadBytes:Long?=null,val downloadBytes:Long?=null,val serverId:String?=null)
@Serializable data class EventBatch(val events:List<AnalyticsEvent>,val channel:String,val versionCode:Int,val androidSdk:Int,val consent:Boolean)
@Serializable data class Ingested(val accepted:Int,val duplicates:Int)
@Serializable data class Metric(val value:Double?=null,val source:String,val status:String="OBSERVED",val definition:String)
@Serializable data class SeriesPoint(val date:String,val events:Long,val successes:Long,val failures:Long,val observedBytes:Long,val providerBytes:Long,val rewards:Long,val manualRevenueMicros:Long,val estimatedCostMicros:Long,val newUsers:Long=0,val activeInstallations:Long=0)
@Serializable data class Breakdown(val label:String,val sessions:Long,val bytes:Long,val active:Long=0)
@Serializable data class SourceSnapshot(val registered:Long,val newByDay:Map<String,Long>,val activePremium:Long,val expiredPremium:Long,val expiringPremium:Long,val providerObservedAccounts:Long,val providerObservedBytes:Long,val at:Long,val freemiumUsed:Long?=null,val freemiumRewardedUsed:Long?=null,val freemiumRewardedCount:Long?=null)
@Serializable data class LedgerEntry(val id:String,val day:String,val amountMicros:Long,val kind:String="MANUAL_REVENUE",val currency:String="USD",val costsConfigured:Boolean=false,val maxRawEvents:Long=1_000_000)
@Serializable data class AnalyticsReport(val from:String,val to:String,val timeZone:String="UTC",val coverageStart:Long,val generatedAt:Long,
    val metrics:Map<String,Metric>,val previous:Map<String,Metric>,val series:List<SeriesPoint>,val breakdown:Map<String,List<Breakdown>>,
    val settings:AnalyticsSettings,val integrations:Map<String,String>,val queryMillis:Double,val sourceSnapshotAt:Long?=null)
@Serializable data class AnalyticsPage(val items:List<Breakdown>,val total:Int,val offset:Int,val limit:Int)

internal class AnalyticsLimitException:RuntimeException("ANALYTICS_RATE_OR_CAPACITY")
