package app.spdvpn.backend.operations

import app.spdvpn.backend.panel.*
import kotlinx.coroutines.runBlocking
import java.util.UUID
import kotlin.test.*
import org.junit.Rule
import org.junit.rules.TemporaryFolder

class ServerInstallationsTest {
    @get:Rule val temp = TemporaryFolder()
    private suspend fun panel() = testPanel(temp.newFile().toPath())
    private fun request(id:String,token:String="synthetic_registration_token_123456")=RegistrationRequest(token,id,"ANDROID_DIRECT",1,"1.0",true)
    @Test fun `unissued UUID and client chosen keys never establish ownership`() = runBlocking {
        OperationsDatabase("jdbc:sqlite::memory:",ByteArray(32){1}).use { db ->
            val service=OperationsService(db,panel());val unissued=request(UUID.randomUUID().toString())
            assertEquals(403,assertFailsWith<OperationException> { service.register(unissued,"x".repeat(43),null,null,"peer") }.status)
            val issued=service.enroll("peer");assertFalse(issued.toString().contains(issued.credential))
            val req=request(issued.installationId);service.register(req,issued.credential,null,null,"peer")
            assertEquals(403,assertFailsWith<OperationException> { service.revoke(req,"y".repeat(43)) }.status)
            assertEquals(400,assertFailsWith<OperationException> { service.register(req,issued.credential,"z".repeat(43),null,"peer") }.status)
            assertEquals(1,service.dashboard(7).activeNotificationRegistrations)
        }
    }
    @Test fun `server rotation is recoverable after lost response but old proof cannot update or choose another rotation`() = runBlocking {
        var now=1_800_000_000_000L
        OperationsDatabase("jdbc:sqlite::memory:",ByteArray(32){1}).use { db ->
            val service=OperationsService(db,panel(),now={now});val issued=service.enroll("peer")
            val req=request(issued.installationId);service.register(req,issued.credential,null,null,"peer")
            val rotation=InstallationRotation(issued.installationId,UUID.randomUUID().toString())
            val next=service.rotate(rotation,issued.credential,"peer")
            assertNotEquals(issued.credential,next.credential)
            assertEquals(next.credential,ServerInstallations(db) { now }.rotate(rotation,issued.credential,"peer").credential)
            assertEquals(403,assertFailsWith<OperationException> { service.register(req,issued.credential,null,null,"peer") }.status)
            assertEquals(403,assertFailsWith<OperationException> { service.rotate(rotation.copy(operationKey=UUID.randomUUID().toString()),issued.credential,"peer") }.status)
            now+=600_001
            assertEquals(409,assertFailsWith<OperationException> { service.rotate(rotation,next.credential,"peer") }.status)
            service.register(req,next.credential,null,null,"peer");service.revoke(req,next.credential)
            assertEquals(0,service.dashboard(7).activeNotificationRegistrations)
        }
    }
    @Test fun `issuance is bounded and lost proof cannot recover by UUID or another installation credential`() = runBlocking {
        var now=1_800_000_000_000L
        OperationsDatabase("jdbc:sqlite::memory:",ByteArray(32){1}).use { db ->
            val service=OperationsService(db,panel(),now={now});val first=service.enroll("peer");val second=service.enroll("peer")
            assertEquals(403,assertFailsWith<OperationException> { service.register(request(first.installationId),second.credential,null,null,"peer") }.status)
            repeat(8) { service.enroll("peer") }
            assertEquals(429,assertFailsWith<OperationException> { service.enroll("peer") }.status)
            now+=180*86_400_000L+1
            assertEquals(403,assertFailsWith<OperationException> { service.register(request(first.installationId),first.credential,null,null,"peer") }.status)
        }
    }
    @Test fun `paused worker and test only mode cannot publish or drain bulk jobs`() = runBlocking {
        OperationsDatabase("jdbc:sqlite::memory:",ByteArray(32){1}).use { db ->
            var sent=0;val panel=panel();val provider=MessagingAdapter { _,_->sent++;SendOutcome.ACCEPTED }
            val paused=OperationsService(db,panel,provider,deliveryMode=DeliveryMode.PAUSED)
            val issued=paused.enroll("peer");paused.register(request(issued.installationId),issued.credential,null,null,"peer")
            val draft=paused.save(null,NotificationDraft(title="Notice",message="Safe message"),"admin")
            assertEquals(409,assertFailsWith<OperationException> { paused.enqueue(draft.id,SendRequest(UUID.randomUUID().toString(),true),"admin") }.status)
            // A pre-existing bulk job must also remain untouched by the validation modes.
            OperationsService(db,panel,provider,deliveryMode=DeliveryMode.ALL).enqueue(draft.id,SendRequest(UUID.randomUUID().toString(),true),"admin")
            assertEquals(0,paused.processBatch());assertEquals(0,sent);assertTrue(panel.announcements().isEmpty())
            val testOnly=OperationsService(db,panel,provider,deliveryMode=DeliveryMode.TEST_ONLY)
            testOnly.processBatch();assertEquals(0,sent);assertTrue(panel.announcements().isEmpty())
            assertEquals("TEST_ONLY",testOnly.dashboard(7).deliveryMode)
        }
    }
    @Test fun `permission revocation cannot be blocked by expired account authorization`() = runBlocking {
        OperationsDatabase("jdbc:sqlite::memory:",ByteArray(32){1}).use { db ->
            var authenticatedCalls=0
            val resolver=AccountAudienceResolver { auth -> if(auth!=null) { authenticatedCalls++;throw OperationException(401,"SESSION_INVALID") };VerifiedAudience() }
            val service=OperationsService(db,panel(),accounts=resolver)
            val issued=service.enroll("peer");val req=request(issued.installationId)
            service.register(req,issued.credential,null,null,"peer")
            service.register(req.copy(notificationsAllowed=false),issued.credential,null,"Bearer expired-synthetic-session","peer")
            assertEquals(0,authenticatedCalls);assertEquals(0,service.dashboard(7).activeNotificationRegistrations)
            assertNull(db.transaction { query("SELECT subject_cipher FROM registrations") { it.getString(1) }.single() })
        }
    }

    @Test fun `forwarding is accepted only for explicitly trusted loopback proxy and valid numeric IP`() {
        assertEquals("public-peer",pushPeer("public-peer","203.0.113.9",setOf("127.0.0.1")))
        assertEquals("127.0.0.1",pushPeer("127.0.0.1","203.0.113.9",emptySet()))
        assertEquals("203.0.113.9",pushPeer("127.0.0.1","203.0.113.9",setOf("127.0.0.1")))
        for(value in listOf("203.0.113.1, 1.2.3.4","attacker.invalid","999.999.999.999","127.0.0.1\r\nsecret"))
            assertEquals("127.0.0.1",pushPeer("127.0.0.1",value,setOf("127.0.0.1")))
    }
}
