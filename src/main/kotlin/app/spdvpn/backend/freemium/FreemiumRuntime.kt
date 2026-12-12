package app.spdvpn.backend.freemium

import app.spdvpn.backend.premium.*
import kotlinx.coroutines.*
import kotlinx.serialization.json.Json
import java.nio.file.Path

class FreemiumRuntime(val service: FreemiumService, val ssv: AdMobSsv, private val pg: PasarGuard, private val closeProvider: Boolean = true) {
    fun start(scope: CoroutineScope) = scope.launch(Dispatchers.IO) { while(isActive) {
        try { service.reconcile() }catch(cancel:CancellationException){throw cancel}catch(_:Exception){}
        delay(15_000)
    } }
    suspend fun saveSettings(settings: FreemiumSettings,actor: String,now: Long): FreemiumSettings {
        settings.validate()
        return service.store.save(settings,actor,now)
    }
    fun close(){if(closeProvider)pg.close()}
    companion object {
        fun open(env: Map<String,String>, premium: PremiumConfig, reserved: List<Path>, json: Json, provider: PasarGuard? = null): FreemiumRuntime? {
            val path=env["FREEMIUM_DATABASE_PATH"]?.let { Path.of(it).toFile().canonicalFile.toPath() } ?: return null
            require(reserved.none { it.toFile().canonicalFile.toPath()==path })
            require(premium.pasarGuardGroupIds.isNotEmpty()) { "Configure the existing authorized PASARGUARD_GROUP_IDS" }
            val pg=provider ?: HttpPasarGuard(premium)
            val store=FreemiumStore(path,json)
            val unit=requireNotNull(env["FREEMIUM_REWARDED_SSV_AD_UNIT"])
            require(unit.matches(Regex("[0-9]{5,32}")))
            val keys=GoogleSsvKeys()
            return FreemiumRuntime(FreemiumService(store,pg),AdMobSsv(unit,keys::key),pg,provider==null)
        }
    }
}
