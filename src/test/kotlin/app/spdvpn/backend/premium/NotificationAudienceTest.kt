package app.spdvpn.backend.premium

import app.spdvpn.backend.operations.*
import kotlinx.coroutines.runBlocking
import java.util.UUID
import kotlin.test.*

class NotificationAudienceTest {
    @Test fun `notification membership follows confirmed account plan expiry disable and active session`() = runBlocking {
        val f=PremiumFixture();f.open();val account=f.create();f.service.synchronizePending()
        val login=f.service.login(CredentialsRequest("sample-user","test-password-12345"),"peer")
        val verified=f.service.notificationAudience("Bearer ${login.accessToken}")
        assertEquals(Audience.PREMIUM,verified.tier);assertEquals(1,f.service.notificationSubscriptionTotals().active)
        f.service.change(account.id,ChangeSubscriptionRequest("CHANGE_PLAN","MONTH_3"),UUID.randomUUID().toString(),"admin")
        assertEquals(Audience.FREE,f.service.notificationAudienceForSubject(verified.subject!!).tier) // Pending changes fail closed.
        f.service.synchronizePending();assertEquals(Audience.PREMIUM,f.service.notificationAudienceForSubject(verified.subject!!).tier)
        f.service.security.logoutUser(login.refreshToken)
        assertEquals(401,assertFailsWith<PremiumProblem> { f.service.notificationAudienceForSubject(verified.subject!!) }.status)
        val next=f.service.login(CredentialsRequest("sample-user","test-password-12345"),"peer")
        val current=f.service.notificationAudience("Bearer ${next.accessToken}")
        f.now=f.service.user(account.id).requested.expiresAtEpochMillis!!-1_000
        val nearExpiry=f.service.login(CredentialsRequest("sample-user","test-password-12345"),"peer")
        val nearSubject=f.service.notificationAudience("Bearer ${nearExpiry.accessToken}").subject!!
        f.now+=2_000
        assertEquals(Audience.FREE,f.service.notificationAudienceForSubject(nearSubject).tier)
        assertEquals(0,f.service.notificationSubscriptionTotals().active);assertEquals(1,f.service.notificationSubscriptionTotals().expired)
        assertEquals(401,assertFailsWith<PremiumProblem> { f.service.notificationAudienceForSubject(current.subject!!) }.status)
    }
    @Test fun `account switch and logout recheck queued Premium work without changing VPN services`() = runBlocking {
        val f=PremiumFixture();f.open();f.create("first-user");val second=f.create("second-user");f.service.synchronizePending()
        val a=f.service.login(CredentialsRequest("first-user","test-password-12345"),"peer")
        val b=f.service.login(CredentialsRequest("second-user","test-password-12345"),"peer")
        OperationsDatabase("jdbc:sqlite::memory:",ByteArray(32){1}).use { db ->
            var sends=0
            val resolver=object:AccountAudienceResolver {
                override suspend fun resolve(authorization:String?)=f.service.notificationAudience(authorization)
                override suspend fun current(subject:String)=try { f.service.notificationAudienceForSubject(subject) } catch(e:PremiumProblem) { throw OperationException(e.status,"ACCOUNT_SESSION_REVOKED") }
            }
            val ops=OperationsService(db,f.runtime.panel,MessagingAdapter { _,_->sends++;SendOutcome.ACCEPTED },resolver,now={f.now},deliveryMode=DeliveryMode.ALL)
            val issued=ops.enroll("peer");val req=RegistrationRequest("synthetic_registration_token_123456",issued.installationId,"ANDROID_DIRECT",1,"1.0",true)
            ops.register(req,issued.credential,null,"Bearer ${a.accessToken}","peer")
            val draft=ops.save(null,NotificationDraft(title="Members",message="Safe message",audience=Audience.PREMIUM),"admin")
            ops.enqueue(draft.id,SendRequest(UUID.randomUUID().toString(),true),"admin")
            ops.register(req,issued.credential,null,"Bearer ${b.accessToken}","peer")
            f.service.change(second.id,ChangeSubscriptionRequest("SET_DISABLED",disabled=true),UUID.randomUUID().toString(),"admin")
            ops.processBatch();assertEquals(0,sends)
            val next=ops.save(null,NotificationDraft(title="Notice",message="New member notice",audience=Audience.PREMIUM),"admin")
            f.service.synchronizePending()
            // Re-enable and re-enroll, then revoke the real session before the worker runs.
            f.service.change(second.id,ChangeSubscriptionRequest("SET_DISABLED",disabled=false),UUID.randomUUID().toString(),"admin");f.service.synchronizePending()
            ops.register(req,issued.credential,null,"Bearer ${b.accessToken}","peer")
            ops.enqueue(next.id,SendRequest(UUID.randomUUID().toString(),true),"admin")
            f.service.security.logoutUser(b.refreshToken);ops.processBatch();assertEquals(0,sends)
            assertTrue(ops.history().any { it.lastError=="ACCOUNT_SESSION_REVOKED" })
        }
    }
    @Test fun `background eligibility survives access refresh but not durable session logout`() = runBlocking {
        val f=PremiumFixture();f.open();f.create();f.service.synchronizePending()
        val first=f.service.login(CredentialsRequest("sample-user","test-password-12345"),"peer")
        val subject=f.service.notificationAudience("Bearer ${first.accessToken}").subject!!
        val next=f.service.refreshSession(first.refreshToken)
        assertEquals(subject,f.service.notificationAudience("Bearer ${next.accessToken}").subject)
        f.now+=f.config.accessMillis+1
        assertEquals(Audience.PREMIUM,f.service.notificationAudienceForSubject(subject).tier)
        f.service.security.logoutUser(next.refreshToken)
        assertEquals(401,assertFailsWith<PremiumProblem> { f.service.notificationAudienceForSubject(subject) }.status)
    }
    @Test fun `queued notice does not cross between two active Premium accounts`() = runBlocking {
        val f=PremiumFixture();f.open();f.create("first-user");f.create("second-user");f.service.synchronizePending()
        val a=f.service.login(CredentialsRequest("first-user","test-password-12345"),"peer")
        val b=f.service.login(CredentialsRequest("second-user","test-password-12345"),"peer")
        OperationsDatabase("jdbc:sqlite::memory:",ByteArray(32){1}).use { db ->
            var sends=0;val resolver=object:AccountAudienceResolver {
                override suspend fun resolve(authorization:String?)=f.service.notificationAudience(authorization)
                override suspend fun current(subject:String)=f.service.notificationAudienceForSubject(subject)
            }
            val ops=OperationsService(db,f.runtime.panel,MessagingAdapter { _,_->sends++;SendOutcome.ACCEPTED },resolver,now={f.now},deliveryMode=DeliveryMode.ALL)
            val issued=ops.enroll("peer");val req=RegistrationRequest("synthetic_registration_token_123456",issued.installationId,"ANDROID_DIRECT",1,"1.0",true)
            ops.register(req,issued.credential,null,"Bearer ${a.accessToken}","peer")
            val draft=ops.save(null,NotificationDraft(title="Members",message="Safe message",audience=Audience.PREMIUM),"admin")
            assertEquals(1,ops.enqueue(draft.id,SendRequest(UUID.randomUUID().toString(),true),"admin").targets)
            ops.register(req,issued.credential,null,"Bearer ${b.accessToken}","peer")
            ops.processBatch();assertEquals(0,sends);assertEquals("ACCOUNT_CONTEXT_CHANGED",ops.history().single().lastError)
        }
    }
    @Test fun `recipient selection rechecks current plan instead of cached registration tier`() = runBlocking {
        val f=PremiumFixture();f.open();val account=f.create()
        val login=f.service.login(CredentialsRequest("sample-user","test-password-12345"),"peer")
        OperationsDatabase("jdbc:sqlite::memory:",ByteArray(32){1}).use { db ->
            val resolver=object:AccountAudienceResolver {
                override suspend fun resolve(authorization:String?)=f.service.notificationAudience(authorization)
                override suspend fun current(subject:String)=f.service.notificationAudienceForSubject(subject)
            }
            val ops=OperationsService(db,f.runtime.panel,accounts=resolver,now={f.now},deliveryMode=DeliveryMode.ALL)
            val issued=ops.enroll("peer");val req=RegistrationRequest("synthetic_registration_token_123456",issued.installationId,"ANDROID_DIRECT",1,"1.0",true)
            ops.register(req,issued.credential,null,"Bearer ${login.accessToken}","peer") // Pending account cached as Free.
            f.service.synchronizePending()
            val eligible=ops.save(null,NotificationDraft(title="Members",message="Current plan",audience=Audience.PREMIUM),"admin")
            assertEquals(1,ops.enqueue(eligible.id,SendRequest(UUID.randomUUID().toString(),true),"admin").targets)
            f.service.change(account.id,ChangeSubscriptionRequest("SET_DISABLED",disabled=true),UUID.randomUUID().toString(),"admin")
            val disabled=ops.save(null,NotificationDraft(title="Members again",message="Current plan",audience=Audience.PREMIUM),"admin")
            assertEquals(0,ops.enqueue(disabled.id,SendRequest(UUID.randomUUID().toString(),true),"admin").targets)
        }
    }

}
