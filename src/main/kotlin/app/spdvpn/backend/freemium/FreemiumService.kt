package app.spdvpn.backend.freemium

import app.spdvpn.backend.premium.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.util.UUID

/** Existing provider; only catalog-bound Freemium identities may be mutated. Client counters are never authoritative. */
class FreemiumService(val store: FreemiumStore, private val pg: PasarGuard,
    private val now: ()->Long=System::currentTimeMillis) {
    @Volatile var featureAvailability:suspend ()->Boolean = {true}
    @Volatile var operationalObserver:(String)->Unit = {}
    fun operationalEvent(kind:String){try {operationalObserver(kind)}catch(_:Exception){}}
    private val lock=Mutex()
    private fun allocate(c: java.sql.Connection,owner: String,day: Long,bytes: Long,max: Long) {
        val current=c.rows("SELECT bytes FROM daily_bytes WHERE owner=? AND day=?",owner,day){it.getLong(1)}.singleOrNull() ?: 0L
        if(current+bytes>max)fmFail(429,"DAILY_QUOTA_LIMIT")
        c.exec("INSERT INTO daily_bytes VALUES(?,?,?) ON CONFLICT(owner,day) DO UPDATE SET bytes=excluded.bytes",owner,day,current+bytes)
    }
    private fun enabled(): FreemiumSettings = store.settings().also { if(!it.enabled || !pg.configured)fmFail(503,"FREEMIUM_DISABLED") }
    private fun owned(id: String,owner: String)=store.session(id).also { if(it.owner!=hash(owner))fmFail(404,"SESSION_MISSING") }
    private fun matches(s: Session,user: RemoteUser): Boolean =
        runCatching { UUID.fromString(s.id).toString()==s.id }.getOrDefault(false) &&
        s.username=="fm_"+s.id.replace("-","").take(28) &&
        (s.pgId==null || user.id==s.pgId) && user.username==s.username && user.note=="SPD_FREEMIUM:${s.id}"
    private suspend fun remote(s: Session): RemoteUser {
        val user=s.pgId?.let { pg.byId(it) } ?: pg.byUsername(s.username) ?: fmFail(503,"FREEMIUM_REMOTE_MISSING")
        if(!matches(s,user))fmFail(503,"FREEMIUM_IDENTITY_MISMATCH")
        return user
    }
    private fun view(s: Session)=FreemiumView(s.id,when {
        s.state=="STOPPED" -> "STOPPED"
        s.expires<=now() -> "EXPIRED"
        s.used>=s.quota -> "LIMITED"
        !store.settings().enabled -> "DISABLED"
        else -> s.state
    },now(),s.expires,
        ((s.expires-now()).coerceAtLeast(0)+999)/1000,(s.quota-s.used).coerceAtLeast(0),s.used,s.rewardCount,s.applied,s.quota)
    private suspend fun apply(s: Session): Session {
        if(s.cleanedAt!=null)return s
        var user=if(s.pgId==null) pg.byUsername(s.username) else pg.byId(s.pgId)
        if(user==null && s.pgId==null && s.state=="TEMPORARY" && s.expires>now())
            user=pg.create(s.username,"SPD_FREEMIUM:${s.id}",SyncTarget(s.expires,s.quota))
        val r=user ?: fmFail(503,"FREEMIUM_REMOTE_MISSING")
        if(!matches(s,r))fmFail(503,"FREEMIUM_IDENTITY_MISMATCH")
        store.tx { it.exec("UPDATE sessions SET pg_id=? WHERE id=?",r.id,s.id) }
        val disabled=s.state=="STOPPED" || s.expires<=now() || s.used>=s.quota || !store.settings().enabled
        val result=pg.update(r.id,SyncTarget(s.expires,s.quota,disabled))
        if(result.id!=r.id || result.username!=s.username || result.note!="SPD_FREEMIUM:${s.id}" ||
            result.quotaBytes!=s.quota || result.expiresAtEpochMillis?.let { it<=s.expires && it>s.expires-1000 }!=true ||
            disabled && result.status!="disabled")fmFail(503,"FREEMIUM_QUOTA_UNCONFIRMED")
        store.tx { it.exec("UPDATE sessions SET applied=1,used=max(used,?),state=CASE WHEN ?=1 THEN 'STOPPED' ELSE state END WHERE id=?",result.usedBytes,if(disabled)1 else 0,s.id) }
        if(disabled && s.state!="STOPPED") {
            val reason=when {s.expires<=now()->"TIME";s.used>=s.quota->"TRAFFIC";!store.settings().enabled->"DISABLED";else->"USER"}
            operationalEvent("FM_STOP_$reason|${s.id}")
        }
        return store.session(s.id)
    }
    suspend fun start(owner: String, request: FreemiumStart, peer: String): FreemiumView = lock.withLock {
        val settings=enabled();if(!request.accepted || !request.operation.matches(Regex("[A-Za-z0-9_-]{16,128}")))fmFail(400,"OFFER_ACCEPTANCE_REQUIRED")
        val ownerHash=hash(owner)
        val recovered=store.tx {c->c.rows("SELECT id FROM sessions WHERE owner=? AND operation=?",ownerHash,request.operation){it.getString(1)}.singleOrNull()}
        if(recovered!=null) {
            val prior=store.session(recovered)
            if(prior.applied)return@withLock view(prior)
        }
        if(!featureAvailability())fmFail(503,"FREEMIUM_DISABLED")
        val id=store.tx { c ->
            c.rows("SELECT id FROM sessions WHERE owner=? AND operation=?",ownerHash,request.operation){it.getString(1)}.singleOrNull()?.let { return@tx it }
            with(store){c.limit("start-peer:"+hash(peer),10,3_600_000,now())}
            if(c.rows("SELECT count(*) FROM sessions WHERE owner=? AND state!='STOPPED' AND expires>?",ownerHash,now()){it.getInt(1)}.single()>0)fmFail(409,"SESSION_ALREADY_ACTIVE")
            if(c.rows("SELECT count(*) FROM sessions WHERE state!='STOPPED' AND expires>?",now()){it.getInt(1)}.single()>=settings.maxActiveSessions)fmFail(429,"FREEMIUM_CAPACITY")
            val day=now()/86_400_000;with(store){c.limit("sessions:$ownerHash:$day",settings.dailySessions,86_400_000,now());c.limit("sessions-global:$day",settings.dailyGlobalSessions,86_400_000,now())}
            if(settings.temporaryBytes>settings.dailyGrantedBytes)fmFail(429,"DAILY_QUOTA_LIMIT")
            allocate(c,ownerHash,day,settings.temporaryBytes,settings.dailyGrantedBytes)
            val id=UUID.randomUUID().toString();val name="fm_"+id.replace("-","").take(28)
            c.exec("INSERT INTO sessions(id,owner,operation,username,created,expires,quota,state) VALUES(?,?,?,?,?,?,?,'TEMPORARY')",id,ownerHash,request.operation,name,now(),now()+settings.temporarySeconds*1000L,settings.temporaryBytes)
            id
        }
        val s=store.session(id);if(s.state=="STOPPED" || s.expires<=now())return@withLock view(s)
        view(if(s.applied)s else apply(s))
    }
    suspend fun status(id: String,owner: String): FreemiumView = lock.withLock {
        val s=owned(id,owner)
        if(s.cleanedAt!=null)return@withLock view(s)
        val r=remote(s)
        store.tx { it.exec("UPDATE sessions SET used=max(used,?) WHERE id=?",r.usedBytes,s.id) }
        val latest=store.session(id)
        if(!latest.applied || !store.settings().enabled || latest.expires<=now() || latest.used>=latest.quota) {
            view(apply(latest))
        }else view(latest).let { if(r.status=="active")it else it.copy(state=r.status.uppercase()) }
    }
    suspend fun profile(id: String,owner: String): FreemiumProfile = lock.withLock {
        val settings=enabled();val s=owned(id,owner)
        if(s.cleanedAt!=null || !s.applied || s.state=="STOPPED" || s.expires<=now() || s.used>=s.quota)fmFail(403,"SESSION_EXPIRED")
        val r=remote(s)
        if(r.status!="active" || r.usedBytes>=s.quota || r.expiresAtEpochMillis==null || r.expiresAtEpochMillis<=now() || r.quotaBytes!=s.quota)fmFail(403,"SESSION_EXPIRED")
        val profile=pg.profiles(r.id).firstOrNull { it.summary.id in settings.eligibleServers } ?: fmFail(503,"NO_ELIGIBLE_SERVER")
        FreemiumProfile(view(s.copy(used=maxOf(s.used,r.usedBytes))),profile.summary.id,profile.config.toString())
    }
    suspend fun offer(id: String,owner: String): FreemiumOffer = lock.withLock {
        if(!featureAvailability())fmFail(503,"FREEMIUM_DISABLED")
        val settings=enabled();val s=owned(id,owner)
        if(s.cleanedAt!=null || !s.applied || s.state=="STOPPED" || s.expires<=now() || s.used>=s.quota)fmFail(403,"SESSION_EXPIRED")
        val data=nonce();val until=minOf(s.expires,now()+120_000)
        store.tx { c -> with(store){c.limit("offers:$id",3,60_000,now())}
            val day=now()/86_400_000
            val rewards=c.rows("SELECT count FROM limits WHERE bucket=? AND expires>?","rewards:${s.owner}:$day",now()){it.getInt(1)}.singleOrNull() ?: 0
            val bytes=c.rows("SELECT bytes FROM daily_bytes WHERE owner=? AND day=?",s.owner,day){it.getLong(1)}.singleOrNull() ?: 0L
            if(rewards>=settings.dailyRewards || bytes+settings.rewardedBytes>settings.dailyGrantedBytes)fmFail(429,"DAILY_QUOTA_LIMIT")
            c.exec("INSERT INTO offers VALUES(?,?,?,0)",hash(data),id,until) }
        FreemiumOffer(data,until)
    }
    /** Called only with a cryptographically verified Google callback. Transaction/nonce consumption and absolute targets commit together. */
    internal suspend fun reward(reward: VerifiedReward) = lock.withLock {
        val settings=enabled()
        val existing=store.tx { c -> c.rows("SELECT session_id FROM rewards WHERE transaction_id=?",reward.transaction){it.getString(1)}.singleOrNull() }
        if(existing!=null){operationalEvent("SSV_REPLAY");val s=store.session(existing);if(!s.applied)apply(s);return@withLock}
        val id=store.tx { c -> c.rows("SELECT session_id FROM offers WHERE nonce_hash=? AND consumed=0 AND expires>=?",hash(reward.customData),reward.timestamp){it.getString(1)}.singleOrNull() } ?: fmFail(403,"REWARD_OFFER_INVALID")
        val s=store.session(id)
        if(s.state=="STOPPED" || now()>s.expires+120_000 || reward.timestamp<s.created || reward.timestamp>s.expires)fmFail(403,"REWARD_SESSION_EXPIRED")
        val r=remote(s)
        if(r.status=="disabled")fmFail(403,"REWARD_REMOTE_DISABLED")
        val target=maxOf(s.used,r.usedBytes)+settings.rewardedBytes
        store.tx { c ->
            val day=now()/86_400_000
            with(store){c.limit("rewards:${s.owner}:$day",settings.dailyRewards,86_400_000,now())}
            // Sum all grants, including previous renewals, rather than resetting a daily allowance.
            allocate(c,s.owner,day,settings.rewardedBytes,settings.dailyGrantedBytes)
            val consumed=c.exec("UPDATE offers SET consumed=1 WHERE nonce_hash=? AND consumed=0",hash(reward.customData))
            if(consumed!=1)fmFail(409,"REWARD_ALREADY_CONSUMED")
            c.exec("INSERT INTO rewards VALUES(?,?,?)",reward.transaction,id,now())
            // Renewal replaces remaining allowance; it never resets server-side used_traffic or credentials.
            c.exec("UPDATE sessions SET expires=?,quota=?,used=max(used,?),state='REWARDED',applied=0,reward_count=reward_count+1 WHERE id=?",now()+settings.rewardedSeconds*1000L,target,r.usedBytes,id)
        }
        apply(store.session(id))
    }
    suspend fun stop(id: String,owner: String) = lock.withLock {
        val s=owned(id,owner)
        store.tx { it.exec("UPDATE sessions SET state='STOPPED',applied=0 WHERE id=?",s.id) }
        apply(store.session(id));if(s.state!="STOPPED")operationalEvent("FM_STOP_USER|${s.id}");Unit
    }
    suspend fun reconcile() {
        val ids=store.tx { c -> c.rows("SELECT id FROM sessions WHERE cleaned_at IS NULL AND (applied=0 OR state!='STOPPED') ORDER BY applied,created LIMIT 200"){it.getString(1)} }
        for(id in ids)try { lock.withLock {
            val s=store.session(id)
            if(!s.applied || !store.settings().enabled || s.expires<=now() || s.used>=s.quota)apply(s)
            else {
                val r=remote(s)
                store.tx { it.exec("UPDATE sessions SET used=max(used,?) WHERE id=?",r.usedBytes,id) }
                val latest=store.session(id)
                if(latest.used>=latest.quota)apply(latest)
            }
        }}catch(cancel:kotlinx.coroutines.CancellationException){throw cancel}catch(_:Exception){ /* Retain pending target; remote time/traffic caps still apply. */ }
        cleanup()
        store.tx { c ->
            c.exec("DELETE FROM rewards WHERE at<?",now()-7*86_400_000L)
            c.exec("DELETE FROM offers WHERE expires<?",now()-86_400_000L)
            c.exec("DELETE FROM daily_bytes WHERE day<?",now()/86_400_000L-7)
            c.exec("DELETE FROM sessions WHERE expires<? AND cleaned_at IS NOT NULL",now()-7*86_400_000L)
            c.exec("DELETE FROM audit WHERE at<?",now()-90*86_400_000L)
        }
    }
    /** Delete only tracked, fully expired native identities after rechecking exact ID, username and marker. */
    suspend fun cleanup(): Int {
        val cutoff=now()-store.settings().cleanupAfterMinutes*60_000L
        val ids=store.tx { c -> c.rows("SELECT id FROM sessions WHERE expires<=? AND cleaned_at IS NULL AND applied=1 ORDER BY expires LIMIT 20",cutoff){it.getString(1)} }
        var cleaned=0
        for(id in ids)lock.withLock {
            val s=store.session(id)
            if(s.cleanedAt!=null || !s.applied || s.expires>cutoff)return@withLock
            try {
                if(s.pgId==null)return@withLock
                val r=pg.byId(s.pgId)
                if(r!=null) {
                    if(!matches(s,r))fmFail(503,"FREEMIUM_IDENTITY_MISMATCH")
                    if(r.status !in listOf("disabled","expired","limited"))return@withLock
                    pg.delete(r.id)
                    if(pg.byId(r.id)!=null)return@withLock
                }
                store.tx { it.exec("UPDATE sessions SET cleaned_at=?,state='STOPPED' WHERE id=? AND cleaned_at IS NULL",now(),id) }
                cleaned++
            }catch(cancel:kotlinx.coroutines.CancellationException){throw cancel}catch(_:Exception){/* Keep the record for a later safe retry. */}
        }
        return cleaned
    }
    fun admin(): FreemiumAdmin = store.tx { c ->
        val sessions=c.rows("SELECT id FROM sessions ORDER BY created DESC LIMIT 200"){it.getString(1)}.map { with(store){c.session(it)!!} }.map(::view)
        FreemiumAdmin(sessions,c.rows("SELECT COALESCE(sum(used),0) FROM sessions"){it.getLong(1)}.single(),
            c.rows("SELECT count(*) FROM sessions WHERE expires>? AND used<quota AND state!='STOPPED' AND applied=1",now()){it.getInt(1)}.single().takeIf { store.settings().enabled } ?: 0,
            c.rows("SELECT count(*) FROM sessions WHERE cleaned_at IS NOT NULL"){it.getInt(1)}.single())
    }
}
