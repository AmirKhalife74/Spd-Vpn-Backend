package app.spdvpn.backend.panel

import app.spdvpn.backend.premium.PremiumDatabase
import io.ktor.utils.io.ByteReadChannel
import io.ktor.utils.io.readAvailable
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.Serializable
import java.io.FileOutputStream
import java.io.RandomAccessFile
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.nio.file.Path
import java.nio.file.StandardCopyOption.ATOMIC_MOVE
import java.nio.file.attribute.PosixFilePermissions
import java.security.MessageDigest
import java.util.HexFormat
import java.util.UUID

internal const val APK_DOWNLOAD_PATH = "/download/android/latest"
internal const val APK_DOWNLOAD_URL = "https://api.spdapp.shop$APK_DOWNLOAD_PATH"
internal const val APK_MAX_BYTES = 128L * 1024 * 1024

@Serializable
data class HostedApk(val id: String, val versionCode: Int, val versionName: String, val size: Long, val sha256: String,
    val publishedAtEpochMillis: Long? = null, val mandatory: Boolean = false, val enabled: Boolean = false,
    val minimumSupportedVersionCode: Int = 1, val reminderIntervalSeconds: Long = 86_400,
    val changelog: String = "", val localizedChangelogs: Map<String,String> = emptyMap(),
    val telegramUrl: String? = null, val notificationsEnabled: Boolean = true) {
    internal fun release() = ManagedRelease(id, ClientPlatform.ANDROID_DIRECT, versionCode, versionName, APK_DOWNLOAD_URL,
        sha256, AnnouncementLocalization.legacy(changelog,localizedChangelogs), mandatory, minimumSupportedVersionCode, enabled, requireNotNull(publishedAtEpochMillis),
        notificationsEnabled = notificationsEnabled, reminderIntervalSeconds = reminderIntervalSeconds,
        localizedChangelogs = localizedChangelogs, telegramUrl = telegramUrl)
}

@Serializable
internal data class HostedApkState(val published: HostedApk?, val draft: HostedApk?, val verifierConfigured: Boolean)

@Serializable
internal data class PublishApk(val id: String, val mandatory: Boolean, val enabled: Boolean,
    val minimumSupportedVersionCode: Int? = null, val reminderIntervalSeconds: Long? = null,
    val changelog: String? = null, val localizedChangelogs: Map<String,String>? = null,
    val telegramUrl: String? = null, val notificationsEnabled: Boolean? = null)

private fun HostedApk.policy(request: PublishApk): HostedApk {
    val result=copy(mandatory=request.mandatory, enabled=request.enabled,
        minimumSupportedVersionCode=request.minimumSupportedVersionCode ?: minimumSupportedVersionCode,
        reminderIntervalSeconds=request.reminderIntervalSeconds ?: reminderIntervalSeconds,
        changelog=request.changelog?.trim() ?: changelog,
        localizedChangelogs=request.localizedChangelogs?.mapValues { it.value.trim() }?.filterValues { it.isNotEmpty() } ?: localizedChangelogs,
        telegramUrl=if(request.telegramUrl==null) telegramUrl else request.telegramUrl.trim().takeIf(String::isNotEmpty),
        notificationsEnabled=request.notificationsEnabled ?: notificationsEnabled)
    validateUpdatePolicy(result.minimumSupportedVersionCode,result.versionCode,result.reminderIntervalSeconds,
        result.changelog,result.localizedChangelogs,result.telegramUrl)
    return result
}

internal class HostedAndroidApks(private val files: Path, private val store: PanelContentStore, private val database: PremiumDatabase,
    private val verifier: AndroidApkVerifier, private val clock: () -> Long) {
    private val mutex = Mutex()
    private val mutations = Mutex()

    suspend fun cleanInterruptedUploads() = withContext(Dispatchers.IO) {
        if (!Files.isDirectory(files, NOFOLLOW_LINKS)) return@withContext
        val state = state()
        val keep = listOfNotNull(state.draft, state.published).map(::path).toSet()
        val managed = Regex("spd-hosted-[a-f0-9-]{36}\\.apk|spd-incoming-[0-9]+\\.part")
        Files.newDirectoryStream(files) { file ->
            file !in keep && managed.matches(file.fileName.toString()) && Files.isRegularFile(file, NOFOLLOW_LINKS)
        }.use { entries ->
            entries.forEach { file ->
                if (Files.deleteIfExists(file)) audit("startup", "APK_ORPHAN_DELETED")
            }
        }
    }

    suspend fun state(): HostedApkState = store.load().let { HostedApkState(it.androidApk, it.androidApkDraft, verifier.configured) }

    suspend fun upload(input: ByteReadChannel, declaredLength: Long?, actor: String, apkContent: Boolean): HostedApk = modify {
        var temporary: Path? = null
        try {
            if (!apkContent) apkProblem(415, "APK_CONTENT_TYPE_INVALID", "Expected an APK upload.")
            if (!verifier.configured) apkProblem(503, "APK_SIGNER_NOT_CONFIGURED", "Configure the trusted official signing fingerprint.")
            if (declaredLength != null && declaredLength !in 1..APK_MAX_BYTES) tooLarge()
            ensureDirectory()
            val scratch = Files.createTempFile(files, "spd-incoming-", ".part", privateFile)
            temporary = scratch
            val digest = MessageDigest.getInstance("SHA-256")
            var size = 0L
            FileOutputStream(scratch.toFile()).use { output ->
                withTimeout(300_000) {
                    val buffer = ByteArray(64 * 1024)
                    while (true) {
                        val count = input.readAvailable(buffer)
                        if (count == -1) break
                        size += count
                        if (size > APK_MAX_BYTES) tooLarge()
                        digest.update(buffer, 0, count)
                        output.write(buffer, 0, count)
                    }
                    output.fd.sync()
                }
            }
            if (size == 0L || (declaredLength != null && size != declaredLength)) invalidApk()
            val (version, name) = verifier.verify(scratch)
            val apk = HostedApk(UUID.randomUUID().toString(), version, name, size, HexFormat.of().formatHex(digest.digest()))
            withContext(NonCancellable) {
                Files.move(scratch, path(apk), ATOMIC_MOVE)
                var previous: HostedApk? = null
                try {
                    store.update { content ->
                        checkVersion(apk, content)
                        previous = content.androidApkDraft
                        content.copy(androidApkDraft = apk)
                    }
                } catch (error: Exception) {
                    Files.deleteIfExists(path(apk))
                    throw error
                }
                audit(actor, "APK_UPLOADED", apk)
                previous?.let { remove(it, actor) }
                apk
            }
        } catch (error: Exception) {
            withContext(NonCancellable) { audit(actor, if (error is CancellationException) "APK_UPLOAD_CANCELLED" else "APK_UPLOAD_FAILED") }
            throw error
        } finally {
            temporary?.let(Files::deleteIfExists)
        }
    }

    suspend fun publish(request: PublishApk, actor: String): HostedApk = modify {
        try {
            if (!verifier.configured) apkProblem(503, "APK_SIGNER_NOT_CONFIGURED", "Configure the trusted official signing fingerprint.")
            val current = store.load().androidApkDraft?.takeIf { it.id == request.id }
                ?: apkProblem(409, "APK_DRAFT_CHANGED", "Reload the current APK draft.")
            val file = path(current)
            if (!Files.isRegularFile(file, NOFOLLOW_LINKS) || Files.size(file) != current.size) invalidApk()
            if (verifier.verify(file) != (current.versionCode to current.versionName) || sha256(file) != current.sha256) invalidApk()
            val published = current.policy(request).copy(publishedAtEpochMillis = clock())
            withContext(NonCancellable) {
                var previous: HostedApk? = null
                store.update { content ->
                    checkVersion(published, content)
                    previous = content.androidApk
                    content.copy(androidApk = published, androidApkDraft = null)
                }
                audit(actor, "APK_PUBLISHED", published)
                previous?.let { remove(it, actor) }
                published
            }
        } catch (error: Exception) {
            withContext(NonCancellable) { audit(actor, "APK_PUBLICATION_FAILED") }
            throw error
        }
    }

    suspend fun settings(request: PublishApk, actor: String): HostedApk = modify {
        withContext(NonCancellable) {
            if (request.enabled && !verifier.configured)
                apkProblem(503, "APK_SIGNER_NOT_CONFIGURED", "Configure the trusted official signing fingerprint.")
            val updated = store.update { content ->
                val current = content.androidApk?.takeIf { it.id == request.id }
                    ?: apkProblem(409, "APK_RELEASE_CHANGED", "Reload the current APK release.")
                content.copy(androidApk = current.policy(request))
            }.androidApk!!
            audit(actor, "APK_SETTINGS_UPDATED", updated)
            updated
        }
    }

    // Open the immutable inode before allowing publication to unlink the superseded name.
    suspend fun open(): Pair<HostedApk, RandomAccessFile>? = mutex.withLock {
        var opened: RandomAccessFile? = null
        try {
            withContext(Dispatchers.IO) {
                val apk = store.load().androidApk?.takeIf { it.enabled } ?: return@withContext null
                val file = path(apk)
                if (!Files.isRegularFile(file, NOFOLLOW_LINKS) || Files.size(file) != apk.size) return@withContext null
                val handle = RandomAccessFile(file.toFile(), "r")
                opened = handle
                apk to handle
            }
        } catch (cancel: CancellationException) {
            opened?.close()
            throw cancel
        }
    }

    private suspend fun <T> modify(block: suspend () -> T): T {
        // A slow upload must not delay public reads of the current APK.
        if (!mutations.tryLock()) apkProblem(409, "APK_BUSY", "Another APK operation is in progress.")
        try { return withContext(Dispatchers.IO) { block() } }
        finally { mutations.unlock() }
    }

    private fun ensureDirectory() {
        if (!Files.exists(files, NOFOLLOW_LINKS))
            Files.createDirectory(files, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")))
        check(Files.isDirectory(files, NOFOLLOW_LINKS))
    }

    private fun path(apk: HostedApk): Path = files.resolve("spd-hosted-" + UUID.fromString(apk.id) + ".apk")

    private fun checkVersion(apk: HostedApk, content: PanelContentSnapshot) {
        if (content.androidApk?.versionCode?.let { apk.versionCode <= it } == true ||
            content.releases.any { it.platform == ClientPlatform.ANDROID_DIRECT &&
                (it.versionCode > apk.versionCode || (it.versionCode == apk.versionCode && !it.sha256.equals(apk.sha256, true))) }) {
            apkProblem(409, "APK_VERSION_CONFLICT", "APK version code must advance the published Android release.")
        }
    }

    private suspend fun remove(apk: HostedApk, actor: String) = mutex.withLock {
        val deleted = try { Files.deleteIfExists(path(apk)) } catch (_: java.io.IOException) {
            audit(actor, "APK_DELETE_FAILED", apk)
            false
        }
        if (deleted) audit(actor, "APK_DELETED", apk)
    }

    private suspend fun audit(actor: String, event: String, apk: HostedApk? = null) {
        val details = apk?.let { ":${it.versionCode}:${it.size}:${it.sha256}" }.orEmpty()
        // Audit metadata only; never include request paths, signer output, or APK bytes.
        database.tx { database.audit(it, actor, event + details, clock()) }
    }

    private fun sha256(file: Path): String {
        val digest = MessageDigest.getInstance("SHA-256")
        Files.newInputStream(file).use { input ->
            val buffer = ByteArray(64 * 1024)
            while (true) {
                val n = input.read(buffer)
                if (n == -1) break
                digest.update(buffer, 0, n)
            }
        }
        return HexFormat.of().formatHex(digest.digest())
    }

    private fun tooLarge(): Nothing = apkProblem(413, "APK_SIZE_INVALID", "APK must be between 1 byte and 128 MiB.")
    private val privateFile = PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rw-------"))
}
