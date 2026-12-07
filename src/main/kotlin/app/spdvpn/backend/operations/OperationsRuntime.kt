package app.spdvpn.backend.operations

import app.spdvpn.backend.panel.PanelService
import io.ktor.client.HttpClient
import kotlinx.coroutines.*
import kotlinx.serialization.json.Json
import java.nio.file.Path
import java.util.Base64

object OperationsRuntime {
    fun create(panel: PanelService, client: HttpClient, scope: CoroutineScope, environment: Map<String,String> = System.getenv(), presenceTtlMillis: Long = 150_000, authoritativeAccounts: AccountAudienceResolver? = null, subscriptions: SubscriptionSource? = null): Pair<OperationsService,OperationsDatabase>? {
        if(environment["PUSH_ENABLED"] != "true") return null
        val deliveryMode=DeliveryMode.valueOf(environment["PUSH_DELIVERY_MODE"] ?: "PAUSED")
        val key=try { Base64.getDecoder().decode(environment["PUSH_STORAGE_KEY"] ?: "") } catch(_:Exception) { throw IllegalArgumentException("PUSH_STORAGE_KEY_INVALID") }
        require(key.size==32) { "PUSH_STORAGE_KEY_REQUIRED" }
        val db=OperationsDatabase.persistent(Path.of(environment["PUSH_DATABASE_PATH"] ?: "data/push/operations.sqlite"),key)
        val operationsClient=client.config { followRedirects=false }
        val json=Json { ignoreUnknownKeys=true;explicitNulls=false }
        val provider=environment["FIREBASE_PROJECT_ID"]?.takeIf { it.isNotBlank() }?.let { runCatching { HttpV1Messaging(operationsClient,it) }.getOrNull() }
        val accounts=authoritativeAccounts ?: environment["PUSH_ACCOUNT_ME_URL"]?.takeIf { it.isNotBlank() }?.let { runCatching { AccountIntrospection(operationsClient,it,json) }.getOrNull() }
            ?: AccountAudienceResolver { if(it!=null) throw OperationException(503,"ACCOUNT_VERIFICATION_UNAVAILABLE");VerifiedAudience() }
        val analytics=environment["GA4_PROPERTY_ID"]?.takeIf { it.isNotBlank() }?.let { runCatching { Ga4Reporting(operationsClient,it,environment["GA4_TIME_ZONE"] ?: "UTC",stream=requireNotNull(environment["GA4_STREAM_ID"]) { "GA4_STREAM_ID_REQUIRED" }) }.getOrNull() }
        val service=OperationsService(db,panel,provider,accounts,analytics,json,presenceTtlMillis=presenceTtlMillis,onClose={operationsClient.close()},subscriptions=subscriptions,
            deliveryMode=deliveryMode)
        scope.launch {
            var ticks=0
            while(isActive) {
                try { service.processBatch(); if(ticks++%3600==0) service.prune() }
                catch(cancel:CancellationException) { throw cancel }
                catch(_:Exception) { /* Retry next tick; never log SDK, SQL values or credential exceptions. */ }
                delay(1000)
            }
        }
        return service to db
    }
}
