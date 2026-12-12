package app.spdvpn.backend.freemium

import app.spdvpn.backend.premium.*
import kotlinx.serialization.json.Json
import java.nio.file.Path
import java.sql.Connection
import java.sql.DriverManager
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64

internal fun hash(value: String) = MessageDigest.getInstance("SHA-256").digest(value.toByteArray()).joinToString("") { "%02x".format(it) }
internal fun nonce() = Base64.getUrlEncoder().withoutPadding().encodeToString(ByteArray(32).also { SecureRandom().nextBytes(it) })
class FreemiumStore(val path: Path, private val json: Json) {
    init {
        path.toAbsolutePath().parent.toFile().mkdirs()
        Class.forName("org.sqlite.JDBC")
        tx { c ->
            val version=c.rows("PRAGMA user_version"){it.getInt(1)}.single()
            require(version in 0..2)
            if(version==0) {
                val sql=requireNotNull(javaClass.getResource("/db/freemium/001_sessions.sql")).readText()
                sql.split(';').map(String::trim).filter(String::isNotEmpty).forEach { c.createStatement().use { s -> s.execute(it) } }
            }
            if(version<2) {
                val sql=requireNotNull(javaClass.getResource("/db/freemium/002_cleanup.sql")).readText()
                sql.split(';').map(String::trim).filter(String::isNotEmpty).forEach { c.createStatement().use { s -> s.execute(it) } }
            }
        }
        path.toFile().setReadable(false,false);path.toFile().setWritable(false,false)
        path.toFile().setReadable(true,true);path.toFile().setWritable(true,true)
    }
    @Synchronized internal fun <T> tx(block: (Connection)->T): T = DriverManager.getConnection("jdbc:sqlite:$path").use { c ->
        c.createStatement().use { it.execute("PRAGMA busy_timeout=10000") };c.autoCommit=false
        try { val result=block(c);c.commit();result }catch(e:Throwable){c.rollback();throw e}
    }
    fun settings() = tx { c -> c.rows("SELECT value FROM settings WHERE id=1") { json.decodeFromString(FreemiumSettings.serializer(),it.getString(1)).also(FreemiumSettings::validate) }.singleOrNull() ?: FreemiumSettings() }
    fun save(settings: FreemiumSettings,actor: String,now: Long): FreemiumSettings {
        settings.validate();tx { c -> c.exec("INSERT INTO settings VALUES(1,?) ON CONFLICT(id) DO UPDATE SET value=excluded.value",json.encodeToString(FreemiumSettings.serializer(),settings));c.exec("INSERT INTO audit VALUES(?,?,?)",now,actor,"SETTINGS_UPDATED") };return settings
    }
    internal fun session(id: String): Session = tx { c -> c.session(id) ?: fmFail(404,"SESSION_MISSING") }
    internal fun Connection.session(id: String): Session? = rows("SELECT * FROM sessions WHERE id=?",id) { r ->
        Session(r.getString("id"),r.getString("owner"),r.getString("username"),r.getLong("created"),r.getLong("expires"),r.getLong("quota"),r.getLong("used"),r.nullLong("pg_id"),r.getString("state"),r.getInt("applied")==1,r.getInt("reward_count"),r.nullLong("cleaned_at"))
    }.singleOrNull()
    internal fun Connection.limit(bucket: String,max: Int,window: Long,now: Long) {
        exec("DELETE FROM limits WHERE expires<=?",now)
        val row=rows("SELECT count,expires FROM limits WHERE bucket=?",bucket){it.getInt(1) to it.getLong(2)}.singleOrNull()
        if((row?.first ?: 0)>=max)fmFail(429,"FREEMIUM_RATE_LIMIT")
        if(rows("SELECT count(*) FROM limits"){it.getInt(1)}.single()>20_000)fmFail(429,"FREEMIUM_RATE_CAPACITY")
        exec("INSERT INTO limits VALUES(?,?,?) ON CONFLICT(bucket) DO UPDATE SET count=excluded.count",bucket,(row?.first ?: 0)+1,row?.second ?: now+window)
    }
}
