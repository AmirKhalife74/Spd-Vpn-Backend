package app.spdvpn.backend.premium

import java.security.SecureRandom
import java.util.Base64
import java.util.UUID
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.runBlocking
import kotlin.test.*

class PremiumLoginDevicesTest {
    private fun credential() = Base64.getUrlEncoder().withoutPadding()
        .encodeToString(ByteArray(32).also(SecureRandom()::nextBytes))

    @Test fun `first logins win across runtime instances for limit one two three and unlimited`() = runBlocking {
        for (limit in listOf(1, 2, 3, null)) {
            val f = PremiumFixture()
            val config = PremiumConfig(databasePath = f.config.databasePath, enforceLoginDeviceLimits = true)
            val first = PremiumRuntime.open(config, f.pg, PasswordHasher(8192, 1)) { f.now }
            val second = PremiumRuntime.open(config, f.pg, PasswordHasher(8192, 1)) { f.now }
            try {
                val account = first.service.create(CreateAccountRequest("test-user", "test-password-12345",
                    "MONTH_1", maxActiveDevices = limit), UUID.randomUUID().toString(), "admin")
                val results = (0..3).map { index ->
                    async {
                        val service = if (index % 2 == 0) first.service else second.service
                        try {
                            service.login(CredentialsRequest(account.username, "test-password-12345", credential()), "peer-$index")
                        } catch (problem: PremiumProblem) {
                            assertEquals("ACCOUNT_DEVICE_LIMIT_REACHED", problem.code)
                            null
                        }
                    }
                }.awaitAll().filterNotNull()
                assertEquals(limit ?: 4, results.size)
                assertEquals(results.size, first.service.security.loginDevices(account.id).devices.size)
                results.forEach { assertEquals(account.id, second.service.security.owner(it.accessToken)) }
            } finally {
                first.close()
                second.close()
            }
        }
    }

    @Test fun `rotation restart expiry logout lowering cap and revoke respect existing authorization`() = runBlocking {
        val f = PremiumFixture()
        val config = PremiumConfig(databasePath = f.config.databasePath, enforceLoginDeviceLimits = true)
        suspend fun open() = PremiumRuntime.open(config, f.pg, PasswordHasher(8192, 1)) { f.now }
        var runtime = open()
        try {
            val id = runtime.service.create(CreateAccountRequest("test-user", "test-password-12345",
                "MONTH_1", maxActiveDevices = 2), "device-lifecycle", "admin").id
            val a = credential()
            val b = credential()
            val c = credential()
            suspend fun login(key: String?) = runtime.service.login(CredentialsRequest("test-user", "test-password-12345", key), "test-peer")
            assertEquals("ACCOUNT_DEVICE_CLIENT_UPGRADE_REQUIRED", assertFailsWith<PremiumProblem> { login(null) }.code)
            assertEquals("TOKEN_INVALID", assertFailsWith<PremiumProblem> { login("claimed-id") }.code)
            val first = login(a)
            val other = login(b)
            runtime.service.changeLoginDeviceLimit(id, 1, "admin")
            val current = login(a)
            assertEquals(id, runtime.service.security.owner(other.accessToken))
            assertFailsWith<PremiumProblem> { runtime.service.refreshSession(first.refreshToken, a) }
            assertFailsWith<PremiumProblem> { runtime.service.refreshSession(current.refreshToken, b) }
            assertFailsWith<PremiumProblem> { runtime.service.refreshSession(current.refreshToken) }
            runtime.close()
            runtime = open()
            val restored = runtime.service.refreshSession(current.refreshToken, a)
            assertEquals(id, runtime.service.security.owner(restored.accessToken))
            assertFailsWith<PremiumProblem> { runtime.service.security.owner(current.accessToken) }
            runtime.service.security.logoutUser(other.refreshToken, b)
            assertFailsWith<PremiumProblem> { runtime.service.refreshSession(other.refreshToken, b) }

            f.now += config.refreshMillis + 1
            assertFailsWith<PremiumProblem> { runtime.service.refreshSession(restored.refreshToken, a) }
            assertEquals("ACCOUNT_DEVICE_LIMIT_REACHED", assertFailsWith<PremiumProblem> { login(c) }.code)
            val reauthorized = login(a)
            val device = runtime.service.security.loginDevices(id).devices.single()
            assertEquals(f.now, device.lastActivityAtEpochMillis)
            runtime.service.security.revokeLoginDevice(id, device.id, "admin")
            assertFailsWith<PremiumProblem> { runtime.service.security.owner(reauthorized.accessToken) }
            assertFailsWith<PremiumProblem> { runtime.service.refreshSession(reauthorized.refreshToken, a) }
            assertFailsWith<PremiumProblem> { login(a) }
            val admitted = login(c)
            runtime.service.security.logoutUser(admitted.refreshToken, c)
            assertTrue(runtime.service.security.loginDevices(id).devices.isEmpty())
            assertTrue(runtime.service.audit(0, 50).items.any { it.action == "LOGIN_DEVICE_REVOKED:${device.id}" })
        } finally {
            runtime.close()
        }
    }

    @Test fun `staged finite cap preserves legacy login and refresh protocol`() = runBlocking {
        val f = PremiumFixture()
        f.open()
        try {
            val account = f.create()
            f.service.changeLoginDeviceLimit(account.id, 1, "admin")
            val request = CredentialsRequest(account.username, "test-password-12345")
            val first = f.service.login(request, "first-peer")
            val second = f.service.login(request, "second-peer")
            assertEquals(account.id, f.service.security.owner(second.accessToken))
            assertEquals(account.id, f.service.security.owner(f.service.refreshSession(first.refreshToken).accessToken))
            assertTrue(f.service.security.loginDevices(account.id).devices.all { it.legacy })
            assertFalse(f.service.security.loginDevices(account.id).enforcementEnabled)
        } finally {
            f.runtime.close()
        }
    }
}
