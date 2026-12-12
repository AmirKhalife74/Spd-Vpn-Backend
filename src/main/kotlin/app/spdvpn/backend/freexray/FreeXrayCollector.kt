package app.spdvpn.backend.freexray

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.channels.Channel
import java.util.concurrent.ConcurrentHashMap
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

    private data class Request(val id: String, val actor: String)
    private val requests = Channel<Request>(25)
    private val pending = ConcurrentHashMap.newKeySet<String>()

    fun request(id: String, actor: String): Boolean {
        if (!pending.add(id)) return false
        if (requests.trySend(Request(id, actor)).isSuccess) return true
        pending.remove(id)
        return false
    }

    fun start(scope: CoroutineScope) = scope.launch {
        while (isActive) {
            try {
                collect()
            } catch (error: Exception) {
                if (error is CancellationException) throw error
                logger.warn("Free Xray collection sweep failed")
            }
            // Poll settings and approval changes promptly; persisted due times prevent over-polling feeds.
            val request = withTimeoutOrNull(30_000L) { requests.receive() }
            if (request != null) try { collect(request.id, request.actor) }
            catch (error: Exception) {
                if (error is CancellationException) throw error
                logger.warn("Free Xray manual collection failed")
            } finally { pending.remove(request.id) }
        }
    }

    suspend fun collect(sourceId: String? = null, actor: String = "collector") = sweepLock.withLock {
        withContext(Dispatchers.IO) {
            val settings = catalog.settings()
            if (!settings.xrayCollectionEnabled) return@withContext
            val coroutine = currentCoroutineContext()
            for (source in catalog.approved().filter { sourceId == null || it.id == sourceId }) {
                if (!catalog.beginFetch(source, now(), actor)) continue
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
                    val updated = catalog.finish(source, runId, rejected, now())
                    logger.info("Free Xray fetch source={} result={}", source.id, if (updated) "SUCCESS" else "EMPTY_OR_SUPERSEDED")
                } catch (error: Exception) {
                    if (error is CancellationException) throw error
                    val code = when (error) {
                        is SubscriptionHttpFailure -> "FETCH_HTTP_${error.status}"
                        is java.net.UnknownHostException -> "FETCH_DNS_FAILED"
                        is javax.net.ssl.SSLException -> "FETCH_TLS_FAILED"
                        is java.io.InterruptedIOException -> "FETCH_TIMEOUT"
                        is IllegalArgumentException -> "FETCH_REJECTED"
                        else -> "FETCH_FAILED"
                    }
                    catalog.failure(source, now(), errorCode = code)
                    logger.warn("Free Xray fetch source={} result={}", source.id, code)
                } finally {
                    catalog.discardStage(runId)
                }
            }
            catalog.prune(now())
        }
    }
}

internal class SubscriptionHttpFailure(val status: Int) : java.io.IOException("Subscription HTTP response rejected")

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
            if (response.code != 200) throw SubscriptionHttpFailure(response.code)
            requireNotNull(response.body).byteStream().use(consume)
        }
    }
}
