package app.spdvpn.backend.freemium

import app.spdvpn.backend.premium.*
import kotlinx.coroutines.*
import kotlinx.serialization.json.Json
import java.nio.file.Path

class FreemiumRuntime(val service: FreemiumService, val ssv: AdMobSsv, private val pg: PasarGuard) {
    fun start(scope: CoroutineScope) = scope.launch(Dispatchers.IO) { while(isActive) {
        try { service.reconcile() }catch(cancel:CancellationException){throw cancel}catch(_:Exception){}
        delay(15_000)
    } }
    suspend fun saveSettings(settings: FreemiumSettings,actor: String,now: Long): FreemiumSettings {
        settings.validate()
        if(settings.enabled) {
            (pg as? NativeFreemiumPasarGuard)?.validateConfiguration(settings)
                ?: error("Native Freemium provisioning required")
        }
        return service.store.save(settings,actor,now)
    }
    fun close()=pg.close()
    companion object {
        fun open(env: Map<String,String>, premium: PremiumConfig, reserved: List<Path>, json: Json): FreemiumRuntime? {
            val path=env["FREEMIUM_DATABASE_PATH"]?.let { Path.of(it).toFile().canonicalFile.toPath() } ?: return null
            require(reserved.none { it.toFile().canonicalFile.toPath()==path })
            // Deliberately never default to Premium's administrative credentials/groups.
            val groups=env["FREEMIUM_PASARGUARD_GROUP_IDS"].orEmpty().split(',').filter(String::isNotBlank).map { it.trim().toLong() }
            require(groups.isNotEmpty() && groups.none { it in premium.pasarGuardGroupIds })
            val username=requireNotNull(env["FREEMIUM_PASARGUARD_USERNAME"])
            require(username!=premium.pasarGuardUsername)
            val password=requireNotNull(env["FREEMIUM_PASARGUARD_PASSWORD"])
            require(password!=premium.pasarGuardPassword)
            val pg=HttpPasarGuard(PremiumConfig(databasePath=path,
                pasarGuardUrl=requireNotNull(env["FREEMIUM_PASARGUARD_BASE_URL"]),pasarGuardUsername=username,
                pasarGuardPassword=password,pasarGuardGroupIds=groups,
                allowLocalPasarGuardHttp=env["FREEMIUM_ALLOW_LOCAL_HTTP"]=="true"))
            val store=FreemiumStore(path,json)
            val native=NativeFreemiumPasarGuard(pg,groups.toSet(),
                requireNotNull(env["FREEMIUM_TEMPORARY_TEMPLATE_ID"]).toLong(),
                requireNotNull(env["FREEMIUM_REWARDED_TEMPLATE_ID"]).toLong(),store::settings)
            val unit=requireNotNull(env["FREEMIUM_REWARDED_SSV_AD_UNIT"])
            require(unit.matches(Regex("[0-9]{5,32}")))
            val keys=GoogleSsvKeys()
            return FreemiumRuntime(FreemiumService(store,native),AdMobSsv(unit,keys::key),native)
        }
    }
}
