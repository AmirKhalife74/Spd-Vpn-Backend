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
import kotlinx.coroutines.runBlocking
import java.nio.file.Path
import kotlin.time.Duration.Companion.seconds

/** Test classpath only, loopback only, temporary stores, fake VPN/provider, sender paused. */
fun main()=runBlocking<Unit> {
    val f=PremiumFixture()
    f.runtime=PremiumRuntime.open(PremiumConfig(databasePath=f.directory.resolve("accounts.sqlite"),adminOrigin="http://127.0.0.1:18086",insecureLocalCookies=true),f.pg,PasswordHasher(8192,1)) { f.now }
    f.service.security.bootstrap("local-qa","local-only-validation-password")
    f.create("qa-member");f.service.synchronizePending()
    val catalog=CatalogService(VpnGateSource { vpnGateCsv() },VpnGateCsvParser(),InMemoryCatalogCacheStore(),300.seconds,86400.seconds)
    catalog.refresh()
    val db=OperationsDatabase("jdbc:sqlite::memory:",ByteArray(32){1})
    val ops=OperationsService(db,f.runtime.panel,MessagingAdapter { _,_->SendOutcome.ACCEPTED },now={f.now},validationOnly=true,
        deliveryMode=DeliveryMode.PAUSED,subscriptions=SubscriptionSource { f.service.notificationSubscriptionTotals() })
    val config=AppConfig("https://example.test/",refreshInterval=300.seconds,fetchTimeout=5.seconds,cachePath=Path.of("unused-fixture-cache"),maxStaleAge=86400.seconds,
        rateLimitRequests=10_000,rateLimitWindow=60.seconds,corsAllowedHosts=listOf("*"))
    embeddedServer(Netty,host="127.0.0.1",port=18086) {
        configureApplication(catalog,config,premium=f.runtime,operations=ops)
        intercept(ApplicationCallPipeline.Setup) { call.response.header("X-SPD-Validation-Only","true") }
    }.start(wait=true)
}
