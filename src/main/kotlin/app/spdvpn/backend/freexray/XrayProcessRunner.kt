package app.spdvpn.backend.freexray

import app.spdvpn.prober.process.JvmProcessStarter
import app.spdvpn.prober.process.ManagedProcess
import app.spdvpn.prober.process.ProcessStarter
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.*
import okhttp3.Credentials
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.ServerSocket
import java.net.Socket
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import java.security.MessageDigest
import java.util.concurrent.ExecutionException
import java.util.concurrent.RejectedExecutionException
import java.util.concurrent.SynchronousQueue
import java.util.concurrent.ThreadPoolExecutor
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.UUID

internal const val DOWNLOAD_BYTES = 262_144L
internal const val STABILITY_SAMPLES = 3

internal data class XrayProbeConfig(
    val executable: Path,
    val healthUrl: HttpUrl,
    val downloadUrl: HttpUrl,
    val dnsUrl: HttpUrl,
    val expectedDnsAddress: String,
    val concurrency: Int,
) {
    companion object {
        fun open(env: Map<String, String>): XrayProbeConfig? {
            val path = env["FREE_XRAY_PROBE_EXECUTABLE"]?.let(Path::of) ?: return null
            require(path.isAbsolute && Files.isRegularFile(path) && Files.isExecutable(path))
            val expected = requireNotNull(env["FREE_XRAY_PROBE_CORE_SHA256"])
            require(expected.matches(Regex("[0-9a-f]{64}")) && sha256(path) == expected)
            val health = approvedBenchmarkUrl(requireNotNull(env["FREE_XRAY_PROBE_HTTPS_URL"]))
            val download = approvedBenchmarkUrl(requireNotNull(env["FREE_XRAY_PROBE_DOWNLOAD_URL"]))
            val dns = approvedBenchmarkUrl(requireNotNull(env["FREE_XRAY_PROBE_DNS_URL"]))
            val dnsName = dns.queryParameterValues("name").singleOrNull()
            require(dnsName != null && isDnsName(dnsName) && dns.queryParameterValues("type") == listOf("A"))
            val expectedAddress = requireNotNull(env["FREE_XRAY_PROBE_DNS_EXPECTED_A"])
            val octets = expectedAddress.split('.')
            require(octets.size == 4 && octets.all { it.toIntOrNull()?.let { n -> n in 0..255 && n.toString() == it } == true })
            require(isPublicAddress(InetAddress.getByName(expectedAddress)))
            val concurrency = env["FREE_XRAY_PROBE_CONCURRENCY"]?.toInt() ?: 2
            require(concurrency in 1..4)
            return XrayProbeConfig(path.toRealPath(), health, download, dns, expectedAddress, concurrency)
        }

        private fun sha256(path: Path): String {
            val digest = MessageDigest.getInstance("SHA-256")
            Files.newInputStream(path).use { input ->
                val buffer = ByteArray(8192)
                while (true) {
                    val count = input.read(buffer)
                    if (count < 0) break
                    digest.update(buffer, 0, count)
                }
            }
            return digest.digest().joinToString("") { "%02x".format(it) }
        }
    }
}

internal fun approvedBenchmarkUrl(value: String): HttpUrl = value.toHttpUrl().also {
    require(it.isHttps && it.port == 443 && isDnsName(it.host) && it.host.any(Char::isLetter) &&
        it.username.isEmpty() && it.password.isEmpty() && it.fragment == null)
}

internal class XrayProcessRunner(
    private val config: XrayProbeConfig,
    private val starter: ProcessStarter = JvmProcessStarter(),
    private val temporaryRoot: Path = Path.of(System.getProperty("java.io.tmpdir")),
    private val resolve: (String) -> Array<InetAddress> = InetAddress::getAllByName,
) : AutoCloseable {
    private val resolver = ThreadPoolExecutor(0, config.concurrency, 30, TimeUnit.SECONDS, SynchronousQueue()) { task ->
        Thread(task, "free-xray-resolver").apply { isDaemon = true }
    }

    override fun close() {
        resolver.shutdownNow()
    }

    suspend fun run(profile: RealityProfile): ProbeOutcome {
        val addresses = try {
            val resolution = resolver.submit<Array<InetAddress>> { resolve(profile.host) }
            try {
                runInterruptible(Dispatchers.IO) { resolution.get(4, TimeUnit.SECONDS) }
            } finally {
                resolution.cancel(true)
            }
        } catch (_: TimeoutException) {
            return ProbeOutcome.Failed("ENDPOINT_DNS_TIMEOUT")
        } catch (_: ExecutionException) {
            return ProbeOutcome.Failed("ENDPOINT_DNS")
        } catch (_: RejectedExecutionException) {
            return ProbeOutcome.InfrastructureFailure
        }
        if (addresses.isEmpty() || addresses.any { !isPublicAddress(it) }) return ProbeOutcome.Failed("ENDPOINT_ADDRESS")
        val target = addresses.first()

        val directory = try {
            Files.createTempDirectory(temporaryRoot, "spd-xray-",
                PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")))
        } catch (_: IOException) {
            return ProbeOutcome.InfrastructureFailure
        }
        val profilePath = directory.resolve("client.json")
        var process: ManagedProcess? = null
        var client: OkHttpClient? = null
        var stage = "PROXIED_DNS"
        try {
            val port = ServerSocket(0, 1, LOOPBACK).use { it.localPort }
            val password = UUID.randomUUID().toString()
            Files.writeString(profilePath, xrayProbeJson(profile, target.hostAddress, port, password, setOf(config.healthUrl.host, config.downloadUrl.host, config.dnsUrl.host)))
            val started = starter.start(listOf(config.executable.toString(), "run", "-c", profilePath.toString()), directory)
            process = started
            val startedAt = System.nanoTime()
            while (started.isAlive && !isListening(port)) {
                if (elapsedMs(startedAt) >= 3000) return ProbeOutcome.InfrastructureFailure
                delay(50)
            }
            if (!started.isAlive) return ProbeOutcome.InfrastructureFailure
            val proxy = Proxy(Proxy.Type.HTTP, InetSocketAddress(LOOPBACK, port))
            val http = OkHttpClient.Builder().proxy(proxy).followRedirects(false).followSslRedirects(false)
                .proxyAuthenticator { _, response ->
                    if (response.request.header("Proxy-Authorization") != null) null
                    else response.request.newBuilder().header("Proxy-Authorization", Credentials.basic("spd", password)).build()
                }
                .retryOnConnectionFailure(false).callTimeout(6, TimeUnit.SECONDS).build()
            client = http
            val dnsOk = runInterruptible(Dispatchers.IO) {
                val dnsRequest = request(config.dnsUrl).newBuilder().header("Accept", "application/dns-json").build()
                http.newCall(dnsRequest).execute().use { response ->
                    val body = response.body?.source()
                    response.code == 200 && body != null && !body.request(8193) &&
                        validDnsAnswer(body.readUtf8(), config.dnsUrl.queryParameter("name").orEmpty(), config.expectedDnsAddress)
                }
            }
            if (!dnsOk) return ProbeOutcome.Failed(stage)
            stage = "PROXIED_HTTPS"
            val latencies = mutableListOf<Long>()
            val countries = mutableSetOf<String?>()
            repeat(STABILITY_SAMPLES) {
                if (it > 0) delay(1500)
                val start = System.nanoTime()
                val country = runInterruptible(Dispatchers.IO) {
                    http.newCall(request(config.healthUrl)).execute().use { response ->
                        if (response.code != 204) throw IOException("HTTPS validation failed")
                        response.header("X-SPD-Exit-Country")
                    }
                }
                countries += country
                latencies += elapsedMs(start).coerceAtLeast(1)
                // Require independent CONNECT/HTTPS connections across the samples.
                http.connectionPool.evictAll()
            }
            stage = "PROXIED_DOWNLOAD"
            val speed = runInterruptible(Dispatchers.IO) {
                val start = System.nanoTime()
                http.newCall(request(config.downloadUrl)).execute().use { response ->
                    if (response.code != 200) throw IOException("Download failed")
                    val body = response.body?.source() ?: throw IOException("Missing download body")
                    body.skip(DOWNLOAD_BYTES)
                    DOWNLOAD_BYTES * 1000 / elapsedMs(start).coerceAtLeast(1)
                }
            }
            return ProbeOutcome.Passed(ProbeMetrics(latencies.sorted()[1], speed, STABILITY_SAMPLES, countries.singleOrNull()), target.hostAddress)
        } catch (_: IOException) {
            return if (client == null) ProbeOutcome.InfrastructureFailure else ProbeOutcome.Failed(stage)
        } finally {
            withContext(NonCancellable + Dispatchers.IO) {
                client?.dispatcher?.cancelAll()
                client?.connectionPool?.evictAll()
                try {
                    process?.let { started ->
                        try {
                            if (started.isAlive) {
                                started.destroy()
                                if (!started.waitFor(500)) {
                                    started.destroyForcibly()
                                    check(started.waitFor(1500)) { "Xray process did not exit" }
                                }
                            }
                        } finally {
                            started.closeStreams()
                        }
                    }
                } finally {
                    Files.deleteIfExists(profilePath)
                    Files.deleteIfExists(directory)
                }
            }
        }
    }

    private fun request(url: HttpUrl) = Request.Builder().url(url)
        .header("Accept-Encoding", "identity").header("Connection", "close")
        .header("Cache-Control", "no-cache").build()

    private fun isListening(port: Int): Boolean = runCatching {
        Socket().use { it.connect(InetSocketAddress(LOOPBACK, port), 100) }
    }.isSuccess

    private fun elapsedMs(start: Long) = (System.nanoTime() - start) / 1_000_000

    private companion object {
        val LOOPBACK: InetAddress = InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1))
    }
}

internal fun validDnsAnswer(body: String, expectedName: String, expectedAddress: String): Boolean = runCatching {
    val response = Json.parseToJsonElement(body).jsonObject
    response["Status"]?.jsonPrimitive?.intOrNull == 0 && response["Answer"]?.jsonArray?.any {
        val answer = it.jsonObject
        answer["type"]?.jsonPrimitive?.intOrNull == 1 &&
            answer["name"]?.jsonPrimitive?.content?.removeSuffix(".")?.equals(expectedName, ignoreCase = true) == true &&
            answer["data"]?.jsonPrimitive?.content == expectedAddress
    } == true
}.getOrDefault(false)

internal fun xrayProbeJson(
    profile: RealityProfile, address: String, port: Int, password: String, benchmarkHosts: Set<String>,
): String {
    require(address.contains(':') || address.all { it.isDigit() || it == '.' })
    require(isPublicAddress(InetAddress.getByName(address)))
    return buildJsonObject {
        putJsonObject("log") { put("loglevel", "none") }
        putJsonArray("inbounds") {
            addJsonObject {
                put("listen", "127.0.0.1")
                put("port", port)
                put("protocol", "http")
                putJsonObject("settings") {
                    putJsonArray("users") {
                        addJsonObject {
                            put("user", "spd")
                            put("pass", password)
                        }
                    }
                }
            }
        }
        putJsonObject("routing") {
            putJsonArray("rules") {
                addJsonObject {
                    put("type", "field")
                    put("outboundTag", "benchmark")
                    put("port", "443")
                    putJsonArray("domain") { benchmarkHosts.sorted().forEach { add("full:$it") } }
                }
            }
        }
        putJsonArray("outbounds") {
            addJsonObject {
                put("protocol", "blackhole")
                put("tag", "default-deny")
            }
            addJsonObject {
                put("protocol", "vless")
                put("tag", "benchmark")
                putJsonObject("settings") {
                    putJsonArray("vnext") {
                        addJsonObject {
                            put("address", address)
                            put("port", profile.port)
                            putJsonArray("users") {
                                addJsonObject {
                                    put("id", profile.userId)
                                    put("encryption", "none")
                                    if (profile.flow.isNotEmpty()) put("flow", profile.flow)
                                }
                            }
                        }
                    }
                }
                put("streamSettings", vlessStreamSettings(profile))
            }
        }
    }.toString()
}


internal fun vlessStreamSettings(profile: RealityProfile): JsonObject = buildJsonObject {
    put("network", profile.transport)
    put("security", profile.security)
    when (profile.security) {
        "reality" -> putJsonObject("realitySettings") {
            put("serverName", profile.serverName)
            put("fingerprint", profile.fingerprint)
            put("password", profile.publicKey)
            put("shortId", profile.shortId)
            if (profile.spiderX.isNotEmpty()) put("spiderX", profile.spiderX)
        }
        "tls" -> putJsonObject("tlsSettings") {
            put("serverName", profile.serverName)
            put("minVersion", "1.2")
            put("fingerprint", profile.fingerprint)
            if (profile.alpn.isNotEmpty()) putJsonArray("alpn") { profile.alpn.forEach { add(it) } }
        }
        else -> error("Unsupported VLESS security")
    }
    when (profile.transport) {
        "raw" -> Unit
        "grpc" -> putJsonObject("grpcSettings") {
            put("serviceName", profile.serviceName)
            put("multiMode", profile.mode == "multi")
            if (profile.transportHost.isNotEmpty()) put("authority", profile.transportHost)
        }
        "xhttp", "ws", "httpupgrade" -> putJsonObject("${profile.transport}Settings") {
            put("path", profile.path)
            if (profile.transportHost.isNotEmpty()) put("host", profile.transportHost)
            if (profile.transport == "xhttp" && profile.mode.isNotEmpty()) put("mode", profile.mode)
        }
        else -> error("Unsupported VLESS transport")
    }
}
