package app.spdvpn.backend.freexray

import app.spdvpn.backend.model.ApiResponse
import app.spdvpn.backend.model.ApiError
import app.spdvpn.backend.model.ApiErrorResponse
import io.ktor.http.ContentType
import io.ktor.http.contentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.request.*
import io.ktor.server.response.*
import io.ktor.server.routing.*
import kotlinx.coroutines.withTimeoutOrNull
import io.ktor.utils.io.readAvailable
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.nio.file.Path
import java.util.Base64
import java.util.Locale

class FreeXrayRuntime private constructor(
    val catalog: FreeXrayCatalog,
    private val fetcher: ApprovedSubscriptionFetcher,
    private val probeConfig: XrayProbeConfig?,
) {
    private val collector = FreeXrayCollector(catalog, fetcher::fetch)
    fun start(scope: CoroutineScope) {
        scope.launch(Dispatchers.IO) {
            while(isActive) {
                try { catalog.clientHealth.prune(System.currentTimeMillis()) }
                catch(cancel:kotlinx.coroutines.CancellationException){throw cancel}
                catch(_:Exception){org.slf4j.LoggerFactory.getLogger(FreeXrayRuntime::class.java).warn("Client health retention cleanup deferred")}
                delay(15*60_000L)
            }
        }
        collector.start(scope)
        probeConfig?.let { config ->
            val runner = XrayProcessRunner(config.copy(concurrency = 4))
            FreeXrayProber(catalog, runner::run).start(scope)
                .invokeOnCompletion { runner.close() }
        }
    }

    internal suspend fun published() = withContext(Dispatchers.IO) {
        if (probeConfig == null) emptyList() else catalog.published(System.currentTimeMillis())
    }

    suspend fun fetchNow(id: String, actor: String): String = withContext(Dispatchers.IO) {
        val status = catalog.fetchRequestStatus(id, System.currentTimeMillis())
        if (status != "READY") status else if (collector.request(id, actor)) "SCHEDULED" else "BUSY"
    }

    suspend fun create(draft: FreeXraySourceDraft, actor: String): String = withContext(Dispatchers.IO) {
        fetcher.validate(draft.url)
        catalog.create(draft, actor, System.currentTimeMillis())
    }

    companion object {
        fun open(env: Map<String, String>, reservedPaths: List<Path>, json: Json): FreeXrayRuntime? {
            val configuredPath = env["FREE_XRAY_DATABASE_PATH"] ?: return null
            val path = Path.of(configuredPath).toFile().canonicalFile.toPath()
            require(reservedPaths.none { it.toFile().canonicalFile.toPath() == path })
            val hosts = env["FREE_XRAY_SOURCE_HOSTS"].orEmpty().split(',').map { it.trim().lowercase(Locale.ROOT) }
                .filter(String::isNotEmpty).toSet()
            require(hosts.isNotEmpty() && hosts.all { isDnsName(it) && it.any(Char::isLetter) })
            val key = Base64.getDecoder().decode(requireNotNull(env["FREE_XRAY_CATALOG_KEY"]))
            val probe = XrayProbeConfig.open(env)
            val defaults = FreeXraySettings(probeConcurrency = probe?.concurrency ?: 2)
            return FreeXrayRuntime(FreeXrayCatalog(path, key, json, defaults), ApprovedSubscriptionFetcher(hosts), probe)
        }
    }
}

@Serializable data class FreeProviderStatus(val provider: String, val vpnGateProbingEnabled: Boolean)

@Serializable data class FreeXraySourceCreated(val id: String)
@Serializable data class FreeXraySourceList(val enabled: Boolean, val sources: List<FreeXraySourceView>)
@Serializable data class FreeXraySourceUpdated(val updated: Boolean = true)
@Serializable data class FreeXrayProcessing(val collectionEnabled: Boolean, val probingEnabled: Boolean)
@Serializable data class FreeXrayPublication(val enabled: Boolean)
@Serializable data class FreeXraySourceTransition(val state: SourceState)
@Serializable private data class FreeXrayCatalogResponse(val generation: Long = 0, val servers: List<FreeXrayServer> = emptyList())
@Serializable private data class FreeXrayServer(
    val id: String, val revision: Long, val expiresAt: Long, val score: Int, val countryCode: String? = null,
)
@Serializable private data class FreeXrayProfileResponse(
    val id: String, val revision: Long, val expiresAt: Long, val profile: RealityProfile,
    val reportReceipt: String? = null,
)

fun Route.freeXrayPublicRoutes(runtime: FreeXrayRuntime? = null, freeEnabled:suspend ()->Boolean = {true}) {
    get("/v2/free/provider") {
        call.response.header(HttpHeaders.CacheControl, "no-store")
        val settings = withContext(Dispatchers.IO) { runtime?.catalog?.settings() }
        call.respond(ApiResponse(data = FreeProviderStatus(settings?.freeProvider ?: "VPN_GATE",
            settings?.vpnGateProbingEnabled ?: true)))
    }
    post("/v2/free/client-health") {
        call.response.header(HttpHeaders.CacheControl, "no-store")
        try {
            val active = runtime ?: throw ClientReportRejected(503, "CLIENT_REPORTING_UNAVAILABLE")
            if(!active.catalog.clientHealth.allowRequest(System.currentTimeMillis()))throw ClientReportRejected(429,"CLIENT_REPORT_LIMIT")
            if (call.request.contentType().withoutParameters() != ContentType.Application.Json)
                throw ClientReportRejected(400, "CLIENT_REPORT_INVALID")
            val report = withTimeoutOrNull(3000) {
                val channel = call.receiveChannel(); val buffer = ByteArray(4097); var count=0
                while(count<buffer.size) {
                    val n=channel.readAvailable(buffer,count,buffer.size-count)
                    if(n<0)break
                    count+=n
                }
                if(count>4096)throw ClientReportRejected(413,"CLIENT_REPORT_TOO_LARGE")
                try { Json { ignoreUnknownKeys=false }.decodeFromString(FreeClientReport.serializer(),buffer.decodeToString(0,count)) }
                catch (_: kotlinx.serialization.SerializationException) { throw ClientReportRejected(400,"CLIENT_REPORT_INVALID") }
            } ?: throw ClientReportRejected(408,"CLIENT_REPORT_TIMEOUT")
            val accepted=withContext(Dispatchers.IO) { active.catalog.clientHealth.accept(report,System.currentTimeMillis()) }
            call.respond(HttpStatusCode.Accepted,ApiResponse(data=mapOf("accepted" to accepted)))
        } catch (e:ClientReportRejected) {
            call.respond(HttpStatusCode.fromValue(e.status),ApiErrorResponse(error=ApiError(e.code,"Client health report rejected")))
        }
    }
    route("/v2/free/servers") {
        intercept(io.ktor.server.application.ApplicationCallPipeline.Call) {
            if(!freeEnabled())throw app.spdvpn.backend.premium.PremiumProblem(403,"FREE_DISABLED","Free VPN is unavailable")
        }
        get {
            val servers = diverseFreeShortlist(runtime?.published().orEmpty()).map { (candidate, score) ->
                FreeXrayServer(candidate.endpointId, candidate.revision, candidate.expiresAt, score, candidate.countryCode)
            }
            val version = if (servers.isEmpty()) "0" else digest(servers.map(FreeXrayServer::toString))
            val etag = "\"free-xray-v2-$version\""
            val generation = version.take(15).toLong(16)
            call.response.header(HttpHeaders.ETag, etag)
            call.response.header(HttpHeaders.CacheControl, "no-cache")
            val tags = call.request.header(HttpHeaders.IfNoneMatch).orEmpty().split(',').map(String::trim)
            if (tags.any { it == "*" || it.removePrefix("W/") == etag }) call.respond(HttpStatusCode.NotModified)
            else call.respond(ApiResponse(data = FreeXrayCatalogResponse(generation, servers)))
        }
        get("/{id}/profile") {
            call.response.header(HttpHeaders.CacheControl, "no-store")
            val candidate = runtime?.published()?.firstOrNull { it.first.endpointId == call.parameters["id"] }?.first
            if (candidate == null) {
                call.respond(HttpStatusCode.NotFound, ApiErrorResponse(error = ApiError(
                    "PROFILE_NOT_AVAILABLE", "Free Xray profile unavailable",
                )))
            } else {
                call.respond(ApiResponse(data = FreeXrayProfileResponse(
                    candidate.endpointId, candidate.revision, candidate.expiresAt, candidate.profile,
                    runtime.catalog.clientHealth.issue(candidate.endpointId,candidate.revision,System.currentTimeMillis()),
                )))
            }
        }
    }
}
