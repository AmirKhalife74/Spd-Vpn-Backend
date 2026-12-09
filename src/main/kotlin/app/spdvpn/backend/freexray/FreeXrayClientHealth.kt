package app.spdvpn.backend.freexray

import kotlinx.serialization.Serializable
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import java.sql.Connection
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import kotlin.math.exp
import kotlin.math.roundToInt

@Serializable data class FreeClientReport(
    val receipt: String, val endpointId: String, val revision: Long, val outcome: String,
    val latencyMs: Long? = null, val durationSeconds: Long, val uploadBytes: Long,
    val downloadBytes: Long, val networkType: String, val failureCode: String? = null,
)
@Serializable data class FreeClientHealth(
    val endpointId: String, val revision: Long, val clientVerified: Boolean,
    val successRate: Double?, val successfulSessions: Int, val failedSessions: Int,
    val lastSuccessfulAt: Long?, val confidence: Double, val rankingAdjustment: Int,
    val latencyMs: Long?, val serverQualified: Boolean = false, val localFailures: Int = 0,
)
internal class ClientReportRejected(val status: Int, val code: String) : RuntimeException(code)

/** Anonymous, bounded evidence. No IP, device/account ID, user agent, URLs or credentials are stored. */
class FreeXrayClientHealth internal constructor(private val catalog: FreeXrayCatalog, secret: ByteArray) {
    private val key = MessageDigest.getInstance("SHA-256").digest(secret + "spd-free-client-health-v1".toByteArray())
    private val rng = SecureRandom()
    private val enc = Base64.getUrlEncoder().withoutPadding()
    private var requestWindow=-1L
    private var requestCount=0
    @Synchronized internal fun allowRequest(now:Long):Boolean {
        val window=now/60000
        if(window!=requestWindow){requestWindow=window;requestCount=0}
        if(requestCount>=240)return false
        requestCount++;return true
    }
    private fun sign(bytes: ByteArray) = Mac.getInstance("HmacSHA256").run { init(SecretKeySpec(key, "HmacSHA256")); doFinal(bytes) }
    internal fun issue(endpoint: String, revision: Long, now: Long): String {
        val payload = "1|$endpoint|$revision|$now|${enc.encodeToString(ByteArray(16).also(rng::nextBytes))}".toByteArray()
        return enc.encodeToString(payload) + "." + enc.encodeToString(sign(payload))
    }
    private fun verify(r: FreeClientReport, now: Long): String {
        try {
            require(r.receipt.length in 100..512)
            val parts = r.receipt.split('.'); require(parts.size == 2)
            val payload = Base64.getUrlDecoder().decode(parts[0]); val signature = Base64.getUrlDecoder().decode(parts[1])
            require(MessageDigest.isEqual(signature, sign(payload)))
            val fields = payload.decodeToString().split('|'); require(fields.size == 5 && fields[0] == "1")
            require(fields[1] == r.endpointId && fields[2].toLong() == r.revision)
            val issued = fields[3].toLong(); require(issued >= 0 && issued <= now && now-issued <= 86_400_000)
            require(r.durationSeconds <= (now-issued)/1000 + 30)
            if (r.outcome == "SUCCESS") require(now-issued >= 60_000)
            return enc.encodeToString(MessageDigest.getInstance("SHA-256").digest(payload))
        } catch (_: Exception) { throw ClientReportRejected(400, "CLIENT_RECEIPT_INVALID") }
    }
    fun accept(r: FreeClientReport, now: Long): Boolean {
        if (!r.endpointId.matches(Regex("[0-9a-f-]{36}")) || r.revision <= 0 ||
            r.outcome !in setOf("SUCCESS", "FAILURE") || r.networkType !in setOf("WIFI", "CELLULAR", "ETHERNET", "UNKNOWN") ||
            r.durationSeconds !in 0..86400 || r.uploadBytes !in 0..4_294_967_296L || r.downloadBytes !in 0..4_294_967_296L ||
            r.latencyMs?.let { it !in 0..15000 } == true ||
            (r.outcome == "SUCCESS" && (r.durationSeconds < 60 || r.uploadBytes < 16384 || r.downloadBytes < 16384 ||
                r.uploadBytes+r.downloadBytes < 262144 || r.latencyMs == null || r.failureCode != null)) ||
            (r.outcome == "FAILURE" && r.failureCode !in FAILURE_CODES))
            throw ClientReportRejected(400, "CLIENT_REPORT_INVALID")
        val hash = verify(r, now)
        return catalog.tx { db ->
            db.update("DELETE FROM client_health_reports WHERE received_at<?", now-RETENTION)
            if (db.rows("SELECT count(*) FROM client_health_reports WHERE receipt_hash=? AND outcome=?",hash,r.outcome){it.getInt(1)}.single()>0) return@tx false
            val known = db.rows("""SELECT count(*) FROM source_profiles p JOIN sources s ON s.id=p.source_id
                WHERE p.endpoint_id=? AND p.revision=? AND s.state='APPROVED' AND s.publication_enabled=1
                AND p.present=1 AND p.expires_at>?""", r.endpointId,r.revision,now){it.getInt(1)}.single()
            if (known == 0) throw ClientReportRejected(409,"CLIENT_REVISION_STALE")
            // Anonymous clients are not Sybil-resistant. Strict endpoint/global budgets and a tiny ranking cap
            // limit harm even when a caller legitimately obtains many receipts and fabricates reports.
            val endpointBudget = db.rows("SELECT count(*) FROM client_health_reports WHERE endpoint_id=? AND received_at>?",r.endpointId,now-600000){it.getInt(1)}.single()
            val globalBudget = db.rows("SELECT count(*) FROM client_health_reports WHERE received_at>?",now-60000){it.getInt(1)}.single()
            val retained = db.rows("SELECT count(*) FROM client_health_reports"){it.getInt(1)}.single()
            if (endpointBudget>=20 || globalBudget>=120 || retained>=50000) throw ClientReportRejected(429,"CLIENT_REPORT_LIMIT")
            db.update("""INSERT INTO client_health_reports VALUES(?,?,?,?,?,?,?,?,?,?,?)""",
                hash,r.endpointId,r.revision,r.outcome,now,r.latencyMs ?: -1,r.durationSeconds,
                r.uploadBytes,r.downloadBytes,r.networkType,r.failureCode.orEmpty())
            true
        }
    }
    internal fun prune(now: Long) = catalog.tx { db ->
        db.update("DELETE FROM client_health_reports WHERE received_at<?", now-RETENTION)
    }
    internal fun signals(now: Long): List<FreeClientHealth> = catalog.tx { signals(it,now) }
    internal fun signals(db: Connection, now: Long): List<FreeClientHealth> {
        val attempts = db.rows("""SELECT endpoint_id,revision,receipt_hash,
            max(CASE WHEN outcome='SUCCESS' THEN 1 ELSE 0 END) success,
            max(CASE WHEN outcome='FAILURE' AND failure_code IN ('HTTPS_FAILED','DNS_FAILED','TLS_FAILED') THEN 1 ELSE 0 END) failed,
            max(CASE WHEN outcome='SUCCESS' OR failure_code IN ('HTTPS_FAILED','DNS_FAILED','TLS_FAILED') THEN received_at ELSE 0 END) last_at,
            max(CASE WHEN outcome='SUCCESS' THEN received_at ELSE 0 END) success_at,
            max(CASE WHEN outcome='SUCCESS' THEN latency_ms ELSE -1 END) latency,
            max(CASE WHEN outcome='FAILURE' AND failure_code='VPN_NETWORK_UNAVAILABLE' THEN 1 ELSE 0 END) local_failure
            FROM client_health_reports WHERE received_at>? GROUP BY endpoint_id,revision,receipt_hash""",now-RETENTION) {
            Attempt(it.getString(1),it.getLong(2),it.getInt(4)==1,it.getInt(5)==1,it.getLong(6),it.getLong(7),it.getLong(8),it.getInt(9)==1)
        }
        return attempts.groupBy { it.endpoint to it.revision }.map { (key, rows) ->
            val relevant = rows.filter { it.success || it.failed }
            val successes=rows.count { it.success };val failures=rows.count { it.failed || it.localFailure }
            val last=rows.maxOf { it.successAt }.takeIf { it>0 }
            val weight=relevant.sumOf { exp(-(now-it.at).coerceAtLeast(0).toDouble()/86_400_000) }
            val rate=if (weight>0) relevant.sumOf { if(it.success && !it.failed) exp(-(now-it.at).coerceAtLeast(0).toDouble()/86_400_000) else 0.0 }/weight else null
            val buckets=rows.filter { it.success && !it.failed }.map { it.at/300000 }.distinct().size
            val evidenceBuckets=relevant.map { it.at/300000 }.distinct().size
            val confidence=(weight/20).coerceAtMost(0.5)
            val verified=successes>=3 && buckets>=3 && rate!=null && rate>=0.8 && confidence>=0.15 && last!=null && now-last<86_400_000
            val boost=if (evidenceBuckets<3 || rate==null) 0 else ((rate-0.5)*12*confidence).roundToInt().coerceIn(-3,3)
            FreeClientHealth(key.first,key.second,verified,rate,successes,failures,last,confidence,boost,
                rows.filter { it.success && it.latency>=0 }.maxByOrNull { it.at }?.latency,
                localFailures=rows.count { it.localFailure })
        }.sortedByDescending { it.lastSuccessfulAt ?: 0 }
    }
    private data class Attempt(val endpoint:String,val revision:Long,val success:Boolean,val failed:Boolean,val at:Long,val successAt:Long,val latency:Long,val localFailure:Boolean)
    companion object {
        private const val RETENTION=7*86_400_000L
        val FAILURE_CODES=setOf("HTTPS_FAILED","DNS_FAILED","TLS_FAILED","VPN_NETWORK_UNAVAILABLE")
    }
}
