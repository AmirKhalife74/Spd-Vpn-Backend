package app.spdvpn.backend.freexray

import kotlinx.serialization.Serializable

@Serializable
data class FreeXraySettings(
    val freeProvider: String = "XRAY",
    val vpnGateCollectionEnabled: Boolean = true,
    val vpnGateProbingEnabled: Boolean = true,
    val xrayCollectionEnabled: Boolean = true,
    val xrayProbingEnabled: Boolean = true,
    val xrayPublicationEnabled: Boolean = true,
    val poolCapacity: Int = 50,
    val poolRefillThreshold: Int = 40,
    val poolRevalidationMinutes: Int = 5,
    val poolVerifiedRevalidationMinutes: Int = 5,
    val poolQuarantineMinutes: Int = 2,
    val maxFeedBytes: Int = 4 * 1024 * 1024,
    val maxFeedRows: Int = 20_000,
    val collectionIntervalMinutes: Int = 15,
    val probeConcurrency: Int = 2,
    val probesPerSweep: Int = 8,
    val newProbesPerSweep: Int = 2,
    val maxLatencyMs: Int = 5_000,
    val minDownloadBytesPerSecond: Int = 32_768,
) {
    fun validate() {
        require(freeProvider in setOf("VPN_GATE", "XRAY"))
        require(poolCapacity in 1..500)
        require(poolRefillThreshold in 1..poolCapacity)
        require(poolRevalidationMinutes in 1..60)
        require(poolVerifiedRevalidationMinutes in 1..poolRevalidationMinutes)
        require(poolQuarantineMinutes in 1..15)
        require(maxFeedBytes in 65_536..8 * 1024 * 1024)
        require(maxFeedRows in 100..30_000)
        require(collectionIntervalMinutes in 10..60)
        require(probeConcurrency in 1..4)
        require(probesPerSweep in maxOf(probeConcurrency, 2)..16)
        require(newProbesPerSweep in 1..minOf(4, probesPerSweep - 1))
        require(maxLatencyMs in 100..5_000)
        require(minDownloadBytesPerSecond in 32_768..10_485_760)
    }
}
