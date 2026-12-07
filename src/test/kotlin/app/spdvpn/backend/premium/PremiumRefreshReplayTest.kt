package app.spdvpn.backend.premium

import java.security.SecureRandom
import java.util.Base64
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import kotlin.test.*

class PremiumRefreshReplayTest {
    private fun secret() = Base64.getUrlEncoder().withoutPadding()
        .encodeToString(ByteArray(32).also(SecureRandom()::nextBytes))

    @Test fun `lost response can be recovered repeatedly after restart by the original installation and operation`() = runBlocking<Unit> {
        val fixture = PremiumFixture()
        fixture.open()
        val account = fixture.create()
        val credential = secret()
        val operation = secret()
        val first = fixture.service.login(CredentialsRequest(account.username, "test-password-12345", credential), "peer")
        val committed = fixture.service.refreshSession(first.refreshToken, credential, operation)
        fixture.runtime.close()
        fixture.open()
        try {
            assertFailsWith<PremiumProblem> { fixture.service.refreshSession(first.refreshToken, credential, secret()) }
            assertFailsWith<PremiumProblem> { fixture.service.refreshSession(first.refreshToken, secret(), operation) }
            assertFailsWith<PremiumProblem> { fixture.service.refreshSession(first.refreshToken, null, operation) }
            assertFailsWith<PremiumProblem> { fixture.service.refreshSession(first.refreshToken, credential) }
            assertFailsWith<PremiumProblem> { fixture.service.refreshSession(committed.refreshToken, credential, operation) }
            repeat(3) {
                val replay = fixture.service.refreshSession(first.refreshToken, credential, operation)
                assertEquals(committed.accessToken, replay.accessToken)
                assertEquals(committed.refreshToken, replay.refreshToken)
                assertEquals(committed.accessExpiresAtEpochMillis, replay.accessExpiresAtEpochMillis)
                assertEquals(committed.refreshExpiresAtEpochMillis, replay.refreshExpiresAtEpochMillis)
            }
            val replica = PremiumRuntime.open(fixture.config, fixture.pg, PasswordHasher(8192, 1)) { fixture.now }
            try {
                val nextOperation = secret()
                val results = listOf(fixture.runtime, replica).map { runtime ->
                    async { runtime.service.refreshSession(committed.refreshToken, credential, nextOperation) }
                }.awaitAll()
                assertEquals(results.first().refreshToken, results.last().refreshToken)
                assertEquals(results.first().accessToken, results.last().accessToken)
                assertFailsWith<PremiumProblem> { fixture.service.refreshSession(first.refreshToken, credential, operation) }
                val session = fixture.service.security.loginDevices(account.id).devices.single()
                fixture.service.security.revokeLoginDevice(account.id, session.id, "admin")
                assertFailsWith<PremiumProblem> { replica.service.refreshSession(committed.refreshToken, credential, nextOperation) }
                assertFailsWith<PremiumProblem> { replica.service.security.owner(results.first().accessToken) }
                assertEquals(0, fixture.service.database.tx { it.rows("SELECT COUNT(*) FROM refresh_replays") { r -> r.getInt(1) }.single() })
            } finally {
                replica.close()
            }
        } finally {
            fixture.runtime.close()
        }
    }

    @Test fun `expiration bounds replay and explicit logout can release an unresolved rotation`() = runBlocking<Unit> {
        val fixture = PremiumFixture()
        fixture.open()
        try {
            val account = fixture.create()
            val credential = secret()
            val operation = secret()
            suspend fun login() = fixture.service.login(CredentialsRequest(account.username, "test-password-12345", credential), "peer")
            val original = login()
            val rotated = fixture.service.refreshSession(original.refreshToken, credential, operation)
            fixture.now += 86_400_000
            assertFailsWith<PremiumProblem> { fixture.service.refreshSession(original.refreshToken, credential, operation) }
            assertEquals(0, fixture.service.database.tx { it.rows("SELECT COUNT(*) FROM refresh_replays") { r -> r.getInt(1) }.single() })
            val stillCurrent = fixture.service.refreshSession(rotated.refreshToken, credential, secret())
            assertEquals(account.id, fixture.service.security.owner(stillCurrent.accessToken))
            val pending = secret()
            val committed = fixture.service.refreshSession(stillCurrent.refreshToken, credential, pending)
            fixture.service.security.logoutUser(stillCurrent.refreshToken, credential, pending)
            assertFailsWith<PremiumProblem> { fixture.service.refreshSession(stillCurrent.refreshToken, credential, pending) }
            assertFailsWith<PremiumProblem> { fixture.service.security.owner(committed.accessToken) }
        } finally {
            fixture.runtime.close()
        }
    }

    @Test fun `v3 upgrade preserves issued legacy tokens and v4 metadata can be removed independently`() = runBlocking<Unit> {
        val fixture = PremiumFixture()
        fixture.open()
        val account = fixture.create()
        val old = fixture.service.login(CredentialsRequest(account.username, "test-password-12345"), "peer")
        // Reproduce the v3 rollback schema while preserving every prior session row.
        fixture.service.database.tx { c ->
            c.createStatement().use {
                it.execute("DROP TABLE refresh_replays")
                it.execute("PRAGMA user_version=3")
            }
        }
        fixture.runtime.close()
        fixture.open()
        try {
            assertEquals(4, fixture.service.database.tx { it.rows("PRAGMA user_version") { r -> r.getInt(1) }.single() })
            val rotated = fixture.service.refreshSession(old.refreshToken)
            assertFailsWith<PremiumProblem> { fixture.service.refreshSession(old.refreshToken) }
            assertEquals(account.id, fixture.service.security.owner(rotated.accessToken))
        } finally {
            fixture.runtime.close()
        }
    }
}
