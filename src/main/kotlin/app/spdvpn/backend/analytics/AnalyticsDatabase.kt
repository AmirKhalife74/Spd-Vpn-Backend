package app.spdvpn.backend.analytics

import app.spdvpn.backend.premium.*
import java.nio.file.*
import java.sql.*
import java.security.*
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec
import java.util.Base64

/** Independent, additive SQLite store. Nothing in authentication/quota enforcement depends on it. */
class AnalyticsDatabase(val path:Path):AutoCloseable {
    private val connection:Connection
    private val key:ByteArray
    init {
        path.toAbsolutePath().parent?.let { Files.createDirectories(it) };Class.forName("org.sqlite.JDBC")
        connection=DriverManager.getConnection("jdbc:sqlite:${path.toAbsolutePath()}")
        connection.createStatement().use { it.execute("PRAGMA busy_timeout=2000");it.execute("PRAGMA journal_mode=WAL");it.execute("PRAGMA synchronous=NORMAL") }
        tx { c ->
            val version=c.rows("PRAGMA user_version"){it.getInt(1)}.single();require(version in 0..1)
            if(version==0)requireNotNull(javaClass.getResource("/db/analytics/001_analytics.sql")).readText().split(';').filter(String::isNotBlank).forEach { c.createStatement().use { s->s.execute(it) } }
            c.exec("INSERT OR IGNORE INTO metadata VALUES('key',?)",Base64.getEncoder().encodeToString(ByteArray(32).also(SecureRandom()::nextBytes)))
        }
        key=tx { c->Base64.getDecoder().decode(c.rows("SELECT value FROM metadata WHERE key='key'"){it.getString(1)}.single()) }
        runCatching { Files.setPosixFilePermissions(path,java.nio.file.attribute.PosixFilePermissions.fromString("rw-------")) }
    }
    @Synchronized fun <T> tx(block:(Connection)->T):T {
        connection.autoCommit=false
        try{return block(connection).also { connection.commit() }}catch(e:Throwable){connection.rollback();throw e}finally{connection.autoCommit=true}
    }
    fun hash(value:String):String=Mac.getInstance("HmacSHA256").run {init(SecretKeySpec(key,"HmacSHA256"));Base64.getUrlEncoder().withoutPadding().encodeToString(doFinal(value.toByteArray()))}
    override fun close()=connection.close()
}
