package app.spdvpn.backend.panel

import app.spdvpn.backend.premium.PremiumProblem
import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.Path
import java.util.Locale
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit

internal class AndroidApkVerifier(private val aapt: String, private val signer: String, fingerprint: String?) {
    private val trusted = fingerprint?.lowercase(Locale.ROOT)?.takeIf { it.matches(Regex("[a-f0-9]{64}")) }
    val configured get() = trusted != null

    fun verify(path: Path): Pair<Int, String> {
        if (!configured) apkProblem(503, "APK_SIGNER_NOT_CONFIGURED", "Configure the trusted official signing fingerprint.")
        val verification = run(signer, "verify", "--verbose", "--print-certs", "-Werr", path.toString())
        val digests = Regex("""(?im)^Signer #\d+ certificate SHA-256 digest: ([a-f0-9]{64})\s*$""")
            .findAll(verification).map { it.groupValues[1].lowercase(Locale.ROOT) }.toList()
        if (digests.size != 1 || digests.single() != trusted ||
            verification.lineSequence().none { it.matches(Regex("""Verified using v[23](?:\.\d+)? scheme .*: true""")) } ||
            verification.lineSequence().any { it.startsWith("Signer #") && it.contains("certificate DN:") &&
                it.contains("CN=Android Debug", ignoreCase = true) }) {
            apkProblem(400, "APK_SIGNER_INVALID", "APK must be signed by the official production signer.")
        }
        val badging = run(aapt, "dump", "badging", path.toString())
        val packageLine = badging.lineSequence().singleOrNull { it.startsWith("package: ") } ?: invalidApk()
        val release = Regex("""^package: name='io\.spdvpn\.android' versionCode='([0-9]+)' versionName='([^']+)'(?: .*)?$""")
            .matchEntire(packageLine) ?: invalidApk()
        val attributes = Regex("""([A-Za-z]+)='([^']*)'""").findAll(packageLine.substringAfter("versionName='").substringAfter("'"))
            .associate { it.groupValues[1] to it.groupValues[2] }
        if ("split" in attributes || attributes["versionCodeMajor"]?.let { it != "0" } == true ||
            badging.lineSequence().any { it.startsWith("application-debuggable") }) invalidApk()
        val minSdk = Regex("""(?m)^sdkVersion:'(\d+)'$""").find(badging)?.groupValues?.get(1)?.toIntOrNull()
        if (minSdk == null || minSdk !in 1..26 ||
            badging.lineSequence().none { it.startsWith("native-code:") && "'arm64-v8a'" in it }) invalidApk()
        val version = release.groupValues[1].toIntOrNull()?.takeIf { it > 0 } ?: invalidApk()
        val name = release.groupValues[2].takeIf { it.isNotBlank() && it.length <= 64 && it.none(Char::isISOControl) }
            ?: invalidApk()
        return version to name
    }

    private fun run(vararg args: String): String {
        val process = try {
            ProcessBuilder(*args).redirectErrorStream(true).apply {
                environment().keys.retainAll(setOf("PATH", "JAVA_HOME"))
                environment()["LANG"] = "C"
            }.start()
        }
        catch (_: java.io.IOException) { apkProblem(503, "APK_TOOLS_UNAVAILABLE", "APK verification tools are unavailable.") }
        val reader = FutureTask {
            process.inputStream.use { input ->
                val bytes = input.readNBytes(262_145)
                if (bytes.size > 262_144) {
                    process.destroyForcibly()
                    invalidApk()
                }
                bytes.toString(UTF_8)
            }
        }
        Thread(reader, "apk-inspector-output").apply { isDaemon = true; start() }
        try {
            if (!process.waitFor(45, TimeUnit.SECONDS) || process.exitValue() != 0) invalidApk()
            return try { reader.get(2, TimeUnit.SECONDS) } catch (_: Exception) { invalidApk() }
        } finally {
            process.destroyForcibly()
            reader.cancel(true)
        }
    }
}

internal fun apkProblem(status: Int, code: String, message: String): Nothing = throw PremiumProblem(status, code, message)
internal fun invalidApk(): Nothing = apkProblem(400, "APK_INVALID", "Invalid or incompatible Android release APK.")
