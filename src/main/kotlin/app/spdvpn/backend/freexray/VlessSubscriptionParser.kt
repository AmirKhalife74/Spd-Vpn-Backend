package app.spdvpn.backend.freexray

import kotlinx.serialization.Serializable
import java.net.InetAddress
import java.net.URI
import java.net.URLDecoder
import java.nio.charset.StandardCharsets.UTF_8
import java.security.MessageDigest
import java.util.Base64
import java.util.Locale
import java.util.UUID

@Serializable
data class RealityProfile(
    val host: String, val port: Int, val userId: String, val serverName: String,
    val fingerprint: String, val publicKey: String, val shortId: String, val flow: String,
    val spiderX: String,
    val transport: String = "raw",
    val security: String = "reality",
    val transportHost: String = "",
    val path: String = "",
    val serviceName: String = "",
    val mode: String = "",
    val alpn: List<String> = emptyList(),
) {
    // Preserve IDs and revisions for unchanged legacy RAW/REALITY profiles.
    internal val identity get() = digest(
        listOf(host, port.toString(), serverName, publicKey, shortId, flow) +
            if (transport == "raw" && security == "reality") emptyList()
            else listOf(transport, security, transportHost, path, serviceName, mode),
    )
    internal val revision get() = digest(listOf(identity, userId, fingerprint, spiderX) + alpn)
}

enum class VlessRejection {
    MALFORMED_LINK, UNSUPPORTED_PROTOCOL, INVALID_CREDENTIAL, UNSAFE_ENDPOINT,
    DUPLICATE_PARAMETER, UNSUPPORTED_PARAMETER, INSECURE_TLS, UNSUPPORTED_SECURITY,
    UNSUPPORTED_TRANSPORT, UNSUPPORTED_ENCRYPTION, UNSUPPORTED_FLOW, INVALID_SERVER_NAME,
    INVALID_FINGERPRINT, INVALID_REALITY_KEY, INVALID_SHORT_ID, INVALID_TRANSPORT_OPTIONS,
    CONFLICTING_PROFILES,
}

data class ParsedSubscription(
    val profiles: List<RealityProfile>,
    val rejected: Int,
    val rejectionCounts: Map<VlessRejection, Int> = emptyMap(),
)

object VlessSubscriptionParser {
    const val MAX_BYTES = 512 * 1024
    private const val MAX_ROWS = 2_000
    private val allowed = setOf(
        "type", "security", "encryption", "sni", "fp", "pbk", "sid", "flow", "spx", "headerType",
        "host", "path", "serviceName", "authority", "mode", "alpn", "allowInsecure", "insecure", "packetEncoding",
    )
    private val fingerprints = setOf(
        "chrome", "firefox", "safari", "ios", "android", "edge", "360", "qq",
        "random", "randomized", "randomizednoalpn",
    )
    private val shortIdPattern = Regex("(?:[0-9a-f]{2}){0,8}")
    private val servicePattern = Regex("[A-Za-z0-9_./-]{0,256}")
    private val forbiddenPathEscapes = Regex("%(?:0[0-9a-f]|1[0-9a-f]|7f|5c)", RegexOption.IGNORE_CASE)

    fun parse(bytes: ByteArray): ParsedSubscription {
        require(bytes.size in 1..MAX_BYTES)
        val body = bytes.decodeToString(throwOnInvalidSequence = true).trim().removePrefix("\uFEFF").trim()
        val compact = body.filterNot(Char::isWhitespace)
        val text = if (compact.matches(Regex("[A-Za-z0-9+/_=-]+"))) {
            runCatching { Base64.getDecoder().decode(compact) }
                .recoverCatching { Base64.getUrlDecoder().decode(compact) }
                .getOrThrow().decodeToString(throwOnInvalidSequence = true)
        } else body
        val rows = text.lineSequence().map(String::trim).filter(String::isNotEmpty).take(MAX_ROWS + 1).toList()
        require(rows.size in 1..MAX_ROWS)
        val counts = mutableMapOf<VlessRejection, Int>()
        val parsed = rows.mapNotNull {
            try {
                parseLink(it)
            } catch (error: Rejected) {
                counts.merge(error.reason, 1, Int::plus)
                null
            }
        }
        val profiles = parsed.groupBy { it.identity }.values.mapNotNull { group ->
            group.distinct().singleOrNull().also {
                if (it == null) counts.merge(VlessRejection.CONFLICTING_PROFILES, group.size, Int::plus)
            }
        }
        return ParsedSubscription(profiles, counts.values.sum(), counts)
    }

    internal fun streamCandidate(link: String): RealityProfile? = try {
        parseLink(link)
    } catch (_: Rejected) {
        null
    }

    private fun parseLink(link: String): RealityProfile {
        requireProfile(link.length <= 4096, VlessRejection.MALFORMED_LINK)
        requireProfile(link.startsWith("vless://", ignoreCase = true), VlessRejection.UNSUPPORTED_PROTOCOL)
        val uri = try { URI(link) } catch (_: java.net.URISyntaxException) {
            throw Rejected(VlessRejection.MALFORMED_LINK)
        }
        requireProfile(uri.port in 1..65535 && uri.rawPath.isNullOrEmpty(), VlessRejection.MALFORMED_LINK)
        val rawId = uri.rawUserInfo.orEmpty()
        val userId = try { UUID.fromString(rawId).toString() } catch (_: IllegalArgumentException) {
            throw Rejected(VlessRejection.INVALID_CREDENTIAL)
        }
        requireProfile(userId.equals(rawId, ignoreCase = true), VlessRejection.INVALID_CREDENTIAL)
        val host = uri.host?.lowercase(Locale.ROOT)?.removePrefix("[")?.removeSuffix("]").orEmpty()
        val publicHost = if (host.isEmpty() || '%' in host) false
        else if (host.contains(':') || host.all { it.isDigit() || it == '.' }) {
            try { isPublicAddress(InetAddress.getByName(host)) } catch (_: java.net.UnknownHostException) { false }
        } else isDnsName(host)
        requireProfile(publicHost, VlessRejection.UNSAFE_ENDPOINT)

        val params = query(uri.rawQuery.orEmpty())
        requireProfile(params["allowInsecure"] in setOf(null, "0", "false") &&
            params["insecure"] in setOf(null, "0", "false"), VlessRejection.INSECURE_TLS)
        val security = params["security"].orEmpty().lowercase(Locale.ROOT)
        requireProfile(security in setOf("reality", "tls"), VlessRejection.UNSUPPORTED_SECURITY)
        val transport = when (params["type"].orEmpty().lowercase(Locale.ROOT)) {
            "", "tcp", "raw" -> "raw"
            "grpc" -> "grpc"
            "xhttp", "splithttp" -> "xhttp"
            "ws", "websocket" -> "ws"
            "httpupgrade" -> "httpupgrade"
            else -> throw Rejected(VlessRejection.UNSUPPORTED_TRANSPORT)
        }
        requireProfile(security != "reality" || transport in setOf("raw", "grpc", "xhttp"), VlessRejection.UNSUPPORTED_TRANSPORT)
        requireProfile(params["encryption"] in setOf(null, "none"), VlessRejection.UNSUPPORTED_ENCRYPTION)
        val flow = params["flow"].orEmpty()
        requireProfile(flow.isEmpty() || flow == "xtls-rprx-vision" && transport == "raw", VlessRejection.UNSUPPORTED_FLOW)

        // The pinned native VLESS core automatically uses XUDP for supported Vision UDP requests.
        val packetEncoding = params["packetEncoding"].orEmpty()
        requireProfile(packetEncoding.isEmpty() || packetEncoding == "xudp" && flow == "xtls-rprx-vision",
            VlessRejection.INVALID_TRANSPORT_OPTIONS)

        val sni = params["sni"].orEmpty().ifEmpty { if (security == "tls") host else "" }.lowercase(Locale.ROOT)
        requireProfile(isDnsName(sni) && sni.any(Char::isLetter), VlessRejection.INVALID_SERVER_NAME)
        val fp = params["fp"].orEmpty().ifEmpty { "chrome" }.lowercase(Locale.ROOT)
        requireProfile(fp in fingerprints, VlessRejection.INVALID_FINGERPRINT)
        val key = params["pbk"].orEmpty()
        val sid = params["sid"].orEmpty().lowercase(Locale.ROOT)
        val spider = params["spx"].orEmpty()
        val alpn = params["alpn"]?.takeIf(String::isNotEmpty)?.split(',').orEmpty()
        if (security == "reality") {
            val keyBytes = try { Base64.getUrlDecoder().decode(key) } catch (_: IllegalArgumentException) {
                throw Rejected(VlessRejection.INVALID_REALITY_KEY)
            }
            requireProfile(keyBytes.size == 32 && keyBytes.any { it != 0.toByte() } &&
                Base64.getUrlEncoder().withoutPadding().encodeToString(keyBytes) == key, VlessRejection.INVALID_REALITY_KEY)
            requireProfile(shortIdPattern.matches(sid), VlessRejection.INVALID_SHORT_ID)
            requireProfile(validPath(spider) && alpn.isEmpty(), VlessRejection.INVALID_TRANSPORT_OPTIONS)
        } else {
            requireProfile(key.isEmpty() && sid.isEmpty() && spider.isEmpty() &&
                alpn.distinct() == alpn && alpn.all { it in setOf("h2", "http/1.1") },
                VlessRejection.INVALID_TRANSPORT_OPTIONS)
        }

        val mode = params["mode"].orEmpty()
        val authority = params["authority"].orEmpty().lowercase(Locale.ROOT)
        val tunnelHost = params["host"].orEmpty().lowercase(Locale.ROOT)
        val service = params["serviceName"].orEmpty()
        val path = params["path"].orEmpty()
        requireProfile(params["headerType"] in setOf(null, "", "none"), VlessRejection.INVALID_TRANSPORT_OPTIONS)
        requireProfile(tunnelHost.isEmpty() || isDnsName(tunnelHost), VlessRejection.INVALID_TRANSPORT_OPTIONS)
        requireProfile(validPath(path), VlessRejection.INVALID_TRANSPORT_OPTIONS)
        if (transport == "grpc") {
            requireProfile(path.isEmpty() && (authority.isEmpty() || isDnsName(authority)) &&
                (authority.isEmpty() || tunnelHost.isEmpty() || authority == tunnelHost) &&
                servicePattern.matches(service) && mode in setOf("", "gun", "multi") &&
                (alpn.isEmpty() || "h2" in alpn), VlessRejection.INVALID_TRANSPORT_OPTIONS)
        } else {
            requireProfile(service.isEmpty() && authority.isEmpty() &&
                (mode.isEmpty() || transport == "xhttp" && mode in setOf("auto", "packet-up", "stream-up", "stream-one")),
                VlessRejection.INVALID_TRANSPORT_OPTIONS)
        }
        // A RAW link without HTTP header camouflage has no Host or path settings.
        val transportHost = if (transport == "raw") "" else authority.ifEmpty { tunnelHost }
        val transportPath = if (transport in setOf("raw", "grpc")) "" else path.ifEmpty { "/" }
        val canonicalMode = mode.takeUnless { it in setOf("auto", "gun") }.orEmpty()
        return RealityProfile(host, uri.port, userId, sni, fp, key, sid, flow, spider,
            transport, security, transportHost, transportPath, service, canonicalMode, alpn)
    }

    private fun query(raw: String): Map<String, String> = buildMap {
        if (raw.isEmpty()) return@buildMap
        for (part in raw.split('&')) {
            if (part.isEmpty()) continue
            val fields = part.split('=', limit = 2)
            requireProfile(fields.size == 2, VlessRejection.MALFORMED_LINK)
            requireProfile(fields[0] in allowed, VlessRejection.UNSUPPORTED_PARAMETER)
            val value = URLDecoder.decode(fields[1].replace("+", "%2B"), UTF_8)
            requireProfile(value.none(Char::isISOControl) && '\uFFFD' !in value, VlessRejection.MALFORMED_LINK)
            requireProfile(put(fields[0], value) == null, VlessRejection.DUPLICATE_PARAMETER)
        }
    }

    private fun validPath(path: String): Boolean = path.isEmpty() || (
        path.length <= 512 && path.startsWith('/') && !path.startsWith("//") &&
            '#' !in path && '\\' !in path && path.none { it.isISOControl() || it.isWhitespace() } &&
            !forbiddenPathEscapes.containsMatchIn(path)
        )

    private fun requireProfile(condition: Boolean, reason: VlessRejection) {
        if (!condition) throw Rejected(reason)
    }

    private class Rejected(val reason: VlessRejection) : IllegalArgumentException(reason.name)
}

internal fun isDnsName(host: String): Boolean =
    host.length <= 253 && '.' in host && host.split('.').all {
        it.matches(Regex("[a-z0-9](?:[a-z0-9-]{0,61}[a-z0-9])?"))
    } && !host.endsWith(".localhost") && !host.endsWith(".local") && !host.endsWith(".internal")

internal fun digest(parts: List<String>): String = MessageDigest.getInstance("SHA-256")
    .digest(parts.joinToString("") { "${it.length}:$it" }.toByteArray())
    .joinToString("") { "%02x".format(it) }
