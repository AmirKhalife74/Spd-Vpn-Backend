package app.spdvpn.backend.freexray

import java.io.BufferedInputStream
import java.io.FilterInputStream
import java.io.InputStream
import java.util.Base64

internal object StreamingVlessFeed {
    private const val MAX_LINE_BYTES = 4096
    private val whitespace = setOf(9, 10, 13, 32)

    fun read(
        input: InputStream, settings: FreeXraySettings, checkpoint: () -> Unit,
        candidate: (RealityProfile) -> Unit,
    ): Int {
        val raw = BufferedInputStream(object : FilterInputStream(input) {
            private var bytesRead = 0
            override fun read(target: ByteArray, offset: Int, length: Int): Int {
                val remaining = settings.maxFeedBytes - bytesRead
                val count = super.read(target, offset, minOf(length, remaining + 1))
                if (count > 0) {
                    require(count <= remaining) { "Free Xray feed byte limit exceeded" }
                    bytesRead += count
                }
                return count
            }
        })
        raw.mark(3)
        val bom = raw.readNBytes(3).contentEquals(byteArrayOf(0xef.toByte(), 0xbb.toByte(), 0xbf.toByte()))
        if (!bom) raw.reset()
        raw.mark(8192)
        val prefix = raw.readNBytes(4096).decodeToString().trimStart()
        raw.reset()
        val encoded = prefix.isNotEmpty() && !prefix.startsWith("#") &&
            prefix.none { it == ':' || it == '#' || it == '%' || it == '.' }
        val data = if (encoded) Base64.getDecoder().wrap(object : InputStream() {
            override fun read(): Int {
                var next = raw.read()
                while (next in whitespace) next = raw.read()
                return when (next) {
                    '-'.code -> '+'.code
                    '_'.code -> '/'.code
                    else -> next
                }
            }
        }).buffered() else raw

        val line = ByteArray(MAX_LINE_BYTES)
        var length = 0
        var overflow = false
        var rows = 0
        var rejected = 0
        var decoded = 0
        while (true) {
            val value = data.read()
            if (value >= 0) {
                require(++decoded <= settings.maxFeedBytes) { "Free Xray decoded byte limit exceeded" }
                if (decoded % 8192 == 0) checkpoint()
            }
            if (value != 10 && value >= 0) {
                if (length < line.size) line[length++] = value.toByte() else overflow = true
                continue
            }
            val text = if (overflow) null else line.decodeToString(endIndex = length, throwOnInvalidSequence = true)
                .let { if (rows == 0) it.removePrefix("\uFEFF").trim() else it.trim() }
            if (overflow || !text.isNullOrEmpty()) {
                require(++rows <= settings.maxFeedRows) { "Free Xray feed row limit exceeded" }
                val profile = text?.let(VlessSubscriptionParser::streamCandidate)
                if (profile == null) rejected++ else candidate(profile)
            }
            if (value < 0) break
            length = 0
            overflow = false
        }
        if (encoded) {
            // A padded decoder stops at the final quartet. Reject a second payload or trailing junk.
            while (true) {
                val next = raw.read()
                if (next < 0) break
                require(next in whitespace) { "Trailing Free Xray subscription data" }
            }
        }
        require(rows > 0) { "Empty Free Xray subscription" }
        return rejected
    }
}
