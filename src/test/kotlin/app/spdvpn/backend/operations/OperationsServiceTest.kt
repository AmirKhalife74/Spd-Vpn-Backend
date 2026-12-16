package app.spdvpn.backend.operations

import app.spdvpn.backend.panel.*
import kotlinx.coroutines.*
import kotlinx.serialization.json.Json
import java.nio.file.Files
import java.util.UUID
import kotlin.test.*
import org.junit.Rule
import org.junit.rules.TemporaryFolder

class OperationsServiceTest {
    @get:Rule val temp = TemporaryFolder()
    private val key=ByteArray(32) { (it+1).toByte() }
    private class Clock(var time: Long=1_800_000_000_000)
    private suspend fun panel(clock: Clock=Clock()) = testPanel(temp.newFile().toPath()) { clock.time }
    private lateinit var issuer:ServerInstallations
    private val issuedKeys=mutableMapOf<String,String>()
    private fun request(token: String="synthetic_registration_token_123456789",allowed: Boolean=true,marketing: Boolean=false,code: String?=null):RegistrationRequest {
        val issued=issuer.enroll("fixture-"+UUID.randomUUID())
        issuedKeys[issued.installationId]=issued.credential
        return RegistrationRequest(token,issued.installationId,"ANDROID_DIRECT",3,"1.0.1",allowed,marketing,code)
    }
    private fun OperationsService.registerOwned(req:RegistrationRequest,authorization:String?=null) = runBlocking {
        register(req,issuedKeys.getValue(req.installationId),null,authorization,"peer")
    }
    private fun operation(confirm: Boolean=true,test: String?=null)=SendRequest(UUID.randomUUID().toString(),confirm,test)
    private suspend fun service(db: OperationsDatabase,panel: PanelService?=null,provider: MessagingAdapter?=null,clock: Clock=Clock(),analytics: AnalyticsAdapter?=null):OperationsService {
        issuer=ServerInstallations(db) { clock.time }
        return OperationsService(db,panel ?: panel(clock),provider,object:AccountAudienceResolver {
            override suspend fun resolve(auth:String?) = when(auth) { null->VerifiedAudience();"Bearer premium"->VerifiedAudience(Audience.PREMIUM,"test-account",clock.time+900_000);else->throw OperationException(401,"SESSION_INVALID") }
            override suspend fun current(subject:String)=VerifiedAudience(Audience.PREMIUM,subject,1_800_000_900_000)
        },analytics,now={clock.time},deliveryMode=DeliveryMode.ALL)
    }

    @Test fun `localized publication preserves audience and all content through outbox and bootstrap`() = runBlocking {
        OperationsDatabase("jdbc:sqlite::memory:",key).use { db ->
            val panel=panel(); val payloads=mutableListOf<Map<String,String>>()
            val s=service(db,panel,MessagingAdapter { _,payload->payloads+=payload;SendOutcome.ACCEPTED })
            s.registerOwned(request())
            val premium=request(token="synthetic_localized_premium_token")
            s.registerOwned(premium,"Bearer premium")
            val draft=s.save(null,NotificationDraft(localizedTitles=mapOf("fa" to " عنوان ","en" to "English title"),
                localizedMessages=mapOf("fa" to "متن فارسی", "en" to "English body"), audience=Audience.PREMIUM),"admin")
            assertEquals("English title",draft.draft.title)
            assertEquals("عنوان",draft.draft.localizedTitles["fa"])
            val job=s.enqueue(draft.id,operation(),"admin")
            assertEquals(1,job.targets)
            s.processBatch()
            val payload=payloads.single()
            assertEquals("عنوان",payload["title_fa"])
            assertEquals("English body",payload["summary_en"])
            assertEquals("English title",payload["title"])
            assertTrue(panel.bootstrap(ClientPlatform.ANDROID_DIRECT,13).announcements.isEmpty())
            val published=panel.bootstrap(ClientPlatform.ANDROID_DIRECT,13,"PREMIUM").announcements.single()
            assertEquals(draft.draft.localizedMessages,published.localizedMessages)
            assertEquals(draft.draft.localizedTitles,published.localizedTitles)
            assertEquals(payload["announcementId"],published.id)
            assertEquals(payload["announcementVersion"],published.version.toString())
        }
    }
    @Test fun `whitespace-only translations are omitted rather than rejected`() = runBlocking {
        OperationsDatabase("jdbc:sqlite::memory:",key).use { db ->
            val s=service(db)
            val draft=s.save(null,NotificationDraft(title="Default",message="Body",
                localizedTitles=mapOf("en" to " ".repeat(200)),localizedMessages=mapOf("fa" to " \n\t")),"admin")
            assertTrue(draft.draft.localizedTitles.isEmpty())
            assertTrue(draft.draft.localizedMessages.isEmpty())
            assertEquals("Default",draft.draft.title)
        }
    }
    @Test fun `blank and hostile localized push drafts cannot bypass content validation`() = runBlocking {
        OperationsDatabase("jdbc:sqlite::memory:",key).use { db ->
            val s=service(db)
            for (draft in listOf(
                NotificationDraft(localizedTitles=mapOf("en" to " "),message="Body"),
                NotificationDraft(title="Title",localizedMessages=mapOf("fa" to " ")),
                NotificationDraft(title="Title",message="Body",localizedMessages=mapOf("fa" to "https://example.org")),
                NotificationDraft(title="Title",message="Body",localizedTitles=mapOf("fa" to "\u202eبد")),
                NotificationDraft(title="Title",message="Body",localizedTitles=mapOf("xx" to "Unknown")))) {
                assertEquals(400,assertFailsWith<OperationException> { s.save(null,draft,"admin") }.status)
            }
        }
    }

    @Test fun `linked Premium notice cannot broaden targeting through an All audience draft`() = runBlocking {
        OperationsDatabase("jdbc:sqlite::memory:",key).use { db ->
            val panel=panel();val sent=mutableListOf<String>();val s=service(db,panel,MessagingAdapter { token,_->sent+=token;SendOutcome.ACCEPTED })
            panel.publishNotification("restricted-notice","Members","Member message","original-publication",1,"PREMIUM",false,listOf(ClientPlatform.ANDROID_DIRECT),PushPublicationOrder(Clock().time,1))
            s.registerOwned(request(token="synthetic_free_registration_token"))
            val premium=request(token="synthetic_premium_registration_token")
            s.registerOwned(premium,"Bearer premium")
            val draft=s.save(null,NotificationDraft(announcementId="restricted-notice",title="Members",message="Member message",audience=Audience.ALL),"admin")
            val job=s.enqueue(draft.id,operation(),"admin")
            assertEquals(1,job.targets)
            s.processBatch();assertEquals(listOf(premium.token),sent)
        }
    }
    @Test fun `linked marketing notice cannot be reclassified as an operational push`() = runBlocking {
        OperationsDatabase("jdbc:sqlite::memory:",key).use { db ->
            val panel=panel();val s=service(db,panel)
            panel.publishNotification("marketing-notice","Offer","Optional message","original-publication",1,"ALL",true,listOf(ClientPlatform.ANDROID_DIRECT),PushPublicationOrder(Clock().time,1))
            val draft=s.save(null,NotificationDraft(announcementId="marketing-notice",title="Offer",message="Optional message",kind=NotificationKind.GENERAL),"admin")
            assertEquals(400,assertFailsWith<OperationException> { s.enqueue(draft.id,operation(),"admin") }.status)
            assertTrue(s.history().isEmpty())
        }
    }

    @Test fun `expired source notice is skipped even if it expires after enqueue`() = runBlocking {
        OperationsDatabase("jdbc:sqlite::memory:",key).use { db ->
            val clock=Clock();val panel=panel(clock);var sends=0
            val s=service(db,panel,MessagingAdapter { _,_->sends++;SendOutcome.ACCEPTED },clock)
            val notice=panel.createAnnouncement(AnnouncementDraft("Limited","Time limited",endsAtEpochMillis=clock.time+1_000))
            s.registerOwned(request())
            val draft=s.save(null,NotificationDraft(announcementId=notice.id,title=notice.title,message=notice.message),"admin")
            assertEquals(1,s.enqueue(draft.id,operation(),"admin").targets)
            clock.time+=2_000;s.processBatch();assertEquals(0,sends);assertEquals("SKIPPED",s.history().single().status)
        }
    }
    @Test fun `Premium verification lease expiry prevents queued member delivery`() = runBlocking {
        OperationsDatabase("jdbc:sqlite::memory:",key).use { db ->
            val clock=Clock();var sends=0;val s=service(db,provider=MessagingAdapter { _,_->sends++;SendOutcome.ACCEPTED },clock=clock)
            s.registerOwned(request(),"Bearer premium")
            val draft=s.save(null,NotificationDraft(title="Members",message="Member notice",audience=Audience.PREMIUM),"admin")
            assertEquals(1,s.enqueue(draft.id,operation(),"admin").targets)
            clock.time+=900_001;s.processBatch();assertEquals(0,sends);assertEquals("SKIPPED",s.history().single().status)
        }
    }

    @Test fun `expired jobs cannot publish or send before periodic maintenance runs`() = runBlocking {
        OperationsDatabase("jdbc:sqlite::memory:",key).use { db ->
            val clock=Clock();val panel=panel(clock);var sends=0
            val s=service(db,panel,MessagingAdapter { _,_->sends++;SendOutcome.ACCEPTED },clock)
            s.registerOwned(request())
            val draft=s.save(null,NotificationDraft(title="Stale job",message="Expired work"),"admin")
            s.enqueue(draft.id,operation(),"admin")
            clock.time+=7*86_400_000L+1
            s.processBatch() // Startup recovery before the hourly prune.
            assertEquals(0,sends);assertTrue(panel.announcements().isEmpty())
            assertEquals("SKIPPED",s.history().single().status);assertEquals("JOB_EXPIRED",s.history().single().lastError)
        }
    }

    @Test fun `ownership token refresh credential rotation revocation and encrypted storage`() = runBlocking {
        OperationsDatabase("jdbc:sqlite::memory:",key).use { db ->
            val s=service(db);val req=request();val owner=issuedKeys.getValue(req.installationId);val wrong=OperationsDatabase.randomKey()
            s.register(req,owner,null,null,"peer")
            val encrypted=db.transaction { query("SELECT token_cipher FROM registrations") { it.getString(1) }.single() }
            assertFalse(encrypted.contains(req.token));assertEquals(req.token,db.open(encrypted));assertFalse(req.toString().contains(req.token))
            assertEquals(403,assertFailsWith<OperationException> { s.register(req.copy(token="refreshed_synthetic_token_123456"),wrong,null,null,"peer") }.status)
            assertEquals(403,assertFailsWith<OperationException> { s.revoke(req,wrong) }.status)
            val next=s.rotate(InstallationRotation(req.installationId,UUID.randomUUID().toString()),owner,"peer").credential;s.register(req.copy(token="refreshed_synthetic_token_123456"),next,null,null,"peer")
            assertEquals(403,assertFailsWith<OperationException> { s.revoke(req,owner) }.status)
            s.revoke(req,next)
            assertEquals(0,s.dashboard(7).activeNotificationRegistrations)
            assertEquals(1,s.dashboard(7).registeredInstallations)
            assertEquals(null,db.transaction { query("SELECT token_cipher FROM registrations") { it.getString(1) }.single() })
            Unit
        }
    }
    @Test fun `anonymous enrollment is bounded and duplicate token cannot move installations`() = runBlocking {
        OperationsDatabase("jdbc:sqlite::memory:",key).use { db ->
            val s=service(db);val first=request();val secret=issuedKeys.getValue(first.installationId)
            s.register(first,secret,null,null,"peer")
            assertEquals(409,assertFailsWith<OperationException> { s.registerOwned(request(token=first.token)) }.status)
            repeat(9) { s.registerOwned(request(token="synthetic_unique_registration_token_$it")) }
            assertEquals(429,assertFailsWith<OperationException> { s.registerOwned(request(token="synthetic_unique_registration_token_extra")) }.status)
            Unit
        }
    }
    @Test fun `draft preview sends nothing bulk requires confirmation and operation is idempotent`() = runBlocking {
        OperationsDatabase("jdbc:sqlite::memory:",key).use { db ->
            var sends=0;val panel=panel();val s=service(db,panel,MessagingAdapter { _,payload->sends++;assertEquals("announcement",payload["route"]);SendOutcome.ACCEPTED })
            s.registerOwned(request())
            val draft=s.save(null,NotificationDraft(title="Safe notice",message="Plain message"),"admin")
            assertEquals(0,sends);assertTrue(panel.announcements().isEmpty())
            assertEquals(400,assertFailsWith<OperationException> { s.enqueue(draft.id,operation(false),"admin") }.status)
            val request=operation();val job=s.enqueue(draft.id,request,"admin");assertEquals(job.id,s.enqueue(draft.id,request,"admin").id)
            assertEquals(409,assertFailsWith<OperationException> { s.enqueue(draft.id,operation(),"admin") }.status)
            s.processBatch();s.processBatch();assertEquals(1,sends)
            val item=panel.announcements().single();assertEquals(draft.draft.announcementId,item.id);assertEquals(job.id,item.publicationId)
            val result=s.history().single();assertEquals("PROVIDER_ACCEPTED",result.status);assertFalse(result.deviceDeliveryVerified)
            Unit
        }
    }
    @Test fun `marketing opt out and notification revocation are rechecked after enqueue`() = runBlocking {
        OperationsDatabase("jdbc:sqlite::memory:",key).use { db ->
            var sends=0;val s=service(db,provider=MessagingAdapter { _,_->sends++;SendOutcome.ACCEPTED });val req=request(marketing=true);val owner=issuedKeys.getValue(req.installationId)
            s.register(req,owner,null,null,"peer")
            val draft=s.save(null,NotificationDraft(title="Offer",message="Optional offer",kind=NotificationKind.PREMIUM_PROMOTION),"admin")
            s.enqueue(draft.id,operation(),"admin")
            s.register(req.copy(marketingAllowed=false),owner,null,null,"peer")
            s.processBatch();assertEquals(0,sends);assertEquals("SKIPPED",s.history().single().status)
            val general=s.save(null,NotificationDraft(title="Service",message="General notice"),"admin")
            s.enqueue(general.id,operation(),"admin");s.register(req.copy(notificationsAllowed=false),owner,null,null,"peer")
            s.processBatch();assertEquals(0,sends);assertEquals(0,s.dashboard(7).activeNotificationRegistrations)
            Unit
        }
    }
    @Test fun `authorized test devices require one time pairing and do not publish polling content`() = runBlocking {
        OperationsDatabase("jdbc:sqlite::memory:",key).use { db ->
            val panel=panel();var sends=0;val s=service(db,panel,MessagingAdapter { _,_->sends++;SendOutcome.ACCEPTED });val code=s.pair("admin")
            val req=request(code=code.code);val owner=issuedKeys.getValue(req.installationId);s.register(req,owner,null,null,"peer")
            assertEquals(403,assertFailsWith<OperationException> { s.register(req,owner,null,null,"peer") }.status)
            val handle=s.testDevices().single().handle;assertFalse(handle.contains(req.installationId));assertFalse(handle.contains(req.token))
            val draft=s.save(null,NotificationDraft(title="Test",message="Single test device"),"admin")
            assertEquals(400,assertFailsWith<OperationException> { s.enqueue(draft.id,operation(false,"unapproved"),"admin") }.status)
            s.enqueue(draft.id,operation(false,handle),"admin");s.processBatch();assertEquals(1,sends);assertTrue(panel.announcements().isEmpty())
            Unit
        }
    }
    @Test fun `restart preserves progress and retries are bounded with stable publication`() = runBlocking {
        val file=Files.createTempFile("spd-operations-test-",".sqlite");val panel=panel();val clock=Clock();val publications=mutableSetOf<String>()
        try {
            var db=OperationsDatabase("jdbc:sqlite:$file",key)
            var s=service(db,panel,MessagingAdapter { _,payload->publications+=payload.getValue("publicationId");SendOutcome.RETRYABLE },clock)
            s.registerOwned(request());val draft=s.save(null,NotificationDraft(title="Retry",message="Transient simulation"),"admin");s.enqueue(draft.id,operation(),"admin")
            s.processBatch(1);assertEquals(1,s.history().single().attempts);db.close()
            db=OperationsDatabase("jdbc:sqlite:$file",key)
            s=service(db,panel,MessagingAdapter { _,payload->publications+=payload.getValue("publicationId");SendOutcome.RETRYABLE },clock)
            repeat(6) { clock.time+=1_000_000;s.processBatch(1) }
            assertEquals(5,s.history().single().attempts);assertEquals("FAILED",s.history().single().status);assertEquals(1,publications.size)
            assertTrue(s.dashboard(7).recentErrors.any { it.code=="FCM_TRANSIENT" });db.close()
        } finally { Files.deleteIfExists(file) }
        Unit
    }
    @Test fun `pushing existing content preserves version and targeting constraints`() = runBlocking {
        OperationsDatabase("jdbc:sqlite::memory:",key).use { db ->
            val panel=panel();var sends=0;val s=service(db,panel,MessagingAdapter { _,_->sends++;SendOutcome.ACCEPTED })
            val existing=panel.createAnnouncement(AnnouncementDraft("Existing","Body",minimumVersionCode=10,dismissible=false))
            s.registerOwned(request())
            val draft=s.save(null,NotificationDraft(announcementId=existing.id,title=existing.title,message=existing.message),"admin")
            val job=s.enqueue(draft.id,operation(),"admin");s.processBatch()
            assertEquals(0,job.targets);assertEquals(0,sends)
            val after=panel.announcements().single();assertEquals(existing.version,after.version);assertEquals(10,after.minimumVersionCode);assertFalse(after.dismissible)
            Unit
        }
    }

    @Test fun `linked polling announcements cannot be duplicated or resurrected after deletion`() = runBlocking {
        OperationsDatabase("jdbc:sqlite::memory:",key).use { db ->
            val panel=panel();var sends=0;val s=service(db,panel,MessagingAdapter { _,_->sends++;SendOutcome.ACCEPTED })
            val existing=panel.createAnnouncement(AnnouncementDraft("Existing","Existing body"))
            s.registerOwned(request())
            val draft=s.save(null,NotificationDraft(announcementId=existing.id,title="Existing",message="Existing body"),"admin")
            assertEquals(409,assertFailsWith<OperationException> { s.save(null,draft.draft,"admin") }.status)
            s.enqueue(draft.id,operation(),"admin")
            s.deleteAnnouncement(existing.id);s.processBatch()
            assertEquals(0,sends);assertTrue(panel.announcements().isEmpty());assertEquals("SKIPPED",s.history().single().status)
            Unit
        }
    }

    @Test fun `same timestamp jobs deliver oldest first and only the newest appears in bootstrap`() = runBlocking {
        OperationsDatabase("jdbc:sqlite::memory:",key).use { db ->
            val clock = Clock()
            val panel = panel(clock)
            val sent = mutableListOf<String>()
            val ops = service(db, panel, MessagingAdapter { _, payload ->
                sent += payload.getValue("publicationId")
                SendOutcome.ACCEPTED
            }, clock)
            ops.registerOwned(request())
            suspend fun queue(title: String): JobView {
                val draft = ops.save(null, NotificationDraft(title = title, message = "Message"), "admin")
                return ops.enqueue(draft.id, operation(), "admin")
            }
            val older = queue("Older")
            val newer = queue("Newer")
            assertEquals(2, ops.processBatch())
            assertEquals(listOf(older.id, newer.id), sent)
            assertTrue(ops.history().all { it.status == "PROVIDER_ACCEPTED" })
            val active = panel.bootstrap(ClientPlatform.ANDROID_DIRECT, 3).announcements.single()
            assertEquals(newer.id, active.publicationId)
            assertEquals(2, panel.announcements().size)

            clock.time++
            val queued = queue("Before deletion")
            ops.deleteAnnouncement(active.id)
            assertEquals(1, ops.processBatch())
            assertEquals(listOf(older.id, newer.id, queued.id), sent)
            assertTrue(panel.bootstrap(ClientPlatform.ANDROID_DIRECT, 3).announcements.isEmpty())
            assertEquals("PROVIDER_ACCEPTED", ops.history().single { it.id == queued.id }.status)
        }
    }

    @Test fun `superseded linked announcement keeps retry schedule and rechecks delivery eligibility`() = runBlocking {
        OperationsDatabase("jdbc:sqlite::memory:",key).use { db ->
            val clock = Clock()
            val panel = panel(clock)
            val sent = mutableListOf<Pair<String, String>>()
            var first = true
            val ops = service(db, panel, MessagingAdapter { token, payload ->
                sent += token to payload.getValue("publicationId")
                if (first) { first = false; SendOutcome.RETRYABLE } else SendOutcome.ACCEPTED
            }, clock)
            val registered = request(marketing = true)
            ops.registerOwned(registered, "Bearer premium")
            ops.registerOwned(request("synthetic_free_registration_token", marketing = true))
            panel.publishNotification("linked", "Members", "Offer", "original", 1,
                "PREMIUM", true, listOf(ClientPlatform.ANDROID_DIRECT), PushPublicationOrder(clock.time, 1))
            val draft = ops.save(null, NotificationDraft(title = "Members", message = "Offer",
                announcementId = "linked", kind = NotificationKind.PREMIUM_PROMOTION), "admin")
            val job = ops.enqueue(draft.id, operation(), "admin")
            assertEquals(1, job.targets)
            assertEquals(1, ops.processBatch())
            assertEquals(clock.time + 60_000, ops.history().single().nextAttemptAt)

            val replacement = panel.createAnnouncement(AnnouncementDraft("In-app only", "New message"))
            clock.time += 59_999
            assertEquals(0, ops.processBatch())
            clock.time++
            assertEquals(1, ops.processBatch())
            assertEquals(List(2) { registered.token to job.id }, sent)
            assertEquals(2, ops.history().single().attempts)
            assertEquals("PROVIDER_ACCEPTED", ops.history().single().status)
            assertEquals(replacement.id, panel.bootstrap(ClientPlatform.ANDROID_DIRECT, 3).announcements.single().id)
            assertFalse(panel.announcements().single { it.id == "linked" }.enabled)
        }
    }

    @Test fun `manual publish leaves older pending push eligible but explicit edits invalidate the linked version`() = runBlocking {
        OperationsDatabase("jdbc:sqlite::memory:",key).use { db ->
            val clock = Clock()
            val panel = panel(clock)
            val sent = mutableListOf<String>()
            val ops = service(db, panel, MessagingAdapter { _, payload ->
                sent += payload.getValue("publicationId")
                SendOutcome.ACCEPTED
            }, clock)
            ops.registerOwned(request())

            val source = panel.createAnnouncement(AnnouncementDraft("Original", "Body"))
            val linked = ops.save(null, NotificationDraft(title = source.title, message = source.message,
                announcementId = source.id), "admin")
            val invalidated = ops.enqueue(linked.id, operation(), "admin")
            val independent = ops.save(null, NotificationDraft(title = "Queued", message = "Body"), "admin")
            val deliverable = ops.enqueue(independent.id, operation(), "admin")
            panel.updateAnnouncement(source.id, AnnouncementDraft(source.title, "Edited body", enabled = false))
            clock.time++
            val active = panel.createAnnouncement(AnnouncementDraft("New in-app", "Body"))

            assertEquals(1, ops.processBatch())
            assertEquals(listOf(deliverable.id), sent)
            assertEquals("ANNOUNCEMENT_CHANGED", ops.history().single { it.id == invalidated.id }.lastError)
            assertEquals(active.id, panel.bootstrap(ClientPlatform.ANDROID_DIRECT, 3).announcements.single().id)
        }
    }

    @Test fun `operator retry is explicit bounded and preserves completed targets and publication`() = runBlocking {
        OperationsDatabase("jdbc:sqlite::memory:",key).use { db ->
            val clock=Clock();var available=false
            val s=service(db,provider=MessagingAdapter { _,_->if(available) SendOutcome.ACCEPTED else SendOutcome.RETRYABLE },clock=clock)
            s.registerOwned(request())
            val draft=s.save(null,NotificationDraft(title="Retry",message="Operator recovery"),"admin")
            val job=s.enqueue(draft.id,operation(),"admin")
            repeat(5) { s.processBatch(1);clock.time+=1_000_000 }
            assertEquals("FAILED",s.history().single().status)
            available=true;s.retry(job.id,"admin");s.processBatch(1)
            assertEquals("PROVIDER_ACCEPTED",s.history().single().status);assertEquals(6,s.history().single().attempts)
            assertEquals(job.id,s.history().single().id)
            assertEquals(409,assertFailsWith<OperationException> { s.retry(job.id,"admin") }.status)
            Unit
        }
    }

    @Test fun `unregistered old token cannot invalidate a concurrently refreshed token`() = runBlocking {
        OperationsDatabase("jdbc:sqlite::memory:",key).use { db ->
            lateinit var req:RegistrationRequest;lateinit var owner:String;lateinit var s:OperationsService
            s=service(db,provider=MessagingAdapter { _,_->s.register(req.copy(token="new_synthetic_registration_token_123456"),owner,null,null,"peer");SendOutcome.UNREGISTERED })
            req=request();owner=issuedKeys.getValue(req.installationId)
            s.register(req,owner,null,null,"peer");val draft=s.save(null,NotificationDraft(title="Refresh",message="Race simulation"),"admin");s.enqueue(draft.id,operation(),"admin");s.processBatch(1)
            assertEquals(1,s.dashboard(7).activeNotificationRegistrations);assertEquals("FCM_UNREGISTERED",s.history().single().lastError)
            Unit
        }
    }
    @Test fun `targeting and polling preserve marketing and premium boundaries`() = runBlocking {
        OperationsDatabase("jdbc:sqlite::memory:",key).use { db ->
            val panel=panel();val s=service(db,panel);val req=request(marketing=true);val owner=issuedKeys.getValue(req.installationId)
            s.register(req,owner,null,"Bearer premium","peer")
            val draft=s.save(null,NotificationDraft(title="Premium",message="Private member offer",kind=NotificationKind.PREMIUM_PROMOTION,audience=Audience.PREMIUM),"admin")
            s.enqueue(draft.id,operation(),"admin");s.processBatch()
            assertTrue(panel.bootstrap(ClientPlatform.ANDROID_DIRECT,3).announcements.isEmpty())
            val context=s.bootstrapContext("Bearer premium",req.installationId,owner,req.platform)
            assertEquals(1,panel.bootstrap(ClientPlatform.ANDROID_DIRECT,3,context.first,context.second).announcements.size)
            s.register(req.copy(marketingAllowed=false),owner,null,"Bearer premium","peer")
            assertFalse(s.bootstrapContext("Bearer premium",req.installationId,owner,req.platform).second)
            Unit
        }
    }
    @Test fun `GA4 unavailable is null and stale cache preserves values and timestamps`() = runBlocking {
        OperationsDatabase("jdbc:sqlite::memory:",key).use { db ->
            val clock=Clock();assertNull(service(db,clock=clock).dashboard(7).analytics.dailyActiveUsers)
            var available=true
            val s=service(db,clock=clock,analytics=AnalyticsAdapter { if(!available) error("synthetic-private-provider-message");AnalyticsSnapshot("FRESH",dailyActiveUsers=42,connectionFailures=3) })
            val first=s.dashboard(7);assertEquals(42,first.analytics.dailyActiveUsers);assertNull(first.activeSubscriptions)
            clock.time+=1_000_000;available=false
            val stale=s.dashboard(7);assertEquals("STALE",stale.analytics.status);assertEquals(first.analytics.updatedAt,stale.analytics.updatedAt);assertEquals(42,stale.analytics.dailyActiveUsers)
            assertFalse(stale.toString().contains("synthetic-private-provider-message"));assertEquals(400,assertFailsWith<OperationException>{s.dashboard(365)}.status)
            Unit
        }
    }
    @Test fun `heartbeat persistence is TTL bounded and independent of registrations`() = runBlocking {
        OperationsDatabase("jdbc:sqlite::memory:",key).use { db ->
            val clock=Clock();val s=service(db,clock=clock)
            val beat=ClientHeartbeatRequest("session-one",UUID.randomUUID().toString(),ClientPlatform.ANDROID_DIRECT,3,"1.0.1",connectedAtEpochMillis=clock.time)
            s.recordHeartbeat(beat);s.recordHeartbeat(beat)
            assertEquals(1,s.dashboard(7).estimatedConnectedSessions);assertEquals(0,s.dashboard(7).registeredInstallations)
            val restarted=service(db,clock=clock)
            assertEquals(1,restarted.dashboard(7).estimatedConnectedSessions)
            clock.time+=150_001
            assertEquals(0,restarted.dashboard(7).estimatedConnectedSessions)
            restarted.recordHeartbeat(beat);restarted.recordDisconnect(beat.sessionId)
            assertEquals(0,restarted.dashboard(7).estimatedConnectedSessions)
            Unit
        }
    }
    @Test fun `platform replacement and credential rotation preserve installation ownership`() = runBlocking {
        OperationsDatabase("jdbc:sqlite::memory:",key).use { db ->
            val s=service(db);val req=request();val owner=issuedKeys.getValue(req.installationId);val next=OperationsDatabase.randomKey()
            s.register(req,owner,null,null,"peer")
            assertEquals(403,assertFailsWith<OperationException> { s.register(req.copy(platform="ANDROID_PLAY"),next,null,null,"peer") }.status)
            s.register(req.copy(platform="ANDROID_PLAY"),owner,null,null,"peer")
            assertEquals(1,s.dashboard(7).activeNotificationRegistrations)
            val rotated=s.rotate(InstallationRotation(req.installationId,UUID.randomUUID().toString()),owner,"peer").credential
            assertEquals(403,assertFailsWith<OperationException> { s.revoke(req,owner) }.status)
            s.revoke(req.copy(platform="ANDROID_PLAY"),rotated)
            assertEquals(0,s.dashboard(7).activeNotificationRegistrations)
            Unit
        }
    }

    @Test fun `dangerous routes URLs bidi and unknown platforms cannot enter payloads`() = runBlocking {
        OperationsDatabase("jdbc:sqlite::memory:",key).use { db ->
            val s=service(db)
            for(text in listOf("intent://connect","https://private.example.invalid","x\u202e")) assertEquals(400,assertFailsWith<OperationException> { s.save(null,NotificationDraft(title="Title",message=text),"admin") }.status)
            assertEquals(400,assertFailsWith<OperationException> { s.save(null,NotificationDraft(title="Title",message="Body",platforms=listOf("OTHER")),"admin") }.status)
            Unit
        }
    }
}
