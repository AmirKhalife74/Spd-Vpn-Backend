package app.spdvpn.backend.freexray

import app.spdvpn.backend.model.ApiResponse
import app.spdvpn.backend.model.ApiError
import app.spdvpn.backend.model.ApiErrorResponse
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.request.*
import io.ktor.server.response.*
import io.ktor.server.routing.*
import kotlinx.coroutines.CoroutineScope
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
)

fun Route.freeXrayPublicRoutes(runtime: FreeXrayRuntime? = null) {
    route("/v2/free/servers") {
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
                )))
            }
        }
    }
}
