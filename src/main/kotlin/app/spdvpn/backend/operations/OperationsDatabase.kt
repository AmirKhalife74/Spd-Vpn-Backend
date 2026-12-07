package app.spdvpn.backend.operations

import java.sql.Connection
import java.sql.DriverManager
import java.sql.ResultSet
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermissions
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/** A single connection with serialized, short transactions; network work never holds this lock. */
class OperationsDatabase(url: String, key: ByteArray) : AutoCloseable {
    private val secret = key.copyOf().also { require(it.size == 32) { "PUSH_STORAGE_KEY_INVALID" } }
    private val connection: Connection
    init {
        Class.forName("org.sqlite.JDBC")
        connection = DriverManager.getConnection(url)
        connection.createStatement().use { it.execute("PRAGMA foreign_keys=ON"); it.execute("PRAGMA busy_timeout=5000") }
        transaction {
            exec("CREATE TABLE IF NOT EXISTS schema_migrations(version INTEGER PRIMARY KEY, applied_at INTEGER NOT NULL)")
            val version = query("SELECT coalesce(max(version),0) v FROM schema_migrations") { it.getInt("v") }.single()
            require(version <= 2) { "PUSH_SCHEMA_TOO_NEW" }
            for ((number, resource) in listOf(1 to "001_push_operations.sql",2 to "002_server_installations.sql")) if(version<number) {
                val migration=checkNotNull(javaClass.getResourceAsStream("/db/migrations/$resource")) { "PUSH_MIGRATION_MISSING" }
                    .bufferedReader().use { it.readText() }.lineSequence().filterNot { it.trim().startsWith("--") }.joinToString("\n")
                migration.split(';').map(String::trim).filter(String::isNotEmpty).forEach { exec(it) }
                exec("INSERT INTO schema_migrations VALUES(?,?)", number,System.currentTimeMillis())
            }
        }
    }
    @Synchronized fun <T> transaction(block: OperationsDatabase.() -> T): T {
        check(connection.autoCommit) { "NESTED_OPERATION_TRANSACTION" }
        connection.autoCommit = false
        try { val value = block(); connection.commit(); return value }
        catch (e: Throwable) { connection.rollback(); throw e }
        finally { connection.autoCommit = true }
    }
    internal fun exec(sql: String, vararg args: Any?): Int = connection.prepareStatement(sql).use { statement ->
        args.forEachIndexed { i, value -> statement.setObject(i + 1, value) }; statement.executeUpdate()
    }
    internal fun <T> query(sql: String, vararg args: Any?, row: (ResultSet) -> T): List<T> = connection.prepareStatement(sql).use { statement ->
        args.forEachIndexed { i, value -> statement.setObject(i + 1, value) }
        statement.executeQuery().use { result -> buildList { while (result.next()) add(row(result)) } }
    }
    fun hash(value: String): String = Mac.getInstance("HmacSHA256").run {
        init(SecretKeySpec(secret, "HmacSHA256")); Base64.getUrlEncoder().withoutPadding().encodeToString(doFinal(value.toByteArray()))
    }
    fun seal(value: String): String = Cipher.getInstance("AES/GCM/NoPadding").run {
        init(Cipher.ENCRYPT_MODE, SecretKeySpec(secret, "AES"))
        Base64.getEncoder().encodeToString(iv + doFinal(value.toByteArray()))
    }
    fun open(value: String): String = Cipher.getInstance("AES/GCM/NoPadding").run {
        val bytes = Base64.getDecoder().decode(value)
        init(Cipher.DECRYPT_MODE, SecretKeySpec(secret, "AES"), GCMParameterSpec(128, bytes.copyOfRange(0,12)))
        doFinal(bytes.copyOfRange(12,bytes.size)).toString(Charsets.UTF_8)
    }
    override fun close() = connection.close()
    companion object {
        fun persistent(path: Path, key: ByteArray): OperationsDatabase {
            path.toAbsolutePath().parent.let { parent ->
                if (!Files.exists(parent)) Files.createDirectories(parent, PosixFilePermissions.asFileAttribute(PosixFilePermissions.fromString("rwx------")))
            }
            return OperationsDatabase("jdbc:sqlite:${path.toAbsolutePath()}",key).also {
                runCatching { Files.setPosixFilePermissions(path,PosixFilePermissions.fromString("rw-------")) }
            }
        }
        fun randomKey(): String = Base64.getUrlEncoder().withoutPadding().encodeToString(ByteArray(32).also(SecureRandom()::nextBytes))
        fun equal(a: String, b: String): Boolean = MessageDigest.isEqual(a.toByteArray(),b.toByteArray())
    }
}
