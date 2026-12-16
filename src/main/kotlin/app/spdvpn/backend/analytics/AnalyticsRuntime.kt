package app.spdvpn.backend.analytics

import app.spdvpn.backend.premium.*
import app.spdvpn.backend.freemium.FreemiumStore
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.*
import java.nio.file.Path

class AnalyticsRuntime(path:Path,private val accounts:PremiumDatabase):AutoCloseable {
    val service=AnalyticsService(AnalyticsDatabase(path))
    private val scope=CoroutineScope(SupervisorJob()+Dispatchers.IO)
    private val events=Channel<Pair<String,String?>>(256)
    val dropped=java.util.concurrent.atomic.AtomicLong()
    private val refreshLock=kotlinx.coroutines.sync.Mutex()
    private var refreshedAt=0L
    @Volatile var freemium:FreemiumStore?=null
    @Volatile var sourceError=false
    private var started=false
    private var observationCursor=0L
    private var observationId=""
    @Synchronized fun start(){if(started)return;started=true
        scope.launch {for((kind,id) in events)runCatching { if(service.settings().enabled)service.importFact("BACKEND_CALLBACK",id ?: java.util.UUID.randomUUID().toString(),kind,System.currentTimeMillis()) }}
        scope.launch {var tick=0;while(isActive){try{refresh();sourceError=false;if(tick++%288==0)service.prune()}catch(cancel:CancellationException){throw cancel}catch(_:Exception){sourceError=true};delay(300_000)}}
    }
    fun event(value:String){
        val parts=value.split('|',limit=2);val kind=parts[0];val id=parts.getOrNull(1)
        if(kind !in setOf("SSV_VALID","SSV_INVALID","SSV_SETUP","SSV_REPLAY","SSV_APPLY_FAILED","FM_STOP_USER","FM_STOP_TIME","FM_STOP_TRAFFIC","FM_STOP_DISABLED"))return
        if(events.trySend(kind to id?.let {"$kind:$it"}).isFailure)dropped.incrementAndGet()
    }
    suspend fun refresh() = refreshLock.withLock() {
        if(!service.settings().enabled)return@withLock
        if(System.currentTimeMillis()-refreshedAt in 0..29_999 && refreshedAt>0)return@withLock
        refreshedAt=System.currentTimeMillis()
        val now=System.currentTimeMillis();val json=Json {ignoreUnknownKeys=true}
        val data=accounts.tx {c->
            c.exec("CREATE INDEX IF NOT EXISTS analytics_accounts_created ON accounts(created_at)")
            c.exec("CREATE INDEX IF NOT EXISTS analytics_accounts_observed ON accounts(observed_at,id)")
            c.exec("CREATE INDEX IF NOT EXISTS analytics_accounts_expiry ON accounts(disabled,expires_at)")
            val totals=c.rows("SELECT count(*),sum(CASE WHEN disabled=0 AND (expires_at IS NULL OR expires_at>?) THEN 1 ELSE 0 END),sum(CASE WHEN expires_at<=? THEN 1 ELSE 0 END),sum(CASE WHEN disabled=0 AND expires_at>? AND expires_at<=? THEN 1 ELSE 0 END),count(confirmed),coalesce(sum(json_extract(confirmed,'$.usedBytes')),0) FROM accounts",now,now,now,now+7*86_400_000){LongArray(6){n->it.getLong(n+1)}}.single()
            val new=c.rows("SELECT created_at/86400000,count(*) FROM accounts GROUP BY created_at/86400000"){AnalyticsService.day(it.getLong(1)*86_400_000) to it.getLong(2)}.toMap()
            val observations=c.rows("SELECT id,confirmed,observed_at FROM accounts WHERE observed_at>? OR (observed_at=? AND id>?) ORDER BY observed_at,id LIMIT 1000",observationCursor,observationCursor,observationId){Triple(it.getString(1),it.getString(2),it.getLong(3))}
            SourceSnapshot(totals[0],new,totals[1],totals[2],totals[3],totals[4],totals[5],now) to observations
        }
        service.db.tx {c->data.second.forEach {(id,raw,at)->
            val used=json.parseToJsonElement(raw).jsonObject["usedBytes"]?.jsonPrimitive?.longOrNull ?: return@forEach
            val delta=service.counter(c,"PROVIDER_PREMIUM",service.db.hash(id),used,at,true)
            if(delta>0)service.add(c,at,"TRAFFIC","PREMIUM",source="PROVIDER_PREMIUM",count=0,bytes=delta)
        }}
        data.second.lastOrNull()?.let {observationCursor=it.third;observationId=it.first}
        service.sourceSnapshot(data.first)
        val store=freemium ?: return@withLock
        // Copy only safe numeric source fields; no provider credentials leave the source transaction.
        val fm=store.tx {c->
            c.exec("CREATE INDEX IF NOT EXISTS analytics_fm_created ON sessions(created)")
            c.exec("CREATE INDEX IF NOT EXISTS analytics_fm_rewards ON rewards(at)")
            Triple(c.rows("SELECT id,created,used,reward_count FROM sessions ORDER BY created LIMIT 100001"){FmRow(it.getString(1),it.getLong(2),it.getLong(3),it.getLong(4))},
                c.rows("SELECT transaction_id,at FROM rewards ORDER BY at LIMIT 100001"){it.getString(1) to it.getLong(2)},
                c.rows("SELECT day,sum(bytes) FROM daily_bytes GROUP BY day"){it.getLong(1) to it.getLong(2)})
        }
        require(fm.first.size<=100000 && fm.second.size<=100000)
        service.db.tx {c->
            fun fact(source:String,id:String,kind:String,at:Long){if(c.exec("INSERT OR IGNORE INTO imports VALUES(?,?,?)",source,service.db.hash(id),at)==1)service.add(c,at,kind,"FREEMIUM",source=source)}
            fm.first.forEach {r->fact("FREEMIUM",r.id,"FM_START",r.created)
                val delta=service.counter(c,"PROVIDER_FREEMIUM",service.db.hash(r.id),r.used,now,true)
                if(delta>0)service.add(c,now,"TRAFFIC","FREEMIUM",source="PROVIDER_FREEMIUM",count=0,bytes=delta)
                if(r.rewards>0)fact("FREEMIUM_CONVERTED",r.id,"FM_REWARDED_SESSION",r.created)
            }
            fm.second.forEach {(id,at)->fact("VERIFIED_REWARDS",id,"FM_REWARD",at)}
            fm.third.forEach {(day,bytes)->val delta=service.counter(c,"GRANTS",day.toString(),bytes,now,false,false)
                if(delta>0)service.add(c,day*86_400_000,"FM_GRANTED","FREEMIUM",source="COMMITTED_GRANTS",count=0,bytes=delta)
            }
        };service.sourceSnapshot(data.first.copy(freemiumUsed=fm.first.sumOf {it.used},
            freemiumRewardedUsed=fm.first.filter {it.rewards>0}.sumOf {it.used},freemiumRewardedCount=fm.first.count {it.rewards>0}.toLong()))
        service.invalidate()
    }
    private data class FmRow(val id:String,val created:Long,val used:Long,val rewards:Long)
    override fun close(){scope.cancel();events.close();service.db.close()}
}
