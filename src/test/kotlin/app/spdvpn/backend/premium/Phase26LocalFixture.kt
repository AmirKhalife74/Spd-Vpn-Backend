package app.spdvpn.backend.premium

import app.spdvpn.backend.configureApplication
import app.spdvpn.backend.cache.InMemoryCatalogCacheStore
import app.spdvpn.backend.config.AppConfig
import app.spdvpn.backend.operations.*
import app.spdvpn.backend.service.CatalogService
import app.spdvpn.backend.source.*
import app.spdvpn.backend.vpnGateCsv
import io.ktor.server.engine.embeddedServer
import io.ktor.server.netty.Netty
import io.ktor.server.application.*
import io.ktor.server.response.header
import kotlinx.coroutines.*
import java.nio.file.Path
import kotlin.time.Duration.Companion.seconds

/** Test classpath only, loopback only, temporary stores, fake VPN/provider, sender paused. */
fun main()=runBlocking<Unit> {
    val full=System.getenv("SPD_ADMIN_FULL_FIXTURE")=="true"
    val f=PremiumFixture()
    f.runtime=PremiumRuntime.open(PremiumConfig(databasePath=f.directory.resolve("accounts.sqlite"),adminOrigin="http://127.0.0.1:18086",insecureLocalCookies=true,enforceLoginDeviceLimits=full),f.pg,PasswordHasher(8192,1)) { f.now }
    f.service.security.bootstrap("local-qa","local-only-validation-password")
    f.create("qa-member");f.service.synchronizePending()
    if(full){repeat(24){f.create("qa-page-"+it.toString().padStart(2,'0'))};f.service.synchronizePending()}
    // Test-only deterministic fake-provider worker; never exposed as an HTTP control.
    if(full)CoroutineScope(SupervisorJob()+Dispatchers.Default).launch {
        while(isActive){f.service.synchronizePending();delay(250)}
    }
    val json=app.spdvpn.backend.applicationJson()
    val fm=if(full){
        val store=app.spdvpn.backend.freemium.FreemiumStore(f.directory.resolve("freemium.sqlite"),json)
        app.spdvpn.backend.freemium.FreemiumRuntime(app.spdvpn.backend.freemium.FreemiumService(store,f.pg){f.now},
            app.spdvpn.backend.freemium.AdMobSsv("123456",{error("SSV_NOT_USED_IN_ADMIN_FIXTURE")}){f.now},f.pg,false)
    }else null
    val fx=if(full)app.spdvpn.backend.freexray.FreeXrayRuntime.open(mapOf(
        "FREE_XRAY_DATABASE_PATH" to f.directory.resolve("catalog.sqlite").toString(),"FREE_XRAY_SOURCE_HOSTS" to "example.test",
        "FREE_XRAY_CATALOG_KEY" to java.util.Base64.getEncoder().encodeToString(ByteArray(32){7})),emptyList(),json)else null
    val catalog=CatalogService(VpnGateSource { vpnGateCsv() },VpnGateCsvParser(),InMemoryCatalogCacheStore(),300.seconds,86400.seconds)
    catalog.refresh()
    val db=OperationsDatabase("jdbc:sqlite::memory:",ByteArray(32){1})
    val ops=OperationsService(db,f.runtime.panel,MessagingAdapter { _,_->SendOutcome.ACCEPTED },now={f.now},validationOnly=true,
        deliveryMode=DeliveryMode.PAUSED,subscriptions=SubscriptionSource { f.service.notificationSubscriptionTotals() })
    val config=AppConfig("https://example.test/",refreshInterval=300.seconds,fetchTimeout=5.seconds,cachePath=Path.of("unused-fixture-cache"),maxStaleAge=86400.seconds,
        rateLimitRequests=10_000,rateLimitWindow=60.seconds,corsAllowedHosts=listOf("*"))
    embeddedServer(Netty,host="127.0.0.1",port=18086) {
        configureApplication(catalog,config,premium=f.runtime,operations=ops,freemium=fm,freeXray=fx)
        intercept(ApplicationCallPipeline.Setup) { call.response.header("X-SPD-Validation-Only","true") }
    }.start(wait=true)
}
