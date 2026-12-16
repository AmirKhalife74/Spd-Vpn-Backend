package app.spdvpn.backend.operations

import app.spdvpn.backend.panel.PushPublicationOrder
import app.spdvpn.backend.panel.PanelService
import kotlinx.coroutines.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.util.UUID

class OperationsService(
    private val db: OperationsDatabase,
    private val panel: PanelService,
    private val provider: MessagingAdapter? = null,
    private val accounts: AccountAudienceResolver = AccountAudienceResolver {
        if (it != null) throw OperationException(503,"ACCOUNT_VERIFICATION_UNAVAILABLE")
        VerifiedAudience()
    },
    private val analytics: AnalyticsAdapter? = null,
    private val json: Json = Json { ignoreUnknownKeys = true; explicitNulls = false },
    private val now: () -> Long = System::currentTimeMillis,
    private val validationOnly: Boolean = false,
    private val presenceTtlMillis: Long = 150_000,
    private val onClose: () -> Unit = {},
    private val subscriptions: SubscriptionSource? = null,
    private val deliveryMode: DeliveryMode = DeliveryMode.PAUSED,
) : AutoCloseable {
    override fun close() { (provider as? AutoCloseable)?.close();(analytics as? AutoCloseable)?.close();onClose() }
    val installations=ServerInstallations(db,now)
    fun enroll(peer: String): IssuedInstallation { limitPeer(peer);return installations.enroll(peer) }
    fun rotate(request: InstallationRotation,key: String?,peer: String): IssuedInstallation { limitPeer(peer);return installations.rotate(request,key,peer) }
    private val worker = Mutex()
    private val publishing = Mutex()
    private val reporting = Mutex()
    private fun fail(status: Int, code: String): Nothing = throw OperationException(status,code)
    private fun credential(value: String?) = value?.takeIf { it.matches(Regex("[A-Za-z0-9_-]{43}")) }
        ?: fail(401,"INSTALLATION_CREDENTIAL_REQUIRED")
    private fun owner(request: RegistrationRequest, key: String?) : String {
        credential(key)
        if (!request.installationId.matches(Regex("[a-fA-F0-9-]{36}")) ||
            !runCatching { UUID.fromString(request.installationId).toString().equals(request.installationId,true) }.getOrDefault(false) ||
            request.platform !in setOf("ANDROID_DIRECT","ANDROID_PLAY") || request.appVersionCode < 1 ||
            !request.appVersionName.matches(Regex("[A-Za-z0-9.+_-]{1,64}")) ||
            !request.token.matches(Regex("[A-Za-z0-9_:.-]{20,4096}"))) fail(400,"INVALID_REGISTRATION")
        return db.hash(request.installationId+"|"+request.platform)
    }
    suspend fun register(request: RegistrationRequest, key: String?, replacement: String?, authorization: String?, peer: String) {
        limitPeer(peer)
        val id = owner(request,key)
        if(replacement!=null) fail(400,"SERVER_ROTATION_REQUIRED")
        installations.verify(request.installationId,key)
        val audience = if(!request.notificationsAllowed) VerifiedAudience() else try { accounts.resolve(authorization) }
            catch(_:TimeoutCancellationException) { currentCoroutineContext().ensureActive(); fail(503,"ACCOUNT_VERIFICATION_UNAVAILABLE") }
            catch(cancel:CancellationException) { throw cancel }
            catch(error:OperationException) { throw error }
            catch(_:Exception) { fail(503,"ACCOUNT_VERIFICATION_UNAVAILABLE") }
        val time = now()
        if (audience.tier == Audience.ALL || audience.validUntil <= time) fail(401,"SESSION_INVALID")
        db.transaction {
            with(installations) { verifyInside(request.installationId,key) }
            exec("UPDATE installation_credentials SET updated=?,activated=1 WHERE installation_hash=?",time,hash(request.installationId))
            if(!request.notificationsAllowed) {
                exec("UPDATE registrations SET enabled=0,marketing=0,token_cipher=NULL,token_hash=NULL,subject_hash=NULL,subject_cipher=NULL,tier='FREE',updated=? WHERE installation_hash=?",time,hash(request.installationId))
                return@transaction
            }
            val existing = query("SELECT credential_hash FROM registrations WHERE installation_hash=? LIMIT 1",hash(request.installationId)) { it.getString(1) }.singleOrNull()
            if (existing != null && !OperationsDatabase.equal(existing,hash(key!!))) fail(403,"INSTALLATION_NOT_OWNED")
            rate("registration:"+hash(peer),30,60_000,time)
            if (existing == null) {
                rate("enrollment:"+hash(peer),10,3_600_000,time)
                rate("enrollment:global",1000,3_600_000,time)
                if (query("SELECT count(*) FROM registrations") { it.getInt(1) }.single() >= 10_000) fail(429,"REGISTRATION_CAPACITY")
            }
            val duplicate = query("SELECT id,installation_hash FROM registrations WHERE token_hash=?",hash(request.token)) { it.getString(1) to it.getString(2) }.singleOrNull()
            var movedAlias: String?=null
            if (duplicate != null && duplicate.first != id) {
                if(duplicate.second!=hash(request.installationId)) fail(409,"REGISTRATION_ALREADY_OWNED")
                movedAlias=query("SELECT test_alias FROM registrations WHERE id=?",duplicate.first) { it.getString(1) }.singleOrNull()
                exec("UPDATE registrations SET enabled=0,token_cipher=NULL,token_hash=NULL,test_alias=NULL WHERE id=?",duplicate.first)
            }
            if(replacement!=null) exec("UPDATE registrations SET credential_hash=? WHERE installation_hash=?",hash(replacement),hash(request.installationId))
            val alias = request.testEnrollmentCode?.let { code ->
                val expires = query("SELECT expires FROM pairing WHERE code_hash=?",hash(code)) { it.getLong(1) }.singleOrNull()
                if (expires == null || expires <= time) fail(403,"TEST_ENROLLMENT_INVALID")
                exec("DELETE FROM pairing WHERE code_hash=?",hash(code))
                UUID.randomUUID().toString()
            }
            exec("""INSERT INTO registrations(id,installation_hash,platform,credential_hash,token_cipher,token_hash,version,version_code,tier,subject_hash,entitlement_until,enabled,marketing,test_alias,updated,subject_cipher)
                VALUES(?,?,?,?,?,?,?,?,?,?,?,?,?,?,?,?) ON CONFLICT(id) DO UPDATE SET
                credential_hash=excluded.credential_hash,token_cipher=excluded.token_cipher,token_hash=excluded.token_hash,
                version=excluded.version,version_code=excluded.version_code,tier=excluded.tier,subject_hash=excluded.subject_hash,subject_cipher=excluded.subject_cipher,entitlement_until=excluded.entitlement_until,
                enabled=excluded.enabled,marketing=excluded.marketing,test_alias=coalesce(excluded.test_alias,registrations.test_alias),updated=excluded.updated""",
                id,hash(request.installationId),request.platform,hash(replacement ?: key!!),
                if(request.notificationsAllowed) seal(request.token) else null,
                if(request.notificationsAllowed) hash(request.token) else null,
                request.appVersionName,request.appVersionCode,audience.tier.name,audience.subject?.let(::hash),audience.validUntil,
                request.notificationsAllowed,request.marketingAllowed && request.notificationsAllowed,alias ?: movedAlias,time,audience.subject?.let(::seal))
        }
    }
    fun revoke(request: RegistrationRequest, key: String?, peer: String = "local") {
        limitPeer(peer)
        val id = owner(request,key)
        db.transaction {
            with(installations) { verifyInside(request.installationId,key) }
            exec("UPDATE registrations SET enabled=0,marketing=0,token_cipher=NULL,token_hash=NULL,subject_hash=NULL,subject_cipher=NULL,tier='FREE',updated=? WHERE installation_hash=?",now(),hash(request.installationId))
        }
    }
    private fun limitPeer(peer: String) = db.transaction {
        rate("requests:global",5000,60_000,now())
        rate("requests:"+hash(peer),60,60_000,now())
    }
    suspend fun bootstrapContext(authorization: String?, installationId: String?, key: String?, platform: String): Pair<String,Boolean> {
        val audience=try { accounts.resolve(authorization) }
            catch(_:TimeoutCancellationException) { currentCoroutineContext().ensureActive();VerifiedAudience() }
            catch(cancel:CancellationException) { throw cancel }
            catch(_:Exception) { VerifiedAudience() }
        val tier=if(audience.tier==Audience.PREMIUM && audience.validUntil>now()) "PREMIUM" else "FREE"
        val marketing=if(installationId==null || key==null || key.length!=43) false else db.transaction {
            query("SELECT credential_hash,marketing,enabled,subject_hash FROM registrations WHERE id=?",hash(installationId+"|"+platform)) {
                OperationsDatabase.equal(it.getString(1),hash(key)) && it.getBoolean(2) && it.getBoolean(3) &&
                    (it.getString(4)==null || audience.subject?.let(::hash)==it.getString(4))
            }.singleOrNull() ?: false
        }
        return tier to marketing
    }
    fun recordHeartbeat(request: app.spdvpn.backend.panel.ClientHeartbeatRequest) = db.transaction {
        exec("DELETE FROM presence_sessions WHERE seen<=?",now()-presenceTtlMillis)
        if(query("SELECT count(*) FROM presence_sessions") { it.getInt(1) }.single()>=10_000 &&
            query("SELECT session_hash FROM presence_sessions WHERE session_hash=?",hash(request.sessionId)) { it.getString(1) }.isEmpty()) return@transaction
        val version=request.appVersionName.takeIf { it.matches(Regex("[0-9][A-Za-z0-9.+_-]{0,63}")) } ?: "UNKNOWN"
        exec("INSERT INTO presence_sessions VALUES(?,?,?,?,?) ON CONFLICT(session_hash) DO UPDATE SET installation_hash=excluded.installation_hash,platform=excluded.platform,version=excluded.version,seen=excluded.seen",
            hash(request.sessionId),hash(request.installationId),request.platform.name,version,now())
    }
    fun recordDisconnect(session: String) = db.transaction { exec("DELETE FROM presence_sessions WHERE session_hash=?",hash(session)) }
    fun pair(actor: String): PairingCode = db.transaction {
        rate("admin:"+hash(actor),20,60_000,now())
        val code = OperationsDatabase.randomKey()
        val expires = now()+600_000
        exec("INSERT INTO pairing VALUES(?,?)",hash(code),expires)
        exec("INSERT INTO audit(actor_hash,operation,at) VALUES(?,'PAIR_TEST_DEVICE',?)",hash(actor),now())
        PairingCode(code,expires)
    }
    fun testDevices(): List<TestDevice> = db.transaction {
        query("SELECT test_alias FROM registrations WHERE test_alias IS NOT NULL AND enabled=1 AND updated>? ORDER BY updated DESC LIMIT 100",now()-90*DAY) { TestDevice(it.getString(1)) }
    }
    suspend fun save(id: String?, draft: NotificationDraft, actor: String): NotificationView {
        validate(draft)
        val normalized = draft.copy(
            title = app.spdvpn.backend.panel.AnnouncementLocalization.legacy(draft.title, draft.localizedTitles),
            message = app.spdvpn.backend.panel.AnnouncementLocalization.legacy(draft.message, draft.localizedMessages),
            localizedTitles = app.spdvpn.backend.panel.AnnouncementLocalization.normalize(draft.localizedTitles),
            localizedMessages = app.spdvpn.backend.panel.AnnouncementLocalization.normalize(draft.localizedMessages))
        if (draft.announcementId != null && panel.announcementForDelivery(draft.announcementId) == null &&
            (id==null || db.transaction { query("SELECT draft FROM notifications WHERE id=?",id) { json.decodeFromString<NotificationDraft>(it.getString(1)).announcementId }.singleOrNull() } != draft.announcementId)) fail(400,"ANNOUNCEMENT_NOT_FOUND")
        val key = id ?: UUID.randomUUID().toString()
        return db.transaction {
            val old = query("SELECT created,locked FROM notifications WHERE id=?",key) { it.getLong(1) to it.getBoolean(2) }.singleOrNull()
            if (id != null && old == null) fail(404,"NOTIFICATION_NOT_FOUND")
            if (old?.second == true) fail(409,"NOTIFICATION_ALREADY_QUEUED")
            if (old == null && query("SELECT count(*) FROM notifications") { it.getInt(1) }.single() >= 1000) fail(429,"DRAFT_CAPACITY")
            val effective = normalized.copy(announcementId = draft.announcementId ?: key)
            if(query("SELECT id,draft FROM notifications WHERE id!=?",key) {
                json.decodeFromString<NotificationDraft>(it.getString(2)).announcementId
            }.any { it==effective.announcementId }) fail(409,"ANNOUNCEMENT_ALREADY_LINKED")
            exec("INSERT INTO notifications(id,draft,created,updated) VALUES(?,?,?,?) ON CONFLICT(id) DO UPDATE SET draft=excluded.draft,updated=excluded.updated",
                key,json.encodeToString(effective),old?.first ?: now(),now())
            exec("INSERT INTO audit(actor_hash,operation,at) VALUES(?,'SAVE_DRAFT',?)",hash(actor),now())
            NotificationView(key,effective,old?.first ?: now(),now())
        }
    }
    fun notifications(): List<NotificationView> = db.transaction {
        query("SELECT * FROM notifications ORDER BY updated DESC LIMIT 100") { NotificationView(it.getString("id"),json.decodeFromString(it.getString("draft")),it.getLong("created"),it.getLong("updated")) }
    }
    suspend fun enqueue(id: String, request: SendRequest, actor: String): JobView {
        if(request.testDevice==null && deliveryMode!=DeliveryMode.ALL) fail(409,"BULK_DELIVERY_DISABLED")
        if (!request.operationKey.matches(Regex("[A-Za-z0-9_-]{16,128}"))) fail(400,"OPERATION_KEY_REQUIRED")
        if (request.testDevice == null && !request.confirmBulk) fail(400,"BULK_CONFIRMATION_REQUIRED")
        val draft = db.transaction { query("SELECT draft FROM notifications WHERE id=?",id) { json.decodeFromString<NotificationDraft>(it.getString(1)) }.singleOrNull() }
            ?: fail(404,"NOTIFICATION_NOT_FOUND")
        val existingAnnouncement = draft.announcementId?.let { panel.announcementForDelivery(it) }
        if(existingAnnouncement!=null && (!existingAnnouncement.enabled || existingAnnouncement.startsAtEpochMillis>now() ||
            existingAnnouncement.endsAtEpochMillis?.let { it<=now() }==true)) fail(400,"ANNOUNCEMENT_NOT_ACTIVE")
        if(existingAnnouncement!=null && (draft.title!=existingAnnouncement.title || draft.message!=existingAnnouncement.message ||
            draft.localizedTitles!=existingAnnouncement.localizedTitles || draft.localizedMessages!=existingAnnouncement.localizedMessages)) fail(409,"ANNOUNCEMENT_CONTENT_CHANGED")
        if(existingAnnouncement!=null && draft.kind==NotificationKind.PREMIUM_PROMOTION && !existingAnnouncement.marketing) fail(400,"MARKETING_REQUIRES_NEW_NOTICE")
        if(existingAnnouncement?.marketing==true && draft.kind!=NotificationKind.PREMIUM_PROMOTION) fail(400,"MARKETING_CLASSIFICATION_REQUIRED")
        val publicationVersion=existingAnnouncement?.version ?: 1
        val candidates=db.transaction {
            query("SELECT id,test_alias,tier,entitlement_until,platform,marketing,version_code,subject_hash,subject_cipher FROM registrations WHERE enabled=1 AND updated>?",now()-90*DAY) {
                TargetEligibility(it.getString(1),it.getString(2),it.getString(3),it.getLong(4),it.getString(5),it.getBoolean(6),it.getInt(7),it.getString(8)) to it.getString(9)
            }
        }
        val verifiedTargets=try { withTimeout(10_000) {
            candidates.mapNotNull { (candidate,subject) ->
                if(subject==null) candidate else try {
                    val audience=accounts.current(db.open(subject))
                    candidate.copy(tier=audience.tier.name,entitlementUntil=audience.validUntil)
                } catch(cancel:CancellationException) { throw cancel }
                  catch(error:OperationException) { if(error.status in setOf(401,403)) null else throw error }
            }
        } } catch(_:TimeoutCancellationException) { currentCoroutineContext().ensureActive();fail(503,"ACCOUNT_VERIFICATION_UNAVAILABLE") }
          catch(cancel:CancellationException) { throw cancel }
          catch(_:Exception) { fail(503,"ACCOUNT_VERIFICATION_UNAVAILABLE") }
        val jobId = db.transaction {
            val fingerprint = hash(id+"|"+(request.testDevice ?: "BULK"))
            query("SELECT id,request_hash FROM jobs WHERE operation_key=?",request.operationKey) { it.getString(1) to it.getString(2) }.singleOrNull()?.let {
                if (it.second != fingerprint) fail(409,"OPERATION_KEY_REUSED")
                return@transaction it.first
            }
            if(request.testDevice==null && query("SELECT id FROM jobs WHERE notification_id=? AND test=0",id) { it.getString(1) }.isNotEmpty()) fail(409,"NOTIFICATION_ALREADY_QUEUED")
            rate("admin-send:"+hash(actor),10,60_000,now())
            if (query("SELECT count(*) FROM jobs") { it.getInt(1) }.single() >= 1000) fail(429,"JOB_CAPACITY")
            val targets = verifiedTargets.filter { eligible(it,draft,existingAnnouncement) && (request.testDevice == null || it.alias == request.testDevice) }
            if(query("SELECT count(*) FROM targets WHERE state IN ('PENDING','SENDING','WAITING_PROVIDER')") { it.getInt(1) }.single()+targets.size>100_000) fail(429,"SEND_QUEUE_CAPACITY")
            if (request.testDevice != null && targets.size != 1) fail(400,"AUTHORIZED_TEST_DEVICE_REQUIRED")
            val job = UUID.randomUUID().toString()
            val payload = mapOf("route" to "announcement","announcementId" to draft.announcementId!!,
                "announcementVersion" to publicationVersion.toString(),"publicationId" to job,"notificationKind" to draft.kind.name) +
                app.spdvpn.backend.panel.AnnouncementLocalization.pushContent(draft.title, draft.message, draft.localizedTitles, draft.localizedMessages)
            exec("INSERT INTO jobs(id,notification_id,operation_key,request_hash,payload,test,created) VALUES(?,?,?,?,?,?,?)",job,id,request.operationKey,fingerprint,json.encodeToString(payload),request.testDevice != null,now())
            targets.forEach { exec("INSERT INTO targets(job_id,registration_id,due,updated,subject_hash) VALUES(?,?,?,?,?)",job,it.id,now(),now(),it.subjectHash) }
            if (request.testDevice == null) exec("UPDATE notifications SET locked=1 WHERE id=?",id)
            exec("INSERT INTO audit(actor_hash,operation,job_id,at) VALUES(?,?,?,?)",hash(actor),if(request.testDevice==null) "BULK_SEND" else "TEST_SEND",job,now())
            job
        }
        return history().first { it.id == jobId }
    }
    suspend fun deleteAnnouncement(id: String) = publishing.withLock {
        panel.deleteAnnouncement(id)
        db.transaction {
            val linked=query("SELECT id,draft FROM notifications") { it.getString(1) to json.decodeFromString<NotificationDraft>(it.getString(2)).announcementId }.filter { it.second==id }
            linked.forEach { (notification,_) ->
                exec("UPDATE targets SET state='SKIPPED',error='ANNOUNCEMENT_REMOVED',updated=? WHERE job_id IN (SELECT id FROM jobs WHERE notification_id=?) AND state IN ('PENDING','WAITING_PROVIDER')",now(),notification)
                exec("UPDATE jobs SET published=1 WHERE notification_id=?",notification)
            }
        }
    }
    fun retry(id: String, actor: String) = db.transaction {
        if (query("SELECT id FROM jobs WHERE id=?",id) { it.getString(1) }.isEmpty()) fail(404,"JOB_NOT_FOUND")
        rate("admin-send:"+hash(actor),10,60_000,now())
        val created=query("SELECT created FROM jobs WHERE id=?",id) { it.getLong(1) }.single()
        if(created<now()-7*DAY) fail(409,"JOB_EXPIRED")
        // One explicit operator retry cycle, same publication ID, at most ten reserved sends per target.
        val changed=exec("UPDATE targets SET state='PENDING',due=?,error=NULL,budget=min(10,attempts+5),retried=1 WHERE job_id=? AND state='FAILED' AND retried=0 AND error IN ('FCM_TRANSIENT','FCM_CONFIGURATION')",now(),id)
        if(changed==0) fail(409,"NO_RETRYABLE_TARGETS")
        exec("INSERT INTO audit(actor_hash,operation,job_id,at) VALUES(?,'RETRY',?,?)",hash(actor),id,now())
    }
    fun history(): List<JobView> = db.transaction {
        query("""SELECT j.*,count(t.registration_id) n,coalesce(sum(t.state='ACCEPTED'),0) ok,
            coalesce(sum(t.state='FAILED'),0) bad,coalesce(sum(t.state='SKIPPED'),0) skip,
            coalesce(sum(t.state IN ('PENDING','SENDING','WAITING_PROVIDER')),0) pending,
            coalesce(sum(t.attempts),0) attempts,max(t.updated) updated,min(CASE WHEN t.state IN ('PENDING','WAITING_PROVIDER','SENDING') THEN max(t.due,t.lease) END) due,
            max(t.error) error FROM jobs j LEFT JOIN targets t ON t.job_id=j.id GROUP BY j.id ORDER BY j.created DESC LIMIT 1000""") {
            JobView(it.getString("id"),it.getString("notification_id"),when {
                it.getInt("pending")>0 -> if(provider==null) "WAITING_PROVIDER" else "QUEUED"
                it.getInt("bad")>0 -> if(it.getInt("ok")>0) "PARTIAL" else "FAILED"
                it.getInt("n")==0 -> "NO_ELIGIBLE_TARGETS"
                it.getInt("ok")==0 -> "SKIPPED"
                else -> "PROVIDER_ACCEPTED"
            },it.getInt("n"),it.getInt("ok"),it.getInt("bad"),it.getInt("skip"),it.getInt("attempts"),it.getLong("created"),it.getLong("updated").takeIf { x->x>0 } ?: it.getLong("created"),it.getLong("due").takeIf { x->x>0 },it.getBoolean("test"),it.getString("error"))
        }
    }
    suspend fun processBatch(limit: Int = 20): Int = worker.withLock {
        if(deliveryMode==DeliveryMode.PAUSED) return@withLock 0
        require(limit in 1..20)
        // Enforce the lifetime before any replay/publication, including the first tick after restart.
        db.transaction { expireJobs() }
        // Publish polling content independently of Firebase availability, including zero-recipient jobs.
        val publications = if(deliveryMode==DeliveryMode.TEST_ONLY) emptyList() else db.transaction { query("SELECT j.payload,n.draft,j.created,j.rowid FROM jobs j JOIN notifications n ON n.id=j.notification_id WHERE j.test=0 AND j.published=0 ORDER BY j.created,j.rowid LIMIT 1000") {
            Triple(json.decodeFromString<Map<String,String>>(it.getString(1)),json.decodeFromString<NotificationDraft>(it.getString(2)),PushPublicationOrder(it.getLong(3),it.getLong(4)))
        } }
        publications.forEach { (payload,draft,pushOrder) -> publishing.withLock publishLock@ {
            val pending=db.transaction { query("SELECT published FROM jobs WHERE id=?",payload.getValue("publicationId")) { it.getBoolean(1) }.singleOrNull()==false }
            if(!pending) return@publishLock
            panel.publishNotification(payload.getValue("announcementId"),draft.title,draft.message,payload.getValue("publicationId"),payload.getValue("announcementVersion").toInt(),draft.audience.name,draft.kind==NotificationKind.PREMIUM_PROMOTION,draft.platforms.map(app.spdvpn.backend.panel.ClientPlatform::valueOf), pushOrder, draft.localizedTitles, draft.localizedMessages)
            db.transaction { exec("UPDATE jobs SET published=1 WHERE id=?",payload.getValue("publicationId")) }
        } }

        var processed=0
        repeat(limit) {
            val work = db.transaction {
                val row=query("""SELECT t.job_id,t.registration_id,t.attempts,j.payload,j.notification_id,t.budget,j.test,t.subject_hash FROM targets t JOIN jobs j ON j.id=t.job_id
                    WHERE (?=0 OR j.test=1) AND ((t.state IN ('PENDING','WAITING_PROVIDER') AND t.due<=?) OR (t.state='SENDING' AND t.lease<=?)) ORDER BY t.due LIMIT 1""",if(deliveryMode==DeliveryMode.TEST_ONLY) 1 else 0,now(),now()) {
                    Work(it.getString(1),it.getString(2),it.getInt(3),json.decodeFromString(it.getString(4)),it.getString(5),it.getInt(6),it.getBoolean(7),it.getString(8))
                }.singleOrNull() ?: return@transaction null
                exec("UPDATE targets SET state='SENDING',lease=? WHERE job_id=? AND registration_id=?",now()+60_000,row.job,row.registration)
                row
            } ?: return@repeat
            val registration = db.transaction { query("SELECT * FROM registrations WHERE id=?",work.registration) {
                LiveRegistration(TargetEligibility(it.getString("id"),it.getString("test_alias"),it.getString("tier"),it.getLong("entitlement_until"),it.getString("platform"),it.getBoolean("marketing"),it.getInt("version_code"),it.getString("subject_hash")),it.getString("token_cipher"),it.getString("token_hash"),it.getBoolean("enabled"),it.getLong("updated"),it.getString("subject_cipher"))
            }.singleOrNull() }
            val draft = db.transaction { query("SELECT draft FROM notifications WHERE id=?",work.notification) { json.decodeFromString<NotificationDraft>(it.getString(1)) }.single() }
            val currentAnnouncement = if (work.test) null else panel.announcementForDelivery(work.payload.getValue("announcementId"))
            if(!work.test && (currentAnnouncement==null || !currentAnnouncement.enabled || currentAnnouncement.publicationId!=work.job ||
                currentAnnouncement.version.toString()!=work.payload["announcementVersion"])) {
                finish(work,"SKIPPED","ANNOUNCEMENT_CHANGED",0,now());return@repeat
            }
            if(registration!=null && registration.eligibility.subjectHash!=work.subjectHash) {
                finish(work,"SKIPPED","ACCOUNT_CONTEXT_CHANGED",0,now());return@repeat
            }
            val freshAudience=if(registration?.subject!=null) try { accounts.current(db.open(registration.subject)) }
                catch(cancel:CancellationException) { throw cancel }
                catch(error:OperationException) {
                    if(error.status in setOf(401,403)) finish(work,"SKIPPED","ACCOUNT_SESSION_REVOKED",0,now())
                    else finish(work,"WAITING_PROVIDER","ACCOUNT_VERIFICATION_UNAVAILABLE",0,now()+60_000)
                    return@repeat
                }
                catch(_:Exception) { finish(work,"WAITING_PROVIDER","ACCOUNT_VERIFICATION_UNAVAILABLE",0,now()+60_000);return@repeat }
                else null
            val currentEligibility=registration?.eligibility?.let { item -> freshAudience?.let { item.copy(tier=it.tier.name,entitlementUntil=it.validUntil) } ?: item }
            val valid = registration != null && registration.enabled && registration.updated>now()-90*DAY && registration.cipher!=null && eligible(currentEligibility!!,draft,currentAnnouncement)
            if (!valid) { finish(work,"SKIPPED","OPTED_OUT_OR_INELIGIBLE",0,now()); return@repeat }
            if (provider == null) { finish(work,"WAITING_PROVIDER","PROVIDER_UNAVAILABLE",0,now()+60_000); return@repeat }
            if(work.attempts>=work.budget) { finish(work,"FAILED","FCM_TRANSIENT",0,now());return@repeat }
            // Reserve before network IO: a restart may replay, but cannot reset the retry budget.
            db.transaction { exec("UPDATE targets SET attempts=attempts+1,updated=? WHERE job_id=? AND registration_id=?",now(),work.job,work.registration) }
            val outcome = try { withTimeout(10_000) { provider.send(db.open(registration!!.cipher!!),work.payload) } }
                catch (_: TimeoutCancellationException) { currentCoroutineContext().ensureActive(); SendOutcome.RETRYABLE }
                catch (cancel: CancellationException) { throw cancel }
                catch (_: Exception) { SendOutcome.RETRYABLE }
            val attempts=work.attempts+1
            when(outcome) {
                SendOutcome.ACCEPTED -> finish(work,"ACCEPTED",null,0,now())
                SendOutcome.UNREGISTERED, SendOutcome.INVALID_REGISTRATION -> {
                    db.transaction { exec("UPDATE registrations SET enabled=0,token_cipher=NULL,token_hash=NULL WHERE id=? AND token_hash=?",work.registration,registration!!.hash) }
                    finish(work,"FAILED",if(outcome==SendOutcome.UNREGISTERED) "FCM_UNREGISTERED" else "FCM_INVALID_REGISTRATION",0,now())
                }
                SendOutcome.RETRYABLE -> finish(work,if(attempts>=work.budget) "FAILED" else "PENDING","FCM_TRANSIENT",0,now()+maxOf(60_000L shl (attempts-1),provider.retryAfterMillis.coerceIn(0,86_400_000)))
                SendOutcome.CONFIGURATION -> finish(work,"FAILED","FCM_CONFIGURATION",0,now())
                SendOutcome.INVALID_PAYLOAD -> finish(work,"FAILED","FCM_INVALID_PAYLOAD",0,now())
            }
            processed++
        }
        processed
    }
    private fun finish(w: Work,state: String,error: String?,increment: Int,due: Long) = db.transaction {
        exec("UPDATE targets SET state=?,error=?,attempts=attempts+?,due=?,lease=0,updated=? WHERE job_id=? AND registration_id=?",state,error,increment,due,now(),w.job,w.registration)
        val attempted=query("SELECT attempts FROM targets WHERE job_id=? AND registration_id=?",w.job,w.registration) { it.getInt(1) }.single()
        if(attempted>w.attempts) exec("INSERT OR IGNORE INTO send_attempts VALUES(?,?,?,?,?)",w.job,w.registration,attempted,error ?: "PROVIDER_ACCEPTED",now())
    }
    suspend fun dashboard(days: Int): OperationalDashboard {
        if(days !in setOf(1,7,30)) fail(400,"INVALID_REPORT_WINDOW")
        val snapshot = analyticsSnapshot(days)
        val totals=try { subscriptions?.totals() } catch(cancel:CancellationException) { throw cancel } catch(_:Exception) { null }
        return db.transaction {
            val start=now()-days*DAY
            fun count(sql: String,vararg args: Any?)=query(sql,*args) { it.getLong(1) }.single()
            OperationalDashboard(now(),days,start,count("SELECT count(DISTINCT installation_hash) FROM registrations"),
                count("SELECT count(*) FROM registrations WHERE enabled=1 AND token_cipher IS NOT NULL AND updated>?",now()-90*DAY),
                count("SELECT count(*) FROM presence_sessions WHERE seen>?",now()-presenceTtlMillis),presenceTtlMillis/1000,
                count("SELECT count(*) FROM targets WHERE state='ACCEPTED' AND updated>=?",start),
                count("SELECT count(*) FROM targets WHERE state='FAILED' AND updated>=?",start),
                query("SELECT version,count(DISTINCT installation_hash) n FROM registrations WHERE updated>=? GROUP BY version ORDER BY n DESC LIMIT 30",start) { it.getString(1) to it.getLong(2) }.toMap(),
                activeSubscriptions=totals?.active,expiredSubscriptions=totals?.expired,subscriptionStatus=if(totals==null) "UNAVAILABLE_ACCOUNT_SOURCE" else "AUTHORITATIVE_ACCOUNT_DATABASE",analytics=snapshot,validationOnly=validationOnly,deliveryMode=deliveryMode.name,recentErrors=query("SELECT outcome,max(at) time FROM send_attempts WHERE outcome!='PROVIDER_ACCEPTED' AND at>=? GROUP BY outcome ORDER BY time DESC LIMIT 20",start) { OperationalError(it.getString(1),it.getLong(2)) })
        }
    }
    private suspend fun analyticsSnapshot(days: Int): AnalyticsSnapshot = reporting.withLock {
        if(analytics==null) return@withLock AnalyticsSnapshot("UNAVAILABLE",reason="GA4_NOT_CONFIGURED")
        val source=db.hash(analytics.sourceKey)
        val cached=db.transaction { query("SELECT snapshot,updated FROM analytics_cache WHERE source_key=? AND days=?",source,days) { json.decodeFromString<AnalyticsSnapshot>(it.getString(1)) to it.getLong(2) }.singleOrNull() }
        if(cached!=null && now()-cached.second<900_000) return@withLock cached.first
        if(analytics!=null) try {
            val fresh=withTimeout(5_000) { analytics.fetch(days) }.copy(status="FRESH",updatedAt=now())
            db.transaction { exec("INSERT INTO analytics_cache VALUES(?,?,?,?) ON CONFLICT(source_key,days) DO UPDATE SET snapshot=excluded.snapshot,updated=excluded.updated",source,days,json.encodeToString(fresh),now()) }
            return@withLock fresh
        } catch (_: TimeoutCancellationException) { currentCoroutineContext().ensureActive() }
          catch(cancel: CancellationException) { throw cancel }
          catch(_:Exception) { /* Preserve the previous timestamp; never fabricate zero metrics. */ }
        cached?.first?.copy(status="STALE",reason="GA4_UNAVAILABLE") ?: AnalyticsSnapshot("UNAVAILABLE",reason="GA4_NOT_CONFIGURED_OR_UNAVAILABLE")
    }
    fun prune() = db.transaction {
        exec("UPDATE installation_credentials SET previous_hash=NULL,rotation_cipher=NULL WHERE rotation_until<=?",now())
        exec("DELETE FROM installation_credentials WHERE updated<? OR (activated=0 AND updated<?)",now()-180*DAY,now()-900_000)
        exec("DELETE FROM presence_sessions WHERE seen<=?",now()-presenceTtlMillis)
        exec("DELETE FROM limits WHERE expires<?",now());exec("DELETE FROM pairing WHERE expires<?",now())
        exec("UPDATE registrations SET token_cipher=NULL,token_hash=NULL,enabled=0 WHERE updated<?",now()-90*DAY)
        exec("DELETE FROM registrations WHERE updated<?",now()-180*DAY)
        expireJobs()
        exec("DELETE FROM jobs WHERE created<? AND id NOT IN (SELECT job_id FROM targets WHERE state IN ('PENDING','SENDING','WAITING_PROVIDER') OR updated>=?)",now()-30*DAY,now()-30*DAY)
        exec("DELETE FROM notifications WHERE updated<? AND id NOT IN (SELECT notification_id FROM jobs)",now()-30*DAY)
        exec("DELETE FROM audit WHERE at<?",now()-180*DAY)
        exec("DELETE FROM analytics_cache WHERE updated<?",now()-30*DAY)
    }
    private fun OperationsDatabase.expireJobs() {
        exec("UPDATE targets SET state='SKIPPED',error='JOB_EXPIRED',updated=? WHERE job_id IN (SELECT id FROM jobs WHERE created<?) AND state IN ('PENDING','SENDING','WAITING_PROVIDER')",now(),now()-7*DAY)
        exec("UPDATE jobs SET published=1 WHERE created<? AND published=0",now()-7*DAY)
    }
    private fun OperationsDatabase.rate(bucket: String,max: Int,window: Long,time: Long) {
        exec("DELETE FROM limits WHERE expires<?",time)
        if(query("SELECT count(*) FROM limits") { it.getInt(1) }.single()>=10_000) fail(429,"RATE_CAPACITY")
        val value=query("SELECT count,expires FROM limits WHERE bucket=?",bucket) { it.getInt(1) to it.getLong(2) }.singleOrNull()
        val count=if(value==null || value.second<=time) 0 else value.first
        if(count>=max) fail(429,"OPERATION_RATE_LIMITED")
        exec("INSERT INTO limits VALUES(?,?,?) ON CONFLICT(bucket) DO UPDATE SET count=excluded.count,expires=excluded.expires",bucket,count+1,if(count==0) time+window else value!!.second)
    }
    private fun validate(d: NotificationDraft) {
        if(!app.spdvpn.backend.panel.AnnouncementLocalization.valid(d.title,d.localizedTitles,80) ||
            !app.spdvpn.backend.panel.AnnouncementLocalization.valid(d.message,d.localizedMessages,2000) ||
            (listOf(d.title,d.message) + d.localizedTitles.values + d.localizedMessages.values).filter { it.isNotBlank() }.any { s->s.any { it.isISOControl() && it!='\n' || it in '\u202a'..'\u202e' || it in '\u2066'..'\u2069' } || Regex("(?i)([a-z][a-z0-9+.-]*://|javascript:|intent:|www\\.)").containsMatchIn(s) } ||
            d.platforms.isEmpty() || d.platforms.distinct().size!=d.platforms.size || d.platforms.any { it !in setOf("ANDROID_DIRECT","ANDROID_PLAY") }) fail(400,"INVALID_NOTIFICATION")
    }
    private fun eligible(t: TargetEligibility,d: NotificationDraft,content:app.spdvpn.backend.panel.ManagedAnnouncement?=null): Boolean = t.platform in d.platforms &&
        (content==null || (content.enabled && content.startsAtEpochMillis<=now() && (content.endsAtEpochMillis==null || content.endsAtEpochMillis>now()) &&
            (content.platforms.isEmpty() || content.platforms.any { it.name==t.platform }) &&
            (content.minimumVersionCode==null || t.versionCode>=content.minimumVersionCode) &&
            (content.maximumVersionCode==null || t.versionCode<=content.maximumVersionCode) &&
            (content.notificationAudience=="ALL" || t.tier==content.notificationAudience && (t.tier!="PREMIUM" || t.entitlementUntil>now())) &&
            (!content.marketing || t.marketing))) &&
        (t.tier!="PREMIUM" || t.entitlementUntil>now() || d.audience==Audience.ALL) && (d.audience==Audience.ALL || t.tier==d.audience.name) &&
        (d.kind!=NotificationKind.PREMIUM_PROMOTION || t.marketing)
    private data class TargetEligibility(val id: String,val alias: String?,val tier: String,val entitlementUntil: Long,val platform: String,val marketing: Boolean,val versionCode: Int,val subjectHash:String?=null)
    private class LiveRegistration(val eligibility: TargetEligibility,val cipher: String?,val hash: String?,val enabled: Boolean,val updated: Long,val subject: String?)
    private data class Work(val job: String,val registration: String,val attempts: Int,val payload: Map<String,String>,val notification: String,val budget: Int,val test: Boolean,val subjectHash:String?)
    companion object { private const val DAY=86_400_000L }
}
