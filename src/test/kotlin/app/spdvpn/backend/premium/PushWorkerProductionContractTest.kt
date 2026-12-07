package app.spdvpn.backend.premium

import app.spdvpn.backend.operations.*
import kotlinx.coroutines.runBlocking
import java.util.UUID
import kotlin.test.*

/** Can also run with the production backend JAR first on the JUnit classpath. */
class PushWorkerProductionContractTest {
    @Test fun `oldest due delivery retries without blocking later work or replaying accepted jobs`() = runBlocking {
        val f = PremiumFixture()
        f.open()
        OperationsDatabase("jdbc:sqlite::memory:", ByteArray(32) { 1 }).use { db ->
            val sends = mutableListOf<String>()
            val ops = OperationsService(db, f.runtime.panel, MessagingAdapter { _, payload ->
                sends += payload.getValue("publicationId")
                if (sends.size == 1) SendOutcome.RETRYABLE else SendOutcome.ACCEPTED
            }, now = { f.now }, deliveryMode = DeliveryMode.ALL)
            val owner = ops.enroll("peer")
            val registration = RegistrationRequest("synthetic_contract_fcm_token_123456", owner.installationId,
                "ANDROID_DIRECT", 1, "1.0", true)
            ops.register(registration, owner.credential, null, null, "peer")
            suspend fun queue(title: String): String {
                val draft = ops.save(null, NotificationDraft(title = title, message = "Synthetic message"), "admin")
                return ops.enqueue(draft.id, SendRequest(UUID.randomUUID().toString(), true), "admin").id
            }

            val oldest = queue("First")
            f.now++
            val next = queue("Second")
            assertEquals(2, ops.processBatch())
            assertEquals(listOf(oldest, next), sends)
            val first = ops.history().single { it.id == oldest }
            assertEquals(f.now + 60_000, first.nextAttemptAt)
            assertEquals(1, first.attempts)
            assertEquals("PROVIDER_ACCEPTED", ops.history().single { it.id == next }.status)
            f.now += 59_999
            assertEquals(0, ops.processBatch())
            f.now++
            assertEquals(1, ops.processBatch())
            assertEquals(0, ops.processBatch())
            assertEquals(listOf(oldest, next, oldest), sends)
            assertTrue(ops.history().all { it.status == "PROVIDER_ACCEPTED" })
        }
    }
}
