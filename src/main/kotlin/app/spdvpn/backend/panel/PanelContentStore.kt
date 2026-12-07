package app.spdvpn.backend.panel

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import java.io.FileOutputStream
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.StandardCopyOption

interface PanelContentStore {
    suspend fun load(): PanelContentSnapshot
    suspend fun update(transform: (PanelContentSnapshot) -> PanelContentSnapshot): PanelContentSnapshot
}

class FilePanelContentStore(
    private val path: Path,
    private val json: Json,
) : PanelContentStore {
    private val mutex = Mutex()
    private var cached: PanelContentSnapshot? = null

    override suspend fun load(): PanelContentSnapshot = mutex.withLock {
        cached ?: readFromDisk().also { cached = it }
    }

    override suspend fun update(
        transform: (PanelContentSnapshot) -> PanelContentSnapshot,
    ): PanelContentSnapshot = mutex.withLock {
        val current = cached ?: readFromDisk()
        val updated = transform(current)
        val apkChanged = current.androidApk != updated.androidApk || current.androidApkDraft != updated.androidApkDraft
        writeToDisk(updated, requireAtomic = apkChanged)
        cached = updated
        updated
    }

    private suspend fun readFromDisk(): PanelContentSnapshot = withContext(Dispatchers.IO) {
        if (!Files.exists(path)) return@withContext PanelContentSnapshot()
        json.decodeFromString<PanelContentSnapshot>(Files.readString(path))
    }

    private suspend fun writeToDisk(snapshot: PanelContentSnapshot, requireAtomic: Boolean) = withContext(Dispatchers.IO) {
        path.parent?.let(Files::createDirectories)
        val temporary = path.resolveSibling("${path.fileName}.tmp")
        FileOutputStream(temporary.toFile()).use { output ->
            output.write(json.encodeToString(snapshot).toByteArray(Charsets.UTF_8))
            output.fd.sync()
        }

        try {
            Files.move(
                temporary,
                path,
                StandardCopyOption.ATOMIC_MOVE,
                StandardCopyOption.REPLACE_EXISTING,
            )
        } catch (error: AtomicMoveNotSupportedException) {
            if (requireAtomic) {
                Files.deleteIfExists(temporary)
                throw error
            }
            Files.move(temporary, path, StandardCopyOption.REPLACE_EXISTING)
        }
        Unit
    }
}

class InMemoryPanelContentStore(
    initial: PanelContentSnapshot = PanelContentSnapshot(),
) : PanelContentStore {
    private val mutex = Mutex()
    private var snapshot = initial

    override suspend fun load(): PanelContentSnapshot = mutex.withLock { snapshot }

    override suspend fun update(
        transform: (PanelContentSnapshot) -> PanelContentSnapshot,
    ): PanelContentSnapshot = mutex.withLock {
        transform(snapshot).also { snapshot = it }
    }
}
