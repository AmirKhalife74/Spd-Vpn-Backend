package app.spdvpn.backend.freexray

import kotlinx.serialization.Serializable

@Serializable
data class FreeXraySettings(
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
