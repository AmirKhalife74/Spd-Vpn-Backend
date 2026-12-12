package app.spdvpn.backend.operations

import java.util.UUID

/** Server-issued anonymous possession credentials. Never authenticates a client-chosen UUID. */
class ServerInstallations(private val db: OperationsDatabase,private val now: ()->Long=System::currentTimeMillis) {
    fun enroll(peer: String): IssuedInstallation = db.transaction {
        rate("issue-peer:"+hash(peer),10,3_600_000)
        rate("issue-global",1000,3_600_000)
        exec("DELETE FROM installation_credentials WHERE updated<? OR (activated=0 AND updated<?)",now()-180*DAY,now()-900_000)
        if(query("SELECT count(*) FROM installation_credentials") { it.getInt(1) }.single()>=10_000) fail(429,"INSTALLATION_CAPACITY")
        val id=UUID.randomUUID().toString();val key=OperationsDatabase.randomKey()
        exec("INSERT INTO installation_credentials(installation_hash,credential_hash,updated) VALUES(?,?,?)",hash(id),hash(key),now())
        IssuedInstallation(id,key)
    }
    /** Reuses anonymous possession proof without enabling notifications or marketing. */
    fun activateForFreemium(id: String,key: String?) = db.transaction {
        verifyInside(id,key)
        exec("UPDATE installation_credentials SET activated=1,updated=? WHERE installation_hash=?",now(),hash(id))
    }
    fun verify(id: String,key: String?) = db.transaction { verifyInside(id,key) }
    internal fun OperationsDatabase.verifyInside(id: String,key: String?) {
        if(key==null || !key.matches(Regex("[A-Za-z0-9_-]{43}"))) fail(401,"INSTALLATION_CREDENTIAL_REQUIRED")
        val stored=query("SELECT credential_hash FROM installation_credentials WHERE installation_hash=? AND updated>? AND (activated=1 OR updated>?)",hash(id),now()-180*DAY,now()-900_000) { it.getString(1) }.singleOrNull()
        if(stored==null || !OperationsDatabase.equal(stored,hash(key))) fail(403,"INSTALLATION_NOT_OWNED")
    }
    fun rotate(request: InstallationRotation,key: String?,peer: String): IssuedInstallation = db.transaction {
        rate("rotate:"+hash(peer),30,60_000)
        if(!request.operationKey.matches(Regex("[A-Za-z0-9_-]{16,128}")) || key==null || !key.matches(Regex("[A-Za-z0-9_-]{43}"))) fail(400,"INVALID_ROTATION")
        val id=hash(request.installationId)
        val row=query("SELECT credential_hash,previous_hash,rotation_request_hash,rotation_cipher,rotation_until,updated FROM installation_credentials WHERE installation_hash=?",id) {
            RotationState(it.getString(1),it.getString(2),it.getString(3),it.getString(4),it.getLong(5),it.getLong(6))
        }.singleOrNull() ?: fail(403,"INSTALLATION_NOT_OWNED")
        val operation=hash(request.operationKey)
        if(row.updated<=now()-180*DAY) fail(403,"INSTALLATION_NOT_OWNED")
        if(row.operation==operation && row.until>now() &&
            (OperationsDatabase.equal(row.current,hash(key)) || row.previous?.let { OperationsDatabase.equal(it,hash(key)) }==true))
            return@transaction IssuedInstallation(request.installationId,open(row.cipher!!))
        if(!OperationsDatabase.equal(row.current,hash(key))) fail(403,"INSTALLATION_NOT_OWNED")
        // Reusing an expired request ID must not silently rotate again after a lost response.
        if(row.operation==operation) fail(409,"ROTATION_RECOVERY_EXPIRED")
        val replacement=OperationsDatabase.randomKey()
        exec("UPDATE installation_credentials SET previous_hash=credential_hash,credential_hash=?,rotation_request_hash=?,rotation_cipher=?,rotation_until=?,updated=? WHERE installation_hash=?",hash(replacement),operation,seal(replacement),now()+600_000,now(),id)
        exec("UPDATE registrations SET credential_hash=? WHERE installation_hash=?",hash(replacement),id)
        IssuedInstallation(request.installationId,replacement)
    }
    private fun OperationsDatabase.rate(bucket: String,max: Int,window: Long) {
        exec("DELETE FROM limits WHERE expires<?",now())
        if(query("SELECT count(*) FROM limits") { it.getInt(1) }.single()>=10_000) fail(429,"RATE_CAPACITY")
        val old=query("SELECT count,expires FROM limits WHERE bucket=?",bucket) { it.getInt(1) to it.getLong(2) }.singleOrNull()
        val count=if(old==null || old.second<=now()) 0 else old.first
        if(count>=max) fail(429,"OPERATION_RATE_LIMITED")
        exec("INSERT INTO limits VALUES(?,?,?) ON CONFLICT(bucket) DO UPDATE SET count=excluded.count,expires=excluded.expires",bucket,count+1,if(count==0) now()+window else old!!.second)
    }
    private fun fail(status: Int,code: String): Nothing = throw OperationException(status,code)
    private data class RotationState(val current: String,val previous: String?,val operation: String?,val cipher: String?,val until: Long,val updated: Long)
    companion object { private const val DAY=86_400_000L }
}
