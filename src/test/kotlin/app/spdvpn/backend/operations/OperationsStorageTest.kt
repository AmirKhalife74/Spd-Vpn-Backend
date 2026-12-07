package app.spdvpn.backend.operations

import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermissions
import java.sql.DriverManager
import kotlin.test.*

class OperationsStorageTest {
    @Test fun `consistent SQLite backup restores encrypted data with the original key`() {
        val directory=Files.createTempDirectory("spd-backup-contract-")
        val source=directory.resolve("operations.sqlite");val backup=directory.resolve("backup.sqlite")
        val key=ByteArray(32) { (it+1).toByte() };val synthetic="synthetic_backup_registration_token"
        try {
            OperationsDatabase.persistent(source,key).use { db ->
                db.transaction { exec("INSERT INTO analytics_cache VALUES(?,?,?,?)",hash("synthetic-scope"),7,seal(synthetic),1) }
                assertEquals("rw-------",PosixFilePermissions.toString(Files.getPosixFilePermissions(source)))
                // SQLite's backup snapshot operation, not an unsafe live-file copy.
                DriverManager.getConnection("jdbc:sqlite:$source").use { connection ->
                    connection.prepareStatement("VACUUM INTO ?").use { it.setString(1,backup.toString());it.execute() }
                }
            }
            OperationsDatabase("jdbc:sqlite:$backup",key).use { restored ->
                val value=restored.transaction { query("SELECT snapshot FROM analytics_cache WHERE source_key=?",hash("synthetic-scope")) { it.getString(1) }.single() }
                assertEquals(synthetic,restored.open(value))
                assertEquals(2,restored.transaction { query("SELECT max(version) FROM schema_migrations") { it.getInt(1) }.single() })
                assertEquals("ok",restored.transaction { query("PRAGMA integrity_check") { it.getString(1) }.single() })
            }
        } finally {
            Files.list(directory).use { paths->paths.forEach { Files.deleteIfExists(it) } }
            Files.deleteIfExists(directory)
        }
    }
}
