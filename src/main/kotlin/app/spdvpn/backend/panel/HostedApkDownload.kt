package app.spdvpn.backend.panel

import io.ktor.http.*
import io.ktor.server.application.*
import io.ktor.server.response.*
import io.ktor.utils.io.writeFully
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.withContext

internal val apkContentType = ContentType("application", "vnd.android.package-archive")

internal suspend fun ApplicationCall.downloadAndroidApk(service: HostedAndroidApks, head: Boolean) {
    response.header(HttpHeaders.CacheControl, "no-store, no-transform")
    val (apk, file) = service.open() ?: return respond(HttpStatusCode.NotFound)
    val etag = "\"sha256-${apk.sha256}\""
    response.header(HttpHeaders.ETag, etag)
    response.header(HttpHeaders.AcceptRanges, "bytes")
    response.header(HttpHeaders.ContentDisposition, "attachment; filename=SPD-VPN-latest.apk")
    val rangeHeader = request.headers[HttpHeaders.Range]
    val ifRange = request.headers[HttpHeaders.IfRange]
    val ranged = !head && rangeHeader?.startsWith("bytes=", ignoreCase = true) == true &&
        ',' !in rangeHeader && (ifRange == null || ifRange == etag)
    val range = if (ranged) parseRange(rangeHeader.substringAfter('='), apk.size) else 0L..(apk.size - 1)
    if (range == null) {
        file.close()
        response.header(HttpHeaders.ContentRange, "bytes */${apk.size}")
        return respond(HttpStatusCode.RequestedRangeNotSatisfiable)
    }
    val size = range.last - range.first + 1
    if (head) {
        file.close()
        response.header(HttpHeaders.ContentType, apkContentType.toString())
        response.header(HttpHeaders.ContentLength, size.toString())
        return respond(HttpStatusCode.OK)
    }
    if (ranged) response.header(HttpHeaders.ContentRange, "bytes ${range.first}-${range.last}/${apk.size}")
    val completion = currentCoroutineContext()[Job]?.invokeOnCompletion { error ->
        if (error != null) runCatching { file.close() }
    }
    try {
        respondBytesWriter(apkContentType, if (ranged) HttpStatusCode.PartialContent else HttpStatusCode.OK, size) {
            try {
                withContext(Dispatchers.IO) {
                    file.use {
                        file.seek(range.first)
                        val buffer = ByteArray(64 * 1024)
                        var remaining = size
                        while (remaining > 0) {
                            val count = minOf(buffer.size.toLong(), remaining).toInt()
                            file.readFully(buffer, 0, count)
                            writeFully(buffer, 0, count)
                            remaining -= count
                        }
                    }
                }
            } finally {
                completion?.dispose()
                file.close()
            }
        }
    } catch (error: Throwable) {
        completion?.dispose()
        file.close()
        throw error
    }
}

private fun parseRange(value: String, size: Long): LongRange? {
    val components = Regex("""(\d*)-(\d*)""").matchEntire(value.trim()) ?: return null
    val (start, end) = components.destructured
    if (start.isEmpty()) {
        val suffix = end.toLongOrNull()?.takeIf { it > 0 } ?: return null
        return (size - minOf(size, suffix)) until size
    }
    val first = start.toLongOrNull()?.takeIf { it < size } ?: return null
    val last = if (end.isEmpty()) size - 1 else end.toLongOrNull()?.coerceAtMost(size - 1) ?: return null
    return if (last < first) null else first..last
}
