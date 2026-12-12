package app.spdvpn.backend.freemium

import kotlinx.serialization.Serializable

@Serializable data class FreemiumSettings(
    val enabled: Boolean = false,
    val temporarySeconds: Int = 120, val temporaryBytes: Long = 20_000_000,
    val rewardedSeconds: Int = 1800, val rewardedBytes: Long = 250_000_000,
    val dailySessions: Int = 3, val dailyRewards: Int = 6, val dailyGrantedBytes: Long = 1_560_000_000,
    val dailyGlobalSessions: Int = 500, val maxActiveSessions: Int = 50,
    val cleanupAfterMinutes: Int = 60,
    val eligibleServers: List<String> = emptyList(),
) {
    fun validate() {
        require(temporarySeconds in 30..120 && temporaryBytes in 1_000_000..20_000_000)
        require(rewardedSeconds in 60..7200 && rewardedBytes in 1_000_000..1_000_000_000)
        require(dailySessions in 1..20 && dailyRewards in 1..48 && dailyGrantedBytes in 1_000_000..50_000_000_000)
        require(cleanupAfterMinutes in 5..10_080)
        require(dailyGlobalSessions in 1..10_000 && maxActiveSessions in 1..200)
        require(eligibleServers.size<=50 && eligibleServers.distinct().size==eligibleServers.size && eligibleServers.all { it.matches(Regex("[A-Za-z0-9_-]{1,128}")) })
        require(!enabled || eligibleServers.isNotEmpty())
    }
}
@Serializable data class FreemiumView(val id: String, val state: String, val serverTime: Long,
    val expiresAt: Long, val remainingSeconds: Long, val remainingBytes: Long, val usedBytes: Long,
    val rewardCount: Int, val quotaApplied: Boolean, val grantedBytes: Long = 0)
@Serializable data class FreemiumOffer(val customData: String, val expiresAt: Long)
@Serializable data class FreemiumStart(val operation: String, val accepted: Boolean)
@Serializable data class FreemiumProfile(val session: FreemiumView, val serverId: String, val xrayJson: String)
@Serializable data class FreemiumAdmin(val sessions: List<FreemiumView>, val totalUsedBytes: Long, val activeSessions: Int = 0, val cleanedSessions: Int = 0)
internal data class Session(val id: String, val owner: String, val username: String, val created: Long,
    val expires: Long, val quota: Long, val used: Long, val pgId: Long?, val state: String,
    val applied: Boolean, val rewardCount: Int, val cleanedAt: Long? = null)
class FreemiumProblem(val status: Int, val code: String): RuntimeException(code)
internal fun fmFail(status: Int, code: String): Nothing = throw FreemiumProblem(status, code)
