package app.spdvpn.backend.premium

import kotlinx.coroutines.*
import app.spdvpn.backend.panel.*
import app.spdvpn.backend.applicationJson
import kotlin.time.Duration.Companion.seconds

class PremiumRuntime private constructor(val config: PremiumConfig, val service: PremiumService,
    private val pg: PasarGuard, val panel: PanelService, internal val apks: HostedAndroidApks, val analytics: app.spdvpn.backend.analytics.AnalyticsRuntime?) {
    fun start(scope: CoroutineScope): Job = scope.launch {
        while (isActive) {
            try { service.synchronizePending() }
            catch (cancel: CancellationException) { throw cancel }
            catch (_: Exception) { /* Durable operations remain pending for the next sweep; no secrets logged. */ }
            delay(15_000)
        }
    }
    internal val provider: PasarGuard get() = pg
    fun close() { analytics?.close();pg.close() }
    companion object {
        suspend fun open(config: PremiumConfig, pg: PasarGuard = HttpPasarGuard(config),
            passwords: PasswordHasher = PasswordHasher(), clock: () -> Long = System::currentTimeMillis): PremiumRuntime {
            val database = PremiumDatabase(config.databasePath)
            database.initialize(config.defaultQuotaBytes)
            val security = PremiumSecurity(database, config, passwords, clock)
            security.initialize()
            val json = applicationJson()
            val content = FilePanelContentStore(config.panelContentPath, json)
            val announcements = AnnouncementStore(database, json, clock)
            announcements.initialize(content.load().announcements)
            val panel = PanelService(content, announcements, ClientPresenceTracker(150.seconds, clock), clock = clock)
            val apks = HostedAndroidApks(config.databasePath.resolveSibling("android-apk"), content, database,
                AndroidApkVerifier(config.androidApkAapt, config.androidApkSigner, config.androidApkSignerSha256), clock)
            try { apks.cleanInterruptedUploads() }
            catch (cancel: CancellationException) { throw cancel }
            catch (_: java.io.IOException) {
                org.slf4j.LoggerFactory.getLogger(PremiumRuntime::class.java).warn("APK orphan cleanup deferred")
            }
            val analytics=try {
                val path=config.databasePath.resolveSibling("analytics.sqlite")
                require(path.toAbsolutePath().normalize()!=config.databasePath.toAbsolutePath().normalize())
                app.spdvpn.backend.analytics.AnalyticsRuntime(path,database)
            } catch(_:Exception){null}
            return PremiumRuntime(config, PremiumService(database, security, pg, passwords, clock,
                purchaseSettings = panel::premiumPurchaseSettings), pg, panel, apks, analytics)
        }
    }
}
