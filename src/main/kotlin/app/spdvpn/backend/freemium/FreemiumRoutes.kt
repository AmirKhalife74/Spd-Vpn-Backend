package app.spdvpn.backend.freemium

import app.spdvpn.backend.model.*
import app.spdvpn.backend.operations.OperationsService
import app.spdvpn.backend.operations.pushPeer
import io.ktor.server.routing.*
import io.ktor.server.application.*
import io.ktor.server.request.*
import io.ktor.server.response.*
import io.ktor.http.*
import io.ktor.server.plugins.origin
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import io.ktor.utils.io.readAvailable
import kotlinx.serialization.json.Json

@kotlinx.serialization.Serializable private data class EnrollmentAcceptance(val accepted: Boolean = false)

private fun ssvErrorStatus(error: Exception): Pair<Int,String> = when(error) {
    is FreemiumProblem -> error.status to error.code
    is app.spdvpn.backend.premium.PremiumProblem -> error.status to error.code
    else -> 500 to "SSV_ERROR"
}

private suspend inline fun <reified T> ApplicationCall.freemiumBody(json: Json): T = withTimeout(3000) {
    if(request.contentType().withoutParameters()!=ContentType.Application.Json)fmFail(400,"REQUEST_INVALID")
    val channel=receiveChannel();val buffer=ByteArray(4097);var size=0
    while(size<buffer.size){val count=channel.readAvailable(buffer,size,buffer.size-size);if(count<0)break;size+=count}
    if(size>4096)fmFail(413,"REQUEST_TOO_LARGE")
    try { json.decodeFromString<T>(buffer.decodeToString(0,size)) }
    catch(cancel:kotlinx.coroutines.CancellationException){throw cancel}
    catch(_:Exception){fmFail(400,"REQUEST_INVALID")}
}

fun Route.freemiumRoutes(runtime: FreemiumRuntime?, operations: OperationsService?, json: Json, trustedProxyPeers:Set<String> = emptySet()) {
    route("/v2/freemium") {
        intercept(ApplicationCallPipeline.Call) { call.response.header(HttpHeaders.CacheControl,"no-store") }
        fun ApplicationCall.peer()=pushPeer(request.origin.remoteHost,request.headers["X-SPD-Client-IP"],trustedProxyPeers)
        suspend fun ApplicationCall.owner(): String {
            val id=request.headers["X-Installation-Id"]?.takeIf { it.matches(Regex("[A-Za-z0-9_-]{1,128}")) } ?: fmFail(401,"INSTALLATION_REQUIRED")
            withContext(Dispatchers.IO) { (operations ?: fmFail(503,"INSTALLATION_UNAVAILABLE")).installations.verify(id,request.headers["X-Installation-Key"]) }
            return id
        }
        fun active()=runtime ?: fmFail(503,"FREEMIUM_DISABLED")
        post("/installation") {
            val rt=active()
            if(!rt.service.store.settings().enabled || !rt.service.featureAvailability())fmFail(503,"FREEMIUM_DISABLED")
            if(!call.freemiumBody<EnrollmentAcceptance>(json).accepted)fmFail(400,"OFFER_ACCEPTANCE_REQUIRED")
            val op=operations ?: fmFail(503,"INSTALLATION_UNAVAILABLE")
            call.respond(ApiResponse(data=withContext(Dispatchers.IO){
                op.enroll(call.peer()).also { op.installations.activateForFreemium(it.installationId,it.credential) }
            }))
        }
        get("/settings") { call.respond(ApiResponse(data=runtime?.service?.store?.settings()?.copy(eligibleServers=emptyList()) ?: FreemiumSettings())) }
        post("/sessions") {
            val owner=call.owner()
            val request=call.freemiumBody<FreemiumStart>(json)
            call.respond(ApiResponse(data=withContext(Dispatchers.IO){active().service.start(owner,request,call.peer())}))
        }
        get("/sessions/{id}") { val owner=call.owner();call.respond(ApiResponse(data=withContext(Dispatchers.IO){active().service.status(call.parameters["id"].orEmpty(),owner)})) }
        get("/sessions/{id}/profile") { val owner=call.owner();call.respond(ApiResponse(data=withContext(Dispatchers.IO){active().service.profile(call.parameters["id"].orEmpty(),owner)})) }
        post("/sessions/{id}/offer") { val owner=call.owner()
            val offer=withContext(Dispatchers.IO){active().service.offer(call.parameters["id"].orEmpty(),owner)}
            call.application.environment.log.info("Freemium SSV offer issued ref={}",hash(offer.customData).take(12))
            call.respond(ApiResponse(data=offer)) }
        delete("/sessions/{id}") { val owner=call.owner();withContext(Dispatchers.IO){active().service.stop(call.parameters["id"].orEmpty(),owner)};call.respond(ApiResponse(data=mapOf("stopped" to true))) }
        get("/ssv") {
            withContext(Dispatchers.IO) {
                call.application.environment.log.info("Freemium SSV callback received")
                val rt=active()
                val reward=try {rt.ssv.verifyOrSetup(call.request.queryString())}
                    catch(cancel:kotlinx.coroutines.CancellationException){throw cancel}
                    catch(error:SsvMalformed){rt.service.operationalEvent("SSV_INVALID")
                        call.application.environment.log.warn("Freemium SSV verification rejected status=400 code=SSV_INVALID reason={} unverifiedOfferRef={}",error.reason,error.unverifiedOfferRef ?: "absent")
                        fmFail(400,"SSV_INVALID")}
                    catch(error:Exception){rt.service.operationalEvent("SSV_INVALID")
                        val (status,code)=ssvErrorStatus(error)
                        call.application.environment.log.warn("Freemium SSV verification rejected status={} code={}",status,code)
                        throw error}
                if(reward==null){rt.service.operationalEvent("SSV_SETUP");call.application.environment.log.info("Freemium SSV console setup verified; no quota granted")}
                else {
                    val ref=hash(reward.customData).take(12)
                    rt.service.operationalEvent("SSV_VALID")
                    call.application.environment.log.info("Freemium SSV signature verified ref={}",ref)
                    try {rt.service.reward(reward)}catch(cancel:kotlinx.coroutines.CancellationException){throw cancel}
                    catch(error:Exception){rt.service.operationalEvent("SSV_APPLY_FAILED")
                        val (status,code)=ssvErrorStatus(error)
                        call.application.environment.log.warn("Freemium SSV reward not applied ref={} status={} code={}",ref,status,code)
                        throw error}
                    call.application.environment.log.info("Freemium SSV reward applied ref={}",ref)
                }


            }
            call.respondText("ok")
        }
    }
}
