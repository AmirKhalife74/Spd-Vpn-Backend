package app.spdvpn.backend.freexray

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.Dns
import org.slf4j.LoggerFactory
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.InputStream
import java.net.InetAddress
import java.net.Proxy
import java.net.URI
import java.net.UnknownHostException
import java.util.UUID
import java.util.concurrent.TimeUnit

internal fun isPublicAddress(address: InetAddress): Boolean {
    if (address.isAnyLocalAddress || address.isLoopbackAddress || address.isLinkLocalAddress ||
        address.isSiteLocalAddress || address.isMulticastAddress) return false
    val bytes = address.address.map { it.toInt() and 255 }
    val (a, b, c) = bytes
    if (bytes.size == 16) {
        // Require global unicast and exclude transition, documentation and special-use space.
        return a in 0x20..0x3f &&
            !(a == 0x20 && b == 0x02) &&
            !(a == 0x20 && b == 0x01 && (c < 2 || c == 0x0d && bytes[3] == 0xb8)) &&
            !(a == 0x3f && b == 0xff)
    }
    return !(a == 0 || a == 10 || a == 127 || a >= 224 || a == 169 && b == 254 ||
        a == 172 && b in 16..31 || a == 192 && (b == 168 || b == 0 && c in 0..2 || b == 88 && c == 99) ||
        a == 100 && b in 64..127 || a == 198 && (b in 18..19 || b == 51 && c == 100) ||
        a == 203 && b == 0 && c == 113)
}

class FreeXrayCollector(
    private val catalog: FreeXrayCatalog,
    private val fetch: (String, (InputStream) -> Unit) -> Unit,
    private val now: () -> Long = System::currentTimeMillis,
) {
    internal constructor(catalog: FreeXrayCatalog, fetch: (String) -> ByteArray, now: () -> Long) :
        this(catalog, { url, consume -> fetch(url).inputStream().use(consume) }, now)

    private val sweepLock = Mutex()
    private val logger = LoggerFactory.getLogger(FreeXrayCollector::class.java)

    fun start(scope: CoroutineScope) = scope.launch {
        while (isActive) {
            val minutes = try {
                collect()
                withContext(Dispatchers.IO) { catalog.settings().collectionIntervalMinutes }
            } catch (error: Exception) {
                if (error is CancellationException) throw error
                logger.warn("Free Xray collection sweep failed")
                15
            }
            delay(minutes * 60_000L)
        }
    }

    suspend fun collect() = sweepLock.withLock {
        withContext(Dispatchers.IO) {
            val settings = catalog.settings()
            val coroutine = currentCoroutineContext()
            for (source in catalog.approved()) {
                coroutine.ensureActive()
                val runId = UUID.randomUUID().toString()
                val batch = ArrayList<RealityProfile>(128)
                var rejected = 0
                try {
                    fetch(source.url) { input ->
                        rejected = StreamingVlessFeed.read(input, settings, coroutine::ensureActive) { profile ->
                            batch.add(profile)
                            if (batch.size == 128) {
                                catalog.stage(source, runId, batch, now())
                                batch.clear()
                            }
                        }
                    }
                    coroutine.ensureActive()
                    if (batch.isNotEmpty()) catalog.stage(source, runId, batch, now())
                    catalog.finish(source, runId, rejected, now())
                } catch (error: Exception) {
                    if (error is CancellationException) throw error
                    catalog.failure(source, now())
                } finally {
                    catalog.discardStage(runId)
                }
            }
            catalog.prune(now())
        }
    }
}

internal class ApprovedSubscriptionFetcher(private val hosts: Set<String>) {
    private val http = OkHttpClient.Builder()
        .proxy(Proxy.NO_PROXY)
        .dns(object : Dns {
            override fun lookup(hostname: String): List<InetAddress> {
                if (hostname !in hosts) throw UnknownHostException("Source origin unavailable")
                return Dns.SYSTEM.lookup(hostname).also { addresses ->
                    if (addresses.isEmpty() || addresses.any { !isPublicAddress(it) }) {
                        throw UnknownHostException("Source address unavailable")
                    }
                }
            }
        })
        .followRedirects(false).followSslRedirects(false)
        .callTimeout(30, TimeUnit.SECONDS)
        .build()

    fun validate(url: String) {
        require(url.length <= 2048)
        val uri = URI(url)
        require(uri.scheme == "https" && uri.host in hosts && uri.rawUserInfo == null &&
            uri.rawFragment == null && uri.port in setOf(-1, 443))
    }

    fun fetch(url: String, consume: (InputStream) -> Unit) {
        validate(url)
        http.newCall(Request.Builder().url(url).build()).execute().use { response ->
            require(response.code == 200)
            requireNotNull(response.body).byteStream().use(consume)
        }
    }
}
