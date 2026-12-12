package app.spdvpn.backend.freexray

import app.spdvpn.prober.time.CoroutineSleeper
import app.spdvpn.prober.time.ProberClock
import app.spdvpn.prober.time.SuspendSleeper
import app.spdvpn.prober.time.SystemProberClock
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.slf4j.LoggerFactory

internal const val HEALTH_TTL_MS = 10 * 60_000L
internal const val RECHECK_MS = 5 * 60_000L

internal data class ProbeMetrics(
    val latencyMs: Long,
    val bytesPerSecond: Long,
    val successfulSamples: Int,
    val countryCode: String? = null,
) {
    fun qualifies(settings: FreeXraySettings) = latencyMs in 1..settings.maxLatencyMs.toLong() &&
        bytesPerSecond >= settings.minDownloadBytesPerSecond && successfulSamples == STABILITY_SAMPLES
    val qualifies get() = qualifies(FreeXraySettings())
    val score get() = if (!qualifies) 0 else
        (40 + (30 - latencyMs / 170).coerceIn(0, 30) + (bytesPerSecond / 35_000).coerceIn(0, 30)).toInt()
}

internal sealed interface ProbeOutcome {
    data class Passed(val metrics: ProbeMetrics, val address: String) : ProbeOutcome
    data class Failed(val reason: String) : ProbeOutcome
    data object InfrastructureFailure : ProbeOutcome
}

internal class FreeXrayProber(
    private val catalog: FreeXrayCatalog,
    private val probe: suspend (RealityProfile) -> ProbeOutcome,
    private val clock: ProberClock = SystemProberClock,
    private val sleeper: SuspendSleeper = CoroutineSleeper,
) {
    private val logger = LoggerFactory.getLogger(FreeXrayProber::class.java)
    private val sweepLock = Mutex()

    fun start(scope: CoroutineScope) = scope.launch {
        while (isActive) {
            try {
                sweep()
            } catch (error: Exception) {
                if (error is CancellationException) throw error
                logger.warn("Free Xray probe sweep failed")
            }
            sleeper.sleep(60_000)
        }
    }

    suspend fun sweep() = sweepLock.withLock {
        val settings = withContext(Dispatchers.IO) { catalog.settings() }
        if (!settings.xrayProbingEnabled) return@withLock
        val discovering = withContext(Dispatchers.IO) { catalog.poolStats(clock.nowEpochMillis()).discovering }
        val knownBudget = if(discovering) settings.probesPerSweep - settings.newProbesPerSweep else settings.probesPerSweep
        var budget = settings.probesPerSweep
        var known = knownBudget
        var newcomers = settings.newProbesPerSweep
        coroutineScope {
            while (budget > 0) {
                val slots = minOf(budget, settings.probeConcurrency)
                val jobs = withContext(Dispatchers.IO) {
                    val now = clock.nowEpochMillis()
                    val repeat = if (known > 0) catalog.claimCandidates(now, minOf(slots, known), false) else emptyList()
                    val discovery = if (newcomers > 0 && repeat.size < slots) {
                        catalog.claimCandidates(now, minOf(slots - repeat.size, newcomers), true)
                    } else emptyList()
                    repeat + discovery
                }
                if (jobs.isEmpty()) break
                known -= jobs.count { !it.newCandidate }
                newcomers -= jobs.count { it.newCandidate }
                budget -= jobs.size
                jobs.map { job -> async { check(job) } }.awaitAll()
            }
        }
    }

    private suspend fun check(candidate: FreeXrayCandidate) {
        val startedAt = clock.nowEpochMillis()
        val first = attemptIfCurrent(candidate) ?: return
        val result = if (first is ProbeOutcome.Failed && first.reason != "ENDPOINT_ADDRESS" &&
            clock.nowEpochMillis() + 1_000 < candidate.expiresAt) {
            sleeper.sleep(1_000)
            attemptIfCurrent(candidate) ?: return
        } else first
        val finishedAt = clock.nowEpochMillis()
        withContext(Dispatchers.IO) {
            catalog.recordProbe(candidate, startedAt, finishedAt, result)
        }
    }

    private suspend fun attemptIfCurrent(candidate: FreeXrayCandidate): ProbeOutcome? {
        val now = clock.nowEpochMillis()
        val remaining = candidate.expiresAt - now
        if (remaining <= 0 || !withContext(Dispatchers.IO) { catalog.isCurrent(candidate, now) }) return null
        return try {
            withTimeoutOrNull(minOf(40_000, remaining)) { probe(candidate.profile) } ?: ProbeOutcome.Failed("PROBE_TIMEOUT")
        } catch (error: Exception) {
            if (error is CancellationException) throw error
            logger.warn("Free Xray probe worker failure")
            ProbeOutcome.InfrastructureFailure
        }
    }
}
