package app.spdvpn.backend.premium

import java.sql.SQLException
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlin.test.*

class PremiumConnectionLimitMigrationTest {
    @Test fun `previous VPN preference stays separate and device caps default to unlimited`() = runBlocking {
        val fixture = PremiumFixture()
        val database = PremiumDatabase(fixture.config.databasePath)
        val accountId = "version-one-user"
        val marker = "version-one-marker"
        val secret = "legacy-fixture-password"
        val passwordHash = PasswordHasher(8192, 1).hash(secret)
        database.tx { db ->
            val schema = requireNotNull(javaClass.getResourceAsStream("/db/migrations/001_premium.sql"))
                .bufferedReader().use { it.readText() }
            db.createStatement().use { statement ->
                schema.split(';').filter(String::isNotBlank).forEach(statement::execute)
                statement.execute("PRAGMA user_version=1")
            }
            val plan = Plan("MONTH_1", "Existing plan", durationDays = 30)
            db.exec("INSERT INTO plans(id,document) VALUES (?,?)", plan.id, Json.encodeToString(plan))
            db.exec("INSERT INTO installation(id) VALUES (?)", "existing-installation")
            db.exec("""INSERT INTO accounts(id,username,password_hash,plan_id,created_at,pg_username,marker)
                VALUES (?,?,?,?,?,?,?)""", accountId, accountId, passwordHash, plan.id, fixture.now, "legacy_pg", marker)
            db.exec("""INSERT INTO operations(id,request_key,fingerprint,account_id,kind,target,created_at)
                VALUES (?,?,?,?,?,?,?)""", "legacy-operation", "test-admin:legacy-key",
                sha256("CREATE|$accountId|MONTH_1|null"), accountId, "CREATE", "{}", fixture.now)
        }

        val legacyVpnLimit = 4
        database.tx { db ->
            val migration = requireNotNull(javaClass.getResourceAsStream("/db/migrations/002_premium_connection_limit.sql"))
                .bufferedReader().use { it.readText() }
            db.createStatement().use { statement ->
                migration.split(';').filter(String::isNotBlank).forEach(statement::execute)
                statement.execute("PRAGMA user_version=2")
            }
            db.exec("UPDATE accounts SET max_concurrent_connections=? WHERE id=?", legacyVpnLimit, accountId)
        }

        fixture.open()
        val migrated = fixture.service.user(accountId)
        assertEquals(legacyVpnLimit, migrated.maxConcurrentConnections)
        assertNull(migrated.maxActiveDevices)
        assertEquals("legacy-operation", migrated.operationId)
        val replay = fixture.service.create(CreateAccountRequest(accountId, secret, "MONTH_1"), "legacy-key", "test-admin")
        assertEquals(migrated, replay)
        assertEquals(4, database.tx { it.rows("PRAGMA user_version") { row -> row.getInt(1) }.single() })
        assertEquals("Existing plan", fixture.service.plans().single { it.id == "MONTH_1" }.title)

        for (invalid in listOf(0, -1, 1.25, 2147483648L)) {
            assertFailsWith<SQLException> {
                database.tx { it.exec("UPDATE accounts SET max_concurrent_connections=? WHERE id=?", invalid, accountId) }
            }
        }
        fixture.service.changeLoginDeviceLimit(accountId, 3, "test-admin")
        fixture.runtime.close()
        fixture.open()
        assertEquals(migrated.copy(maxActiveDevices = 3), fixture.service.user(accountId))
        assertNull(fixture.service.create(CreateAccountRequest("new-user", secret, "MONTH_1"),
            "new-user-key", "test-admin").maxActiveDevices)
    }
}
