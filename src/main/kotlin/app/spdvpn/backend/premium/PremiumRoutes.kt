package app.spdvpn.backend.premium

import app.spdvpn.backend.analytics.*

import app.spdvpn.backend.freexray.*
import app.spdvpn.backend.freemium.*
import app.spdvpn.backend.operations.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import app.spdvpn.backend.model.ApiResponse
import app.spdvpn.backend.service.CatalogService
import app.spdvpn.backend.service.RefreshResult
import io.ktor.http.*
import io.ktor.server.application.*
import io.ktor.server.plugins.origin
import io.ktor.server.request.*
import io.ktor.server.response.*
import io.ktor.server.routing.*
import io.ktor.utils.io.readAvailable
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.sync.Mutex
import kotlinx.serialization.json.Json
import kotlinx.serialization.SerializationException
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.decodeFromJsonElement
import app.spdvpn.backend.panel.*

fun Route.premiumRoutes(runtime: PremiumRuntime, catalog: CatalogService, json: Json, operations:OperationsService? = null, freeXray: FreeXrayRuntime? = null, freemium: FreemiumRuntime? = null) {
    val service = runtime.service
    val security = service.security
    val config = runtime.config
    freemium?.service?.featureAvailability = {runtime.panel.vpnFeatures().freemiumEnabled}
    runtime.analytics?.let { analytics ->
        analytics.freemium=freemium?.service?.store
        freemium?.service?.operationalObserver=analytics::event
        analytics.start()
    }
    val manualRefresh = Mutex()
    var lastManualAttempt = 0L
    fun ApplicationCall.originCheck() {
        if (request.headers[HttpHeaders.Origin] != config.adminOrigin ||
            request.headers["Sec-Fetch-Site"]?.let { it !in setOf("same-origin", "none") } == true)
            throw PremiumProblem(403, "ORIGIN_INVALID", "مبدأ درخواست معتبر نیست")
        if (config.insecureLocalCookies && request.origin.remoteHost !in setOf("127.0.0.1", "localhost", "::1", "0:0:0:0:0:0:0:1"))
            throw PremiumProblem(403, "LOCAL_ONLY", "HTTP مدیریتی فقط روی loopback مجاز است")
    }
    suspend fun ApplicationCall.admin(mutation: Boolean = false): AdminPrincipal {
        if (mutation) originCheck()
        return security.admin(request.cookies[ADMIN_COOKIE], request.headers["X-CSRF-Token"], mutation)
    }
    fun ApplicationCall.cookie(value: String, seconds: Long) {
        response.header(HttpHeaders.SetCookie, "$ADMIN_COOKIE=$value; Path=/admin; Max-Age=$seconds; HttpOnly; SameSite=Strict" +
            if (config.insecureLocalCookies) "" else "; Secure")
    }
    get(APK_DOWNLOAD_PATH) { call.downloadAndroidApk(runtime.apks, head = false) }
    head(APK_DOWNLOAD_PATH) { call.downloadAndroidApk(runtime.apks, head = true) }
    get("/admin") { call.respondAsset("index.html", ContentType.Text.Html) }
    get("/admin/") { call.respondAsset("index.html", ContentType.Text.Html) }
    get("/admin/app.js") { call.response.header(HttpHeaders.CacheControl, "no-cache"); call.respondAsset("app.js", ContentType.Application.JavaScript) }
    get("/admin/features.js") {call.respondAsset("features.js",ContentType.Application.JavaScript)}
    get("/admin/shell.js") {call.response.header(HttpHeaders.CacheControl,"no-cache");call.respondAsset("shell.js",ContentType.Application.JavaScript)}
    get("/admin/finance.js") {call.response.header(HttpHeaders.CacheControl,"no-cache");call.respondAsset("finance.js",ContentType.Application.JavaScript)}
    get("/admin/analytics.js") {call.response.header(HttpHeaders.CacheControl,"no-cache");call.respondAsset("analytics.js",ContentType.Application.JavaScript)}
    get("/admin/styles.css") { call.response.header(HttpHeaders.CacheControl, "no-cache"); call.respondAsset("styles.css", ContentType.Text.CSS) }
    fun analyticsService()=runtime.analytics?.service ?: throw PremiumProblem(503,"ANALYTICS_UNAVAILABLE","Analytics not configured")
    route("/admin/api") {
        get("/vpn-features") { call.admin();call.respond(ApiResponse(data=runtime.panel.vpnFeatures())) }
        put("/vpn-features") {
            val actor=call.admin(true).username
            val value=call.smallBody<app.spdvpn.backend.panel.VpnFeatureUpdate>(json)
            if(value.expectedRevision<0)throw PremiumProblem(400,"FEATURES_INVALID","Invalid feature revision")
            val saved=runtime.panel.updateVpnFeatures(value)
            service.database.tx {c->service.database.audit(c,actor,"VPN_FEATURES_CHANGED:free=${saved.freeEnabled}:freemium=${saved.freemiumEnabled}",System.currentTimeMillis())}
            call.respond(ApiResponse(data=saved))
        }

        post("/analytics/refresh") {
            val actor=call.admin(true).username
            val rt=runtime.analytics ?: throw PremiumProblem(503,"ANALYTICS_UNAVAILABLE","Analytics not configured")
            rt.refresh()
            service.database.tx {c->service.database.audit(c,actor,"ANALYTICS_REFRESH",System.currentTimeMillis())}
            call.respond(ApiResponse(data=mapOf("refreshed" to true)))
        }
        get("/analytics/report") {
            call.admin();val from=call.request.queryParameters["from"] ?: java.time.LocalDate.now(java.time.ZoneOffset.UTC).minusDays(6).toString()
            val to=call.request.queryParameters["to"] ?: java.time.LocalDate.now(java.time.ZoneOffset.UTC).toString()
            call.respond(ApiResponse(data=analyticsIO { analyticsService().report(from,to).let { report ->report.copy(integrations=report.integrations+mapOf(
                "sourceSnapshot" to if(runtime.analytics?.sourceError==true)"STALE_SOURCE_ERROR" else "CACHED_LOCAL_SOURCES",
                "callbackDrops" to (runtime.analytics?.dropped?.get() ?: 0).toString())) } }))
        }
        get("/analytics/breakdown") {
            call.admin();val p=call.request.queryParameters
            call.respond(ApiResponse(data=analyticsIO { analyticsService().page(p["from"].orEmpty(),p["to"].orEmpty(),p["dimension"] ?: "server",p["q"].orEmpty(),p["sort"] ?: "bytes",call.offset(),call.limit()) }))
        }
        get("/analytics/export") {
            val actor=call.admin().username;val p=call.request.queryParameters
            val report=analyticsIO {analyticsService().report(p["from"].orEmpty(),p["to"].orEmpty())}
            service.database.tx {c->service.database.audit(c,actor,"ANALYTICS_EXPORT",System.currentTimeMillis())}
            call.response.header(HttpHeaders.ContentDisposition,"attachment; filename=spd-analytics.csv")
            call.respondText(report.csv(),ContentType.Text.CSV)
        }
        get("/analytics/settings") {call.admin();call.respond(ApiResponse(data=analyticsIO {analyticsService().settings()}))}
        put("/analytics/settings") {
            val actor=call.admin(true).username;val value=call.analyticsBody<AnalyticsSettings>()
            val result=analyticsIO {analyticsService().saveSettings(value,actor)}
            service.database.tx {c->service.database.audit(c,actor,"ANALYTICS_SETTINGS",System.currentTimeMillis())}
            call.respond(ApiResponse(data=result))
        }
        post("/analytics/ledger") {
            val actor=call.admin(true).username;val value=call.analyticsBody<LedgerEntry>()
            val result=analyticsIO {analyticsService().ledger(value,actor)}
            service.database.tx {c->service.database.audit(c,actor,"ANALYTICS_MANUAL_LEDGER",System.currentTimeMillis())}
            call.respond(ApiResponse(data=result))
        }

        intercept(io.ktor.server.application.ApplicationCallPipeline.Call) { call.response.header(HttpHeaders.CacheControl, "no-store") }
        get("/freemium") {
            call.admin()
            call.respond(ApiResponse(data=operationsIO { freemium?.service?.admin() ?: FreemiumAdmin(emptyList(),0) }))
        }
        post("/freemium/cleanup") {
            call.admin(true)
            val rt=freemium ?: throw PremiumProblem(503,"FREEMIUM_NOT_CONFIGURED","Freemium is not configured")
            call.respond(ApiResponse(data=mapOf("cleaned" to withContext(Dispatchers.IO){rt.service.cleanup()})))
        }
        get("/freemium/settings") {
            call.admin()
            call.respond(ApiResponse(data=operationsIO { freemium?.service?.store?.settings() ?: FreemiumSettings() }))
        }
        put("/freemium/settings") {
            val actor=call.admin(true).username
            val settings=call.smallBody<FreemiumSettings>(json)
            val rt=freemium ?: throw PremiumProblem(503,"FREEMIUM_NOT_CONFIGURED","Freemium is not configured")
            val saved=try { withContext(Dispatchers.IO) { rt.saveSettings(settings,actor,System.currentTimeMillis()) } }
                catch(_:IllegalArgumentException){throw PremiumProblem(400,"FREEMIUM_SETTINGS_INVALID","Invalid Freemium settings")}
            call.respond(ApiResponse(data=saved))
        }
        get("/free-xray/pool") {
            call.admin()
            call.respond(ApiResponse(data=operationsIO { freeXray?.catalog?.poolStats(System.currentTimeMillis()) }))
        }
        get("/free-xray/client-health") {
            call.admin()
            val health=operationsIO { freeXray?.catalog?.clientHealthViews(System.currentTimeMillis()).orEmpty().take(100) }
            call.respond(ApiResponse(data=health))
        }
        get("/free-xray/sources") {
            call.admin()
            val counts = operationsIO { freeXray?.catalog?.sources(System.currentTimeMillis()).orEmpty() }
            call.respond(ApiResponse(data = FreeXraySourceList(freeXray != null, counts)))
        }
        if (freeXray != null) {
            get("/free-xray/settings") {
                call.admin()
                call.respond(ApiResponse(data = operationsIO { freeXray.catalog.settings() }))
            }
            put("/free-xray/settings") {
                val actor = call.admin(true).username
                val settings = call.smallBody<FreeXraySettings>(json)
                val saved = try {
                    operationsIO { freeXray.catalog.saveSettings(settings, actor, System.currentTimeMillis()) }
                } catch (_: IllegalArgumentException) {
                    throw PremiumProblem(400, "FREE_XRAY_SETTINGS_INVALID", "Invalid Free Xray limits or thresholds")
                }
                call.respond(ApiResponse(data = saved))
            }
            route("/free-xray/sources") {
                post {
                    val actor = call.admin(true).username
                    val draft = call.smallBody<FreeXraySourceDraft>(json)
                    val id = try {
                        freeXray.create(draft, actor)
                    } catch (_: IllegalArgumentException) {
                        throw PremiumProblem(400, "FREE_XRAY_SOURCE_INVALID", "Invalid Free Xray source")
                    } catch (_: java.net.URISyntaxException) {
                        throw PremiumProblem(400, "FREE_XRAY_SOURCE_INVALID", "Invalid Free Xray source")
                    }
                    call.respond(HttpStatusCode.Created, ApiResponse(data = FreeXraySourceCreated(id)))
                }
                post("/{id}/fetch") {
                    val actor = call.admin(true).username
                    val result = freeXray.fetchNow(call.parameters["id"].orEmpty(), actor)
                    if (result != "SCHEDULED") throw PremiumProblem(
                        if (result == "MISSING") 404 else if (result == "NOT_DUE" || result == "BUSY") 429 else 409,
                        "FREE_XRAY_FETCH_$result", "Fetch request is not currently eligible")
                    call.respond(HttpStatusCode.Accepted, ApiResponse(data = mapOf("scheduled" to true)))
                }
                post("/{id}/processing") {
                    val actor = call.admin(true).username
                    val flags = call.smallBody<FreeXrayProcessing>(json)
                    val changed = try {
                        operationsIO { freeXray.catalog.setProcessing(call.parameters["id"].orEmpty(),
                            flags.collectionEnabled, flags.probingEnabled, actor, System.currentTimeMillis()) }
                    } catch (_: IllegalArgumentException) {
                        throw PremiumProblem(409, "FREE_XRAY_PROCESSING_INVALID", "Source unavailable")
                    }
                    if (!changed) throw PremiumProblem(404, "FREE_XRAY_SOURCE_MISSING", "Free Xray source unavailable")
                    call.respond(ApiResponse(data = FreeXraySourceUpdated()))
                }
                post("/{id}/publication") {
                    val actor = call.admin(true).username
                    val enabled = call.smallBody<FreeXrayPublication>(json).enabled
                    val changed = try {
                        operationsIO { freeXray.catalog.setPublication(call.parameters["id"].orEmpty(), enabled, actor,
                            System.currentTimeMillis()) }
                    } catch (_: IllegalArgumentException) {
                        throw PremiumProblem(409, "FREE_XRAY_PUBLICATION_INVALID", "Approve the source before enabling publication")
                    }
                    if (!changed) throw PremiumProblem(404, "FREE_XRAY_SOURCE_MISSING", "Free Xray source unavailable")
                    call.respond(ApiResponse(data = FreeXraySourceUpdated()))
                }
                post("/{id}/state") {
                    val actor = call.admin(true).username
                    val id = call.parameters["id"].orEmpty()
                    val transition = call.smallBody<FreeXraySourceTransition>(json)
                    val changed = try {
                        operationsIO { freeXray.catalog.transition(id, transition.state, actor, System.currentTimeMillis()) }
                    } catch (_: IllegalArgumentException) {
                        throw PremiumProblem(409, "FREE_XRAY_STATE_INVALID", "Invalid Free Xray source transition")
                    }
                    if (!changed) throw PremiumProblem(404, "FREE_XRAY_SOURCE_MISSING", "Free Xray source unavailable")
                    call.respond(ApiResponse(data = FreeXraySourceUpdated()))
                }
            }
        }
        get("/notifications") { call.admin();call.respond(ApiResponse(data=operationsIO { requiredOperations(operations).notifications() })) }
        post("/notifications") { val admin=call.admin(true);val draft=call.smallBody<NotificationDraft>(json);call.respond(HttpStatusCode.Created,ApiResponse(data=operationsIO { requiredOperations(operations).save(null,draft,admin.username) })) }
        put("/notifications/{id}") { val admin=call.admin(true);val draft=call.smallBody<NotificationDraft>(json);call.respond(ApiResponse(data=operationsIO { requiredOperations(operations).save(call.contentId(),draft,admin.username) })) }
        post("/notifications/{id}/send") { val admin=call.admin(true);val body=call.smallBody<SendRequest>(json);call.respond(ApiResponse(data=operationsIO { requiredOperations(operations).enqueue(call.contentId(),body,admin.username) })) }
        get("/push/history") { call.admin();call.respond(ApiResponse(data=operationsIO { requiredOperations(operations).history() })) }
        get("/push/test-devices") { call.admin();call.respond(ApiResponse(data=operationsIO { requiredOperations(operations).testDevices() })) }
        post("/push/pair-test-device") { val admin=call.admin(true);call.respond(ApiResponse(data=operationsIO { requiredOperations(operations).pair(admin.username) })) }
        post("/push/jobs/{id}/retry") { val admin=call.admin(true);val body=call.smallBody<SendRequest>(json);if(!body.confirmBulk) throw OperationException(400,"RETRY_CONFIRMATION_REQUIRED");operationsIO { requiredOperations(operations).retry(call.contentId(),admin.username) };call.respond(ApiResponse(data=Accepted())) }
        get("/operations") { call.admin();val days=call.request.queryParameters["days"]?.toIntOrNull() ?: 7;call.respond(ApiResponse(data=operationsIO { requiredOperations(operations).dashboard(days) })) }
        post("/login") {
            call.originCheck()
            val session = security.loginAdmin(call.smallBody(json), call.request.origin.remoteHost)
            call.cookie(session.token, config.adminSessionMillis / 1000)
            call.respond(ApiResponse(data = session.data))
        }
        get("/session") {
            val admin = call.admin()
            call.respond(ApiResponse(data = AdminSessionData(admin.username, admin.csrf, admin.expiresAt)))
        }
        post("/logout") {
            val admin = call.admin(true)
            security.logoutAdmin(call.request.cookies[ADMIN_COOKIE], admin.username)
            call.cookie("", 0)
            call.respond(ApiResponse(data = mapOf("loggedOut" to true)))
        }
        get("/dashboard") {
            call.admin()
            call.respond(ApiResponse(data = DashboardData(service.dashboard(), runtime.panel.dashboard(), service.configured)))
        }
        get("/plans") { call.admin(); call.respond(ApiResponse(data = service.plans())) }
        post("/plans") {
            val admin = call.admin(true)
            call.respond(HttpStatusCode.Created, ApiResponse(data = service.createPlan(call.smallBody(json), admin.username)))
        }
        get("/premium-purchase") {
            call.admin()
            call.respond(ApiResponse(data = runtime.panel.premiumPurchaseSettings()))
        }
        put("/premium-purchase") {
            call.admin(true)
            call.respond(ApiResponse(data = runtime.panel.updatePremiumPurchaseSettings(call.smallBody(json))))
        }
        put("/plans/{id}") {
            val admin = call.admin(true)
            val document = call.smallBody<JsonObject>(json)
            val plan = try { json.decodeFromJsonElement<Plan>(document) }
                catch (_: SerializationException) { bad("بدنهٔ JSON معتبر نیست") }
            if (plan.id != call.parameters["id"]) bad("شناسهٔ پلن یکسان نیست")
            call.respond(ApiResponse(data = service.updatePlan(plan, admin.username, preserveAssignable = "isAssignable" !in document)))
        }
        get("/users") {
            call.admin()
            call.respond(ApiResponse(data = service.users(call.request.queryParameters["q"].orEmpty(), call.offset(), call.limit())))
        }
        post("/users") {
            val admin = call.admin(true)
            val user = service.create(call.smallBody(json), call.requestKey(), admin.username)
            call.respond(HttpStatusCode.Accepted, ApiResponse(data = user))
        }
        get("/users/{id}") { call.admin(); call.respond(ApiResponse(data = service.user(call.userId()))) }
        get("/users/{id}/operations") { call.admin(); call.respond(ApiResponse(data = service.operations(call.userId()))) }
        put("/users/{id}/connection-limit") {
            val admin = call.admin(true)
            val document = call.smallBody<JsonObject>(json)
            if ("maxConcurrentConnections" !in document) bad("سقف اتصال هم‌زمان را مشخص کنید")
            val request = try { json.decodeFromJsonElement<ChangeConnectionLimitRequest>(document) }
                catch (_: SerializationException) { bad("سقف اتصال هم‌زمان معتبر نیست") }
            call.respond(ApiResponse(data = service.changeConnectionLimit(call.userId(), request, admin.username)))
        }
        get("/users/{id}/login-devices") {
            call.admin()
            call.respond(ApiResponse(data = security.loginDevices(call.userId())))
        }
        put("/users/{id}/login-device-limit") {
            val admin = call.admin(true)
            val document = call.smallBody<JsonObject>(json)
            val value = document["maxActiveDevices"] ?: bad("سقف دستگاه را مشخص کنید")
            val limit = if (value == kotlinx.serialization.json.JsonNull) null else
                (value as? kotlinx.serialization.json.JsonPrimitive)?.takeUnless { it.isString }?.content?.toIntOrNull()
                    ?: bad("سقف دستگاه معتبر نیست")
            call.respond(ApiResponse(data = service.changeLoginDeviceLimit(call.userId(), limit, admin.username)))
        }
        delete("/users/{id}/login-devices/{sessionId}") {
            val admin = call.admin(true)
            val sessionId = call.parameters["sessionId"]?.takeIf { it.matches(Regex("[a-f0-9-]{36}")) }
                ?: bad("شناسه معتبر نیست")
            security.revokeLoginDevice(call.userId(), sessionId, admin.username)
            call.respond(ApiResponse(data = mapOf("revoked" to true)))
        }
        post("/users/{id}/subscription") {
            val admin = call.admin(true)
            call.respond(HttpStatusCode.Accepted, ApiResponse(data = service.change(call.userId(), call.smallBody(json), call.requestKey(), admin.username)))
        }
        post("/users/{id}/password") {
            val admin = call.admin(true)
            security.changePassword(call.userId(), call.smallBody<PasswordRequest>(json).password, admin.username)
            call.respond(ApiResponse(data = mapOf("changed" to true)))
        }
        post("/users/{id}/link") {
            val admin = call.admin(true)
            call.respond(HttpStatusCode.Accepted, ApiResponse(data = service.repairLink(call.userId(), call.smallBody(json), call.requestKey(), admin.username)))
        }
        post("/users/{id}/retry") {
            val admin = call.admin(true)
            call.respond(HttpStatusCode.Accepted, ApiResponse(data = service.retry(call.userId(), admin.username)))
        }
        post("/users/{id}/refresh") {
            val admin = call.admin(true)
            call.respond(ApiResponse(data = service.refreshUser(call.userId(), admin.username)))
        }
        get("/audit") { call.admin(); call.respond(ApiResponse(data = service.audit(call.offset(), call.limit()))) }
        get("/releases/android-apk") {
            call.admin()
            call.respond(ApiResponse(data = runtime.apks.state()))
        }
        post("/releases/android-apk") {
            val actor = call.admin(true).username
            call.respond(HttpStatusCode.Created, ApiResponse(data = runtime.apks.upload(
                call.receiveChannel(), call.request.header(HttpHeaders.ContentLength)?.toLongOrNull(), actor,
                call.request.contentType().withoutParameters() == apkContentType)))
        }
        post("/releases/android-apk/publish") {
            val actor = call.admin(true).username
            call.respond(ApiResponse(data = runtime.apks.publish(call.smallBody(json), actor)))
        }
        put("/releases/android-apk") {
            val actor = call.admin(true).username
            call.respond(ApiResponse(data = runtime.apks.settings(call.smallBody(json), actor)))
        }
        get("/releases") { call.admin(); call.respond(ApiResponse(data = runtime.panel.releases())) }
        post("/releases") { call.admin(true); call.respond(ApiResponse(data = runtime.panel.createRelease(call.smallBody(json)))) }
        put("/releases/{id}") { call.admin(true); call.respond(ApiResponse(data = runtime.panel.updateRelease(call.contentId(), call.smallBody(json)))) }
        delete("/releases/{id}") { call.admin(true); runtime.panel.deleteRelease(call.contentId()); call.respond(ApiResponse(data = mapOf("deleted" to true))) }
        get("/announcements") {
            call.admin()
            if ("offset" in call.request.queryParameters || "limit" in call.request.queryParameters) {
                call.respond(ApiResponse(data = runtime.panel.announcementHistory(call.offset(), call.limit())))
            } else {
                call.respond(ApiResponse(data = runtime.panel.announcements()))
            }
        }
        post("/announcements") { call.admin(true); call.respond(ApiResponse(data = runtime.panel.createAnnouncement(call.smallBody(json)))) }
        put("/announcements/{id}") { call.admin(true); call.respond(ApiResponse(data = runtime.panel.updateAnnouncement(call.contentId(), call.smallBody(json)))) }
        delete("/announcements/{id}") { call.admin(true); if(operations==null) runtime.panel.deleteAnnouncement(call.contentId()) else operationsIO { operations.deleteAnnouncement(call.contentId()) }; call.respond(ApiResponse(data = mapOf("deleted" to true))) }
        get("/recommendation") { call.admin(); call.respond(ApiResponse(data = runtime.panel.recommendation())) }
        put("/recommendation") { call.admin(true); call.respond(ApiResponse(data = runtime.panel.updateRecommendation(call.smallBody(json)))) }
        get("/free") { call.admin(); call.respond(ApiResponse(data = catalog.health())) }
        post("/free/refresh") {
            val admin = call.admin(true)
            if (!manualRefresh.tryLock()) conflict("بروزرسانی در حال اجراست")
            try {
                val now = System.currentTimeMillis()
                if (now - lastManualAttempt < 30_000) conflict("برای بروزرسانی بعدی ۳۰ ثانیه صبر کنید")
                lastManualAttempt = now
                service.database.tx { service.database.audit(it, admin.username, "FREE_REFRESH_REQUESTED", now) }
                when (catalog.refreshIfIdle()) {
                    null -> conflict("pipeline فعلی در حال بروزرسانی است")
                    is RefreshResult.Failure -> unavailable("FREE_REFRESH_FAILED")
                    is RefreshResult.Success -> call.respond(ApiResponse(data = catalog.health()))
                }
            } finally { manualRefresh.unlock() }
        }
    }
}

/** Public/client APIs share catalog CORS; admin routes keep their own exact Origin + cookie + CSRF checks. */
fun Route.premiumPublicRoutes(runtime: PremiumRuntime, json: Json, operations:OperationsService? = null, trustedPushProxyPeers:Set<String> = emptySet()) {
    val service = runtime.service
    val security = service.security
    suspend fun ApplicationCall.owner(): String {
        response.header(HttpHeaders.CacheControl, "no-store")
        return security.owner(request.headers[HttpHeaders.Authorization]?.takeIf { it.startsWith("Bearer ") }?.removePrefix("Bearer "))
    }
    fun ApplicationCall.pushRequestPeer()=pushPeer(request.origin.remoteHost,request.headers["X-SPD-Client-IP"],trustedPushProxyPeers)
    fun analyticsService()=runtime.analytics?.service ?: throw PremiumProblem(503,"ANALYTICS_UNAVAILABLE","Analytics not configured")
    get("/v2/analytics/status") { call.respond(ApiResponse(data=mapOf("available" to (runtime.analytics?.service?.settings()?.enabled==true)))) }
    post("/v2/analytics/installations") {
        val body=call.analyticsBody<Map<String,Boolean>>()
        if(body!=mapOf("accepted" to true))throw PremiumProblem(400,"ANALYTICS_CONSENT","Analytics consent required")
        val op=requiredOperations(operations)
        val peer=call.pushRequestPeer()
        val issued=analyticsIO { if(!analyticsService().settings().enabled)throw PremiumProblem(503,"ANALYTICS_DISABLED","Analytics is disabled");op.enroll(peer).also { op.installations.activateForFreemium(it.installationId,it.credential) } }
        call.respond(ApiResponse(data=issued))
    }
    post("/v2/analytics/events") {
        val body=call.analyticsBody<EventBatch>()
        val op=requiredOperations(operations)
        val id=call.request.headers["X-Installation-Id"] ?: throw PremiumProblem(401,"ANALYTICS_INSTALLATION","Installation required")
        analyticsIO {op.installations.verify(id,call.request.headers["X-Installation-Key"])}
        val auth=call.request.headers[HttpHeaders.Authorization]
        val subject=if(auth==null)null else runtime.service.notificationAudience(auth).subject
        call.respond(ApiResponse(data=analyticsIO { analyticsService().ingest(id,subject,body) }))
    }
    get("/v1/product") {
        call.response.header(HttpHeaders.CacheControl, "no-store")
        call.respond(ApiResponse(data = service.product()))
    }
    route("/v1/app") {
        get("/bootstrap") {
            val platform = ClientPlatform.entries.firstOrNull { it.name == call.request.queryParameters["platform"] } ?: bad("platform معتبر نیست")
            val version = call.request.queryParameters["versionCode"]?.toIntOrNull()?.takeIf { it > 0 } ?: bad("versionCode معتبر نیست")
            call.response.header(HttpHeaders.CacheControl, "no-store")
            val context=operations?.bootstrapContext(call.request.headers[HttpHeaders.Authorization],call.request.headers["X-Installation-Id"],call.request.headers["X-Installation-Key"],platform.name) ?: ("FREE" to false)
            call.respond(ApiResponse(data = runtime.panel.bootstrap(platform, version,
                context.first,context.second)))
        }
        post("/presence/heartbeat") { val body=call.smallBody<ClientHeartbeatRequest>(json);val result=runtime.panel.heartbeat(body);try { operationsIO { operations?.recordHeartbeat(body) } } catch(cancel:CancellationException) { throw cancel } catch(_:Exception) { };call.respond(ApiResponse(data=result)) }
        post("/presence/disconnect") { val body=call.smallBody<ClientDisconnectRequest>(json);val result=runtime.panel.disconnect(body);try { operationsIO { operations?.recordDisconnect(body.sessionId) } } catch(cancel:CancellationException) { throw cancel } catch(_:Exception) { };call.respond(ApiResponse(data=result)) }
        post("/installations/enroll") {
            val body=call.smallBody<EnrollmentConsent>(json)
            if(!body.notificationsAllowed) throw OperationException(400,"NOTIFICATION_CONSENT_REQUIRED")
            call.response.header(HttpHeaders.CacheControl,"no-store")
            call.respond(ApiResponse(data=operationsIO { requiredOperations(operations).enroll(call.pushRequestPeer()) }))
        }
        post("/installations/rotate") { val body=call.smallBody<InstallationRotation>(json);call.response.header(HttpHeaders.CacheControl,"no-store");call.respond(ApiResponse(data=operationsIO { requiredOperations(operations).rotate(body,call.request.headers["X-Installation-Key"],call.pushRequestPeer()) })) }
        post("/push-tokens/register") { val body=call.smallBody<RegistrationRequest>(json);operationsIO { requiredOperations(operations).register(body,call.request.headers["X-Installation-Key"],call.request.headers["X-New-Installation-Key"],call.request.headers[HttpHeaders.Authorization],call.pushRequestPeer()) };call.response.header(HttpHeaders.CacheControl,"no-store");call.respond(ApiResponse(data=Accepted())) }
        post("/push-tokens/delete") { val body=call.smallBody<RegistrationRequest>(json);operationsIO { requiredOperations(operations).revoke(body,call.request.headers["X-Installation-Key"],call.pushRequestPeer()) };call.respond(ApiResponse(data=Accepted())) }
    }
    route("/v1/account") {
        intercept(io.ktor.server.application.ApplicationCallPipeline.Call) { call.response.header(HttpHeaders.CacheControl, "no-store") }
        post("/login") { call.respond(ApiResponse(data = service.login(call.smallBody(json), call.request.origin.remoteHost))) }
        post("/refresh") {
            val request = call.smallBody<RefreshRequest>(json)
            call.respond(ApiResponse(data = service.refreshSession(request.refreshToken, request.installationCredential)))
        }
        post("/refresh/recoverable") {
            val request = call.smallBody<RefreshRequest>(json)
            val operation = request.refreshOperationId ?: bad("شناسهٔ عملیات تمدید لازم است")
            val credential = request.installationCredential ?: unauthorized()
            call.respond(ApiResponse(data = service.refreshSession(request.refreshToken, credential, operation)))
        }
        post("/logout") {
            val request = call.smallBody<RefreshRequest>(json)
            security.logoutUser(request.refreshToken, request.installationCredential, request.refreshOperationId)
            call.respond(ApiResponse(data = mapOf("loggedOut" to true)))
        }
        get("/me") {
            val owner = call.owner()
            val profile = service.me(owner)
            if (call.owner() != owner) unauthorized()
            call.respond(ApiResponse(data = profile))
        }
    }
    route("/v1/premium") {
        get("/servers") {
            val owner = call.owner()
            val servers = service.catalog(owner)
            if (call.owner() != owner) unauthorized()
            call.respond(ApiResponse(data = servers))
        }
        get("/servers/{id}/profile") {
            val owner = call.owner()
            val id = call.parameters["id"]?.takeIf { it.matches(Regex("[a-f0-9]{32}")) } ?: bad("شناسهٔ سرور معتبر نیست")
            val profile = service.xray(owner, id)
            if (call.owner() != owner) unauthorized()
            call.respond(ApiResponse(data = profile))
        }
    }
}

@kotlinx.serialization.Serializable
private data class DashboardData(val accounts: Map<String, Int>, val activity: AdminDashboardData, val premiumVpnConfigured: Boolean)

private const val ADMIN_COOKIE = "spd_admin_session"
private fun ApplicationCall.requestKey() = request.headers["Idempotency-Key"] ?: bad("Idempotency-Key لازم است")
private fun ApplicationCall.contentId() = parameters["id"]?.takeIf { it.matches(Regex("[A-Za-z0-9-]{8,64}")) } ?: bad("شناسه معتبر نیست")
private fun ApplicationCall.userId() = parameters["id"]?.takeIf { it.matches(Regex("[a-f0-9-]{36}")) } ?: bad("شناسه معتبر نیست")
private fun ApplicationCall.offset() = request.queryParameters["offset"]?.let { it.toIntOrNull()?.takeIf { n -> n >= 0 } ?: bad("offset معتبر نیست") } ?: 0
private fun ApplicationCall.limit() = request.queryParameters["limit"]?.let { it.toIntOrNull()?.takeIf { n -> n in 1..100 } ?: bad("limit معتبر نیست") } ?: 25
private suspend inline fun <reified T> ApplicationCall.smallBody(json: Json): T {
    if (request.contentType().withoutParameters() != ContentType.Application.Json) bad("Content-Type باید application/json باشد")
    val channel = receiveChannel(); val buffer = ByteArray(16_385); var count = 0
    while (count < buffer.size) {
        val read = channel.readAvailable(buffer, count, buffer.size - count)
        if (read == -1) break
        count += read
    }
    if (count > 16_384) bad("بدنهٔ درخواست بزرگ است")
    return try { json.decodeFromString<T>(buffer.decodeToString(0, count)) }
    catch (cancel: CancellationException) { throw cancel }
    catch (_: Exception) { bad("بدنهٔ JSON معتبر نیست") }
}
private suspend fun ApplicationCall.respondAsset(name: String, type: ContentType) {
    response.header(HttpHeaders.CacheControl, "no-store")
    response.header("Content-Security-Policy", "default-src 'self'; script-src 'self'; style-src 'self'; connect-src 'self'; img-src 'self'; frame-ancestors 'none'; base-uri 'none'; form-action 'self'")
    response.header("X-Frame-Options", "DENY")
    val bytes = PremiumRuntime::class.java.getResourceAsStream("/admin/$name")?.use { it.readBytes() } ?: missing()
    respondBytes(bytes, type)
}

@kotlinx.serialization.Serializable private data class EnrollmentConsent(val notificationsAllowed:Boolean=false)
private fun requiredOperations(operations:OperationsService?) = operations ?: throw OperationException(503,"PUSH_NOT_CONFIGURED")
private suspend fun <T> operationsIO(block:suspend ()->T):T = withContext(Dispatchers.IO) { block() }
