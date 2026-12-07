package app.spdvpn.backend.operations

import java.nio.file.Files
import java.sql.DriverManager
import kotlin.test.*

class OperationsMigrationTest {
    @Test fun `version one upgrade invalidates legacy client credentials without touching account schema`() {
        val file=Files.createTempFile("spd-operations-migration-",".sqlite")
        try {
            DriverManager.getConnection("jdbc:sqlite:$file").use { c ->
                c.createStatement().use { s ->
                    s.execute("CREATE TABLE schema_migrations(version INTEGER PRIMARY KEY,applied_at INTEGER NOT NULL)")
                    val sql=javaClass.getResourceAsStream("/db/migrations/001_push_operations.sql")!!.bufferedReader().use { it.readText() }
                        .lineSequence().filterNot { it.trim().startsWith("--") }.joinToString("\n")
                    sql.split(';').filter(String::isNotBlank).forEach(s::execute)
                    s.execute("INSERT INTO schema_migrations VALUES(1,1)")
                    s.execute("INSERT INTO registrations(id,installation_hash,platform,credential_hash,token_cipher,token_hash,version,version_code,tier,entitlement_until,enabled,marketing,updated) VALUES('legacy','old-installation','ANDROID_DIRECT','old-proof','legacy-ciphertext','legacy-token-hash','1.0',1,'FREE',1,1,1,1)")
                }
            }
            OperationsDatabase("jdbc:sqlite:$file",ByteArray(32){1}).use { db ->
                assertEquals(2,db.transaction { query("SELECT max(version) FROM schema_migrations") { it.getInt(1) }.single() })
                assertEquals(0,db.transaction { query("SELECT enabled FROM registrations") { it.getInt(1) }.single() })
                assertNull(db.transaction { query("SELECT token_cipher FROM registrations") { it.getString(1) }.single() })
                assertEquals(0,db.transaction { query("SELECT count(*) FROM installation_credentials") { it.getInt(1) }.single() })
                assertEquals(0,db.transaction { query("SELECT count(*) FROM sqlite_master WHERE type='table' AND name='accounts'") { it.getInt(1) }.single() })
            }
        } finally { Files.deleteIfExists(file) }
    }
}
