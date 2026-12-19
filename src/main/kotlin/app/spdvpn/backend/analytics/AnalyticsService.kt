package app.spdvpn.backend.analytics

import app.spdvpn.backend.premium.*
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.sql.Connection
import java.time.*
import kotlin.math.*

class AnalyticsService(val db:AnalyticsDatabase,private val now:()->Long=System::currentTimeMillis) {
    private val json=Json { encodeDefaults=true;ignoreUnknownKeys=true }
    @Volatile private var cached:Pair<String,Pair<Long,AnalyticsReport>>?=null
    init { db.tx { it.exec("INSERT OR IGNORE INTO metadata VALUES('coverage',?)",now().toString());it.exec("INSERT OR IGNORE INTO metadata SELECT 'raw_count',cast(count(*) AS TEXT) FROM events") } }
    fun invalidate(){cached=null}
    fun settings():AnalyticsSettings=db.tx { c->c.rows("SELECT document FROM settings WHERE id=1"){json.decodeFromString<AnalyticsSettings>(it.getString(1))}.singleOrNull() ?: AnalyticsSettings() }
    fun saveSettings(value:AnalyticsSettings,actor:String):AnalyticsSettings {value.validate();db.tx { c->c.exec("INSERT INTO settings VALUES(1,?) ON CONFLICT(id) DO UPDATE SET document=excluded.document",json.encodeToString(value));audit(c,actor,"SETTINGS") };cached=null;return value}
    fun audit(c:Connection,actor:String,action:String){c.exec("INSERT INTO audit(actor,action,at) VALUES(?,?,?)",db.hash(actor),action,now())}
    internal fun add(c:Connection,at:Long,kind:String,tier:String="UNKNOWN",channel:String="SERVER",version:String="UNKNOWN",server:String="UNKNOWN",source:String="BACKEND",count:Long=1,bytes:Long=0,upload:Long=0,download:Long=0,duration:Long=0) {
        c.exec("""INSERT INTO hourly VALUES(?,?,?,?,?,?,?,?,?,?,?,?) ON CONFLICT(hour,kind,tier,channel,version,server,source) DO UPDATE SET count=count+excluded.count,bytes=bytes+excluded.bytes,upload=upload+excluded.upload,download=download+excluded.download,duration=duration+excluded.duration""",at/3_600_000*3_600_000,kind,tier,channel,version,server,source,count,bytes,upload,download,duration)
    }
    fun ingest(installation:String,user:String?,batch:EventBatch):Ingested {
        require(batch.consent && batch.events.size in 1..64 && batch.channel in setOf("ANDROID_DIRECT","ANDROID_PLAY") && batch.versionCode>0 && batch.androidSdk in 26..100)
        val time=now()
        batch.events.forEach { e->require(e.id.matches(ID) && e.kind in KINDS && e.tier in setOf("FREE","FREEMIUM","PREMIUM") && e.at in time-7*DAY..time+300_000 && e.durationSeconds in 0..604800 && (e.sessionId==null || e.sessionId.matches(ID)) && (e.serverId==null || e.serverId.matches(Regex("[a-f0-9]{32,64}"))) && listOfNotNull(e.uploadBytes,e.downloadBytes).all { it in 0..10_000_000_000_000 }) }
        val policy=settings();if(!policy.enabled)return Ingested(0,0)
        val actor=db.hash("installation:$installation");val subject=user?.let {db.hash("account:$it")}
        val accepted=db.tx { c->
            // A possession credential is rate-limited per minute, independently from account/VPN APIs.
            val minute=time/60_000
            val key=actor
            val calls=c.rows("SELECT count FROM ingest_limits WHERE actor=? AND minute=?",key,minute){it.getInt(1)}.singleOrNull() ?: 0
            if(calls>=8)throw AnalyticsLimitException();c.exec("INSERT INTO ingest_limits VALUES(?,?,?) ON CONFLICT(actor) DO UPDATE SET minute=excluded.minute,count=excluded.count",key,minute,calls+1)
            var count=0
            batch.events.forEach { e->
                if(c.exec("INSERT OR IGNORE INTO events VALUES(?,?,?,?,?)",actor,e.id,e.at,e.kind,e.tier)==0)return@forEach
                count++
                val day=day(e.at)
                c.exec("INSERT INTO actors VALUES(?,?,?,?) ON CONFLICT(actor) DO UPDATE SET first_day=min(first_day,excluded.first_day),last_seen=max(last_seen,excluded.last_seen),user_hash=coalesce(excluded.user_hash,user_hash)",actor,day,time,subject)
                c.exec("INSERT INTO actor_days VALUES(?,?,?) ON CONFLICT(day,actor) DO UPDATE SET user_hash=coalesce(excluded.user_hash,user_hash)",day,actor,subject)
                if(subject!=null)c.exec("INSERT OR IGNORE INTO user_days VALUES(?,?)",day,subject)
                add(c,e.at,e.kind,e.tier,batch.channel,"${batch.versionCode}/SDK${batch.androidSdk}",e.serverId ?: "UNKNOWN",source="CLIENT",duration=if(e.kind=="DISCONNECT")e.durationSeconds else 0)
                if(e.sessionId!=null && e.kind in setOf("CONNECT_SUCCESS","SESSION_TICK","DISCONNECT")) {
                    val sid=db.hash(e.sessionId)
                    // One app installation owns one Android VPN at a time. Late ticks cannot
                    // retire a newer session, and a restored process does not double concurrency.
                    if(e.kind!="DISCONNECT")c.exec("UPDATE sessions SET ended=1 WHERE actor=? AND id!=? AND seen<=?",actor,sid,minOf(e.at,time))
                    c.exec("INSERT INTO sessions(actor,id,tier,server,start,seen,ended,duration,user_hash) VALUES(?,?,?,?,?,?,?,?,?) ON CONFLICT(actor,id) DO UPDATE SET seen=max(seen,excluded.seen),ended=max(ended,excluded.ended),duration=max(duration,excluded.duration),user_hash=coalesce(excluded.user_hash,user_hash)",actor,sid,e.tier,e.serverId ?: "UNKNOWN",e.at-e.durationSeconds*1000,minOf(e.at,time),if(e.kind=="DISCONNECT")1 else 0,e.durationSeconds,subject)
                    listOf("upload" to e.uploadBytes,"download" to e.downloadBytes).forEach { (direction,value)->if(value!=null) {
                        val delta=counter(c,"CLIENT",actor+sid+direction,value,e.at,false,false)
                        if(delta>0)add(c,e.at,"TRAFFIC",e.tier,batch.channel,"${batch.versionCode}/SDK${batch.androidSdk}",e.serverId ?: "UNKNOWN","CLIENT",count=0,bytes=delta,upload=if(direction=="upload")delta else 0,download=if(direction=="download")delta else 0)
                    } }
                }
            }
            val old=c.rows("SELECT value FROM metadata WHERE key='raw_count'"){it.getString(1).toLong()}.single()
            if(old+count>policy.maxRawEvents)throw AnalyticsLimitException()
            c.exec("UPDATE metadata SET value=? WHERE key='raw_count'",(old+count).toString())
            count
        };cached=null;return Ingested(accepted,batch.events.size-accepted)
    }
    /** Ignore late/duplicate samples. Provider resets require two increasing lower samples. */
    internal fun counter(c:Connection,source:String,id:String,value:Long,at:Long,provider:Boolean,baseline:Boolean=true):Long {
        require(value>=0)
        val old=c.rows("SELECT value,at,pending FROM counters WHERE source=? AND id=?",source,id){Triple(it.getLong(1),it.getLong(2),it.nullLong("pending"))}.singleOrNull()
        if(old==null){c.exec("INSERT INTO counters VALUES(?,?,?,?,NULL)",source,id,value,at);return if(baseline)0 else value}
        if(at<=old.second)return 0
        var delta=0L;var next=old.first;var pending:Long?=null
        if(value>=old.first){delta=value-old.first;next=value}
        else if(provider){if(old.third!=null && value>=old.third!!){delta=value;next=value}else pending=value}
        c.exec("UPDATE counters SET value=?,at=?,pending=? WHERE source=? AND id=?",next,at,pending,source,id)
        return delta
    }
    fun sourceSnapshot(snapshot:SourceSnapshot){db.tx {c->c.exec("INSERT INTO source_snapshot VALUES(1,?,?) ON CONFLICT(id) DO UPDATE SET document=excluded.document,at=excluded.at",json.encodeToString(snapshot),snapshot.at)};cached=null}
    fun providerCounter(id:String,value:Long,at:Long,tier:String){db.tx {c->val bytes=counter(c,"PROVIDER_$tier",db.hash(id),value,at,true);if(bytes>0)add(c,at,"TRAFFIC",tier,source="PROVIDER_$tier",count=0,bytes=bytes)};cached=null}
    fun importFact(source:String,id:String,kind:String,at:Long,count:Long=1,bytes:Long=0) {db.tx {c->if(c.exec("INSERT OR IGNORE INTO imports VALUES(?,?,?)",source,db.hash(id),at)==1)add(c,at,kind,"FREEMIUM",source=source,count=count,bytes=bytes)};cached=null}
    fun ledger(value:LedgerEntry,actor:String):LedgerEntry {
        require(value.id.matches(ID) && value.kind in setOf("MANUAL_REVENUE","MANUAL_COST") && value.currency==settings().currency && value.amountMicros in 0..1_000_000_000_000 && LocalDate.parse(value.day).isAfter(LocalDate.of(2000,1,1)))
        db.tx {c->val old=c.rows("SELECT day,amount_micros,kind,currency FROM ledger WHERE id=?",value.id){listOf(it.getString(1),it.getLong(2).toString(),it.getString(3),it.getString(4))}.singleOrNull();require(old==null || old==listOf(value.day,value.amountMicros.toString(),value.kind,value.currency));c.exec("INSERT OR IGNORE INTO ledger VALUES(?,?,?,?,?,?)",value.id,value.day,value.amountMicros,value.kind,value.currency,now());audit(c,actor,"MANUAL_LEDGER")};cached=null;return value
    }
    fun prune(){val s=settings();db.tx {c->c.exec("DELETE FROM events WHERE at<?",now()-s.rawRetentionDays*DAY);c.exec("UPDATE metadata SET value=(SELECT cast(count(*) AS TEXT) FROM events) WHERE key='raw_count'");c.exec("DELETE FROM sessions WHERE seen<?",now()-s.rawRetentionDays*DAY);c.exec("DELETE FROM hourly WHERE hour<?",now()-s.aggregateRetentionDays*DAY);c.exec("DELETE FROM actor_days WHERE day<?",day(now()-s.aggregateRetentionDays*DAY));c.exec("DELETE FROM user_days WHERE day<?",day(now()-s.aggregateRetentionDays*DAY));c.exec("DELETE FROM ingest_limits WHERE minute<?",now()/60_000-1440);c.exec("DELETE FROM imports WHERE at<?",now()-s.aggregateRetentionDays*DAY);c.exec("DELETE FROM actors WHERE last_seen<?",now()-s.aggregateRetentionDays*DAY);c.exec("DELETE FROM counters WHERE at<?",now()-s.aggregateRetentionDays*DAY);c.exec("DELETE FROM audit WHERE at<?",now()-365*DAY)};cached=null}
    fun page(from:String,to:String,dimension:String,query:String,sort:String,offset:Int,limit:Int):AnalyticsPage {
        require(dimension in setOf("server","tier","channel","version") && offset>=0 && offset<=100000 && limit in 1..100 && query.length<=100 && sort in setOf("sessions","bytes"))
        val range=range(from,to);return db.tx {c->
            val rows=c.rows("SELECT $dimension label,sum(CASE WHEN kind='CONNECT_SUCCESS' THEN count ELSE 0 END) n,sum(CASE WHEN kind='TRAFFIC' THEN bytes ELSE 0 END) b FROM hourly WHERE hour>=? AND hour<? GROUP BY $dimension HAVING instr(lower($dimension),lower(?))>0 ORDER BY ${if(sort=="bytes")"b" else "n"} DESC,label LIMIT ? OFFSET ?",range.first,range.second,query,limit,offset){Breakdown(it.getString(1),it.getLong(2),it.getLong(3))}
            val active=if(dimension=="server")c.rows("SELECT server,count(*) FROM sessions WHERE ended=0 AND seen>? GROUP BY server",now()-150_000){it.getString(1) to it.getLong(2)}.toMap() else emptyMap()
            val total=c.rows("SELECT count(DISTINCT $dimension) FROM hourly WHERE hour>=? AND hour<? AND instr(lower($dimension),lower(?))>0",range.first,range.second,query){it.getInt(1)}.single()
            AnalyticsPage(rows.map {it.copy(active=active[it.label] ?: 0)},total,offset,limit)
        }
    }
    fun report(from:String,to:String):AnalyticsReport {
        val key="$from/$to";cached?.takeIf {it.first==key && now()-it.second.first in 0..15_000}?.let {return it.second.second}
        val started=System.nanoTime();val range=range(from,to);val duration=range.second-range.first
        val settings=settings()
        val report=db.tx {c->
            val snapshot=c.rows("SELECT document FROM source_snapshot WHERE id=1"){json.decodeFromString<SourceSnapshot>(it.getString(1))}.singleOrNull()
            val imported=c.rows("SELECT EXISTS(SELECT 1 FROM imports)"){it.getBoolean(1)}.single()
            fun metrics(start:Long,end:Long):Map<String,Metric> {
                val counts=c.rows("SELECT kind,sum(count),sum(bytes),sum(upload),sum(download),sum(duration) FROM hourly WHERE hour>=? AND hour<? GROUP BY kind",start,end){it.getString(1) to longArrayOf(it.getLong(2),it.getLong(3),it.getLong(4),it.getLong(5),it.getLong(6))}.toMap()
                fun n(kind:String)=counts[kind]?.get(0) ?: 0L
                fun m(value:Number?,source:String,description:String,status:String=if(value==null)"UNAVAILABLE" else "OBSERVED")=Metric(value?.toDouble(),source,status,description)
                val first=day(start);val last=day(end-1)
                fun unique(days:Long,users:Boolean=false)=c.rows("SELECT count(DISTINCT ${if(users)"user_hash" else "actor"}) FROM ${if(users)"user_days" else "actor_days"} WHERE day>=? AND day<=?",day(end-days*DAY),last){it.getLong(1)}.single()
                val events=c.rows("SELECT count(DISTINCT actor) FROM actor_days WHERE day>=? AND day<=?",first,last){it.getLong(1)}.single()
                val connected=c.rows("SELECT count(*),count(DISTINCT s.actor),count(DISTINCT s.user_hash) FROM sessions s WHERE ended=0 AND seen>?",now()-150_000){longArrayOf(it.getLong(1),it.getLong(2),it.getLong(3))}.single()
                val traffic=c.rows("SELECT source,sum(bytes) FROM hourly WHERE hour>=? AND hour<? AND kind='TRAFFIC' GROUP BY source",start,end){it.getString(1) to it.getLong(2)}.toMap()
                val ledger=c.rows("SELECT kind,sum(amount_micros) FROM ledger WHERE day>=? AND day<=? AND currency=? GROUP BY kind",first,last,settings.currency){it.getString(1) to it.getLong(2)}.toMap()
                return buildMap {
                    put("registered_users",m(snapshot?.registered,"SPD_ACCOUNT_DATABASE","Registered SPD account records; not installations or people",if(snapshot==null)"UNAVAILABLE" else "SNAPSHOT"))
                    put("new_users",m(snapshot?.newByDay?.filterKeys {it>=first && it<=last}?.values?.sum(),"SPD_ACCOUNT_DATABASE","Account creation dates, not app installations"))
                    put("active_premium",m(snapshot?.activePremium,"SPD_ACCOUNT_POLICY","Not disabled and unexpired SPD subscriptions; not proof of a live VPN"))
                    put("expired_premium",m(snapshot?.expiredPremium,"SPD_ACCOUNT_POLICY","Expired SPD account expiration policy"))
                    put("expiring_premium",m(snapshot?.expiringPremium,"SPD_ACCOUNT_POLICY","Non-disabled subscriptions expiring within the next seven days"))
                    put("provider_counter_snapshot",m(snapshot?.takeIf {it.providerObservedAccounts>0}?.providerObservedBytes,"CACHED_PASARGUARD","Current cached combined counters; NOT period traffic",if(snapshot==null)"UNAVAILABLE" else "PARTIAL_SNAPSHOT"))
                    put("active_installations",m(events,"OPT_IN_CLIENT","Distinct anonymous installation credentials active in selected UTC dates"))
                    for(d in listOf(1L,7L,30L)){put("${d}d_active_installations",m(unique(d),"OPT_IN_CLIENT","Distinct installations ending on selected end date; devices can be reinstalled"));put("${d}d_active_users",m(unique(d,true),"AUTHENTICATED_OPT_IN_CLIENT","Distinct verified SPD accounts; anonymous activity excluded","PARTIAL"))}
                    put("connected_sessions",m(connected[0],"CLIENT_TTL","Current reported sessions with heartbeat within 150 seconds; NOT provider-confirmed live connections"))
                    put("connected_installations",m(connected[1],"CLIENT_TTL","Distinct reported connected installation credentials"))
                    put("connected_users",m(connected[2],"CLIENT_TTL","Verified account-linked reported sessions only","PARTIAL"))
                    put("connection_successes",m(n("CONNECT_SUCCESS"),"OPT_IN_CLIENT","Client-reported connected state; not provider-confirmed usable internet"))
                    put("connection_failures",m(n("CONNECT_FAILURE"),"OPT_IN_CLIENT","Client-reported failed attempts"))
                    put("connection_success_rate",m(if(n("CONNECT_SUCCESS")+n("CONNECT_FAILURE")>0)100.0*n("CONNECT_SUCCESS")/(n("CONNECT_SUCCESS")+n("CONNECT_FAILURE")) else null,"OPT_IN_CLIENT","Successes / (successes + failures); pending attempts excluded"))
                    put("session_duration_seconds",m(if(n("DISCONNECT")>0)counts["DISCONNECT"]!![4].toDouble()/n("DISCONNECT") else null,"OPT_IN_CLIENT","Mean duration of observed completed sessions; process death may omit disconnect"))
                    put("observed_client_bytes",m(traffic["CLIENT"],"OPT_IN_CLIENT_COUNTERS","Observed cumulative client counter deltas, not global Free provider traffic"))
                    put("observed_provider_bytes",m(traffic.filterKeys {it.startsWith("PROVIDER_")}.values.sum().takeIf {traffic.keys.any {key->key.startsWith("PROVIDER_")} || (snapshot?.providerObservedAccounts ?: 0)>0 || snapshot?.freemiumUsed!=null},"CACHED_PROVIDER_DELTAS","Provider observation deltas after baseline; delayed samples assigned to observation day","PARTIAL"))
                    put("upload_bytes",m(counts["TRAFFIC"]?.get(2)?.takeIf {traffic.containsKey("CLIENT")},"CLIENT_COUNTERS_ONLY","Client-observed uploads where a meter is supplied; provider split unavailable","PARTIAL"))
                    put("download_bytes",m(counts["TRAFFIC"]?.get(3)?.takeIf {traffic.containsKey("CLIENT")},"CLIENT_COUNTERS_ONLY","Client-observed downloads where a meter is supplied; provider split unavailable","PARTIAL"))
                    for(kind in listOf("REWARD_REQUEST","REWARD_LOAD","REWARD_IMPRESSION","REWARD_FAILURE","REWARD_COMPLETION"))put(kind.lowercase(),m(n(kind),"OPT_IN_AD_SDK_CALLBACK","Client-reported callback; cannot grant or verify rewards"))
                    for(kind in listOf("FM_START","FM_REWARD","FM_REWARDED_SESSION","FM_OFFER","FM_GRANTED","SSV_INVALID","SSV_SETUP","SSV_VALID","SSV_APPLY_FAILED","SSV_REPLAY"))put(kind.lowercase(),m(if(imported || kind.startsWith("SSV")) n(kind) else null,"BACKEND_FREEMIUM","Retained authoritative source observations; coverage is finite"))
                    put("temporary_to_rewarded_rate",m(if(n("FM_START")>0)100.0*n("FM_REWARDED_SESSION")/n("FM_START") else null,"BACKEND_FREEMIUM","Distinct retained sessions with at least one verified reward / retained temporary starts"))
                    put("expiration_reasons",m(null,"SOURCE_HISTORY_UNAVAILABLE","Existing STOPPED state does not distinguish user stop from time/traffic expiration"))
                    put("avg_bandwidth_per_rewarded_session",m(if((snapshot?.freemiumRewardedCount ?: 0)>0)snapshot!!.freemiumRewardedUsed!!.toDouble()/snapshot.freemiumRewardedCount!! else null,"RETAINED_FREEMIUM_SNAPSHOT","Retained rewarded sessions mean combined used bytes including their trial; NOT selected-period traffic or grant-attributed bytes","PARTIAL_SNAPSHOT"))
                    put("freemium_consumed_snapshot",m(snapshot?.freemiumUsed,"RETAINED_FREEMIUM_SNAPSHOT","Current provider-observed consumption of retained Freemium sessions; not all-time traffic","PARTIAL_SNAPSHOT"))
                    for(reason in listOf("USER","TIME","TRAFFIC","DISABLED"))put("fm_stop_${reason.lowercase()}",m(n("FM_STOP_$reason"),"CONFIRMED_PROVIDER_POLICY","Recorded provider revocation/limit application reason since instrumentation; not proof of established-stream closure"))
                    put("reward_conversion_rate",m(if(n("REWARD_REQUEST")>0)100.0*n("REWARD_IMPRESSION")/n("REWARD_REQUEST") else null,"OPT_IN_CLIENT","Observed impressions / requests; SDK sample, not entitlement success"))
                    put("reward_completion_rate",m(if(n("REWARD_IMPRESSION")>0)100.0*n("REWARD_COMPLETION")/n("REWARD_IMPRESSION") else null,"OPT_IN_CLIENT","Completion callbacks / impressions; sampled client callbacks"))
                    put("verified_rewards",m(n("FM_REWARD"),"SIGNED_SSV_TRANSACTIONS","Deduplicated committed reward transaction records, not client completion"))
                    put("granted_bytes",m(counts["FM_GRANTED"]?.get(1),"BACKEND_FREEMIUM","Sum of actual committed grants, including renewals"))
                    put("freemium_to_premium",m(null,"UNAVAILABLE_IDENTITY_LINK","Anonymous Freemium is not fingerprinted or joined to Premium people"))
                    put("free_provider_total_bytes",m(null,"UNAVAILABLE_EXTERNAL_PROVIDER","No claim to total externally hosted VPN Gate traffic"))
                    put("premium_verified_revenue",m(null,"NO_PAYMENT_RECEIPTS","Plan prices and account creation are not payment records"))
                    put("admob_revenue",m(null,"ADMOB_OAUTH_NOT_CONFIGURED","Publisher reporting is unavailable; no estimated per-impression income is fabricated"))
                    put("manual_revenue_micros",m(ledger["MANUAL_REVENUE"],"MANUAL_LEDGER","Manually entered, not verified payment revenue","MANUAL"))
                    val clientFree=c.rows("SELECT coalesce(sum(bytes),0) FROM hourly WHERE hour>=? AND hour<? AND source='CLIENT' AND tier='FREE' AND kind='TRAFFIC'",start,end){it.getLong(1)}.single()
                    val cost=cost(start,end,clientFree+traffic.filterKeys {it.startsWith("PROVIDER_")}.values.sum(),settings)+(ledger["MANUAL_COST"] ?: 0)
                    val configuredCost=settings.costsConfigured || settings.bandwidthCostMicrosPerGb>0 || settings.monthlyFixedCostMicros>0
                    put("estimated_cost_micros",m(cost.takeIf {configuredCost},"CONFIGURED_COST_MODEL","Observed bandwidth / decimal GB plus prorated monthly fixed costs and manual costs","ESTIMATED"))
                    put("estimated_net_micros",m(ledger["MANUAL_REVENUE"]?.minus(cost)?.takeIf {configuredCost},"MANUAL_MINUS_ESTIMATED","Manual receipts less observed-traffic model; NOT actual profit","ESTIMATED"))
                    put("cost_per_reward_micros",m(if(n("FM_REWARD")>0 && traffic["PROVIDER_FREEMIUM"]!=null && configuredCost)traffic.getValue("PROVIDER_FREEMIUM")*settings.bandwidthCostMicrosPerGb.toDouble()/1e9/n("FM_REWARD") else null,"PARTIAL_BANDWIDTH_COST","Observed Freemium traffic cost / verified grants, excluding fixed overhead","ESTIMATED"))
                    for(d in listOf(1L,7L,30L)) {
                        val cutoff=LocalDate.parse(last).minusDays(d).toString()
                        val eligible=c.rows("SELECT count(*) FROM actors WHERE first_day>=? AND first_day<=?",first,cutoff){it.getLong(1)}.single()
                        val returned=c.rows("SELECT count(*) FROM actors a WHERE a.first_day>=? AND a.first_day<=? AND EXISTS(SELECT 1 FROM actor_days d WHERE d.actor=a.actor AND d.day=date(a.first_day,?))",first,cutoff,"+$d days"){it.getLong(1)}.single()
                        put("retention_d$d",m(if(eligible>0)100.0*returned/eligible else null,"FIRST_OBSERVED_INSTALLATION_COHORT","Exact UTC D$d return; mature first-observed cohorts only; not acquisition retention"))
                    }
                }
            }
            val current=metrics(range.first,range.second);val previous=metrics(range.first-duration,range.first).mapValues { (key,value)-> if(key in setOf("registered_users","active_premium","expired_premium","expiring_premium","provider_counter_snapshot","connected_sessions","connected_users","connected_installations")) value.copy(value=null,status="NO_HISTORICAL_SNAPSHOT") else value }
            val daily=c.rows("SELECT hour/86400000,sum(count),sum(CASE WHEN kind='CONNECT_SUCCESS' THEN count ELSE 0 END),sum(CASE WHEN kind='CONNECT_FAILURE' THEN count ELSE 0 END),sum(CASE WHEN source='CLIENT' AND kind='TRAFFIC' THEN bytes ELSE 0 END),sum(CASE WHEN source LIKE 'PROVIDER_%' AND kind='TRAFFIC' THEN bytes ELSE 0 END),sum(CASE WHEN kind='FM_REWARD' THEN count ELSE 0 END),sum(CASE WHEN source='CLIENT' AND tier='FREE' AND kind='TRAFFIC' THEN bytes ELSE 0 END) FROM hourly WHERE hour>=? AND hour<? GROUP BY hour/86400000",range.first,range.second){it.getLong(1) to longArrayOf(it.getLong(2),it.getLong(3),it.getLong(4),it.getLong(5),it.getLong(6),it.getLong(7),it.getLong(8))}.toMap()
            val activityDays=c.rows("SELECT day,count(*) FROM actor_days WHERE day>=? AND day<=? GROUP BY day",from,to){it.getString(1) to it.getLong(2)}.toMap()
            val ledgerDays=c.rows("SELECT day,sum(amount_micros) FROM ledger WHERE day>=? AND day<=? AND currency=? AND kind='MANUAL_REVENUE' GROUP BY day",from,to,settings.currency){it.getString(1) to it.getLong(2)}.toMap()
            val costDays=c.rows("SELECT day,sum(amount_micros) FROM ledger WHERE day>=? AND day<=? AND currency=? AND kind='MANUAL_COST' GROUP BY day",from,to,settings.currency){it.getString(1) to it.getLong(2)}.toMap()
            val series=generateSequence(LocalDate.parse(from)){it.plusDays(1)}.takeWhile {it<=LocalDate.parse(to)}.map { date->val start=date.atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli();val values=daily[start/DAY] ?: LongArray(7)
                val money=ledgerDays[date.toString()] ?: 0L
                SeriesPoint(date.toString(),values[0],values[1],values[2],values[3],values[4],values[5],money,cost(start,start+DAY,values[6]+values[4],settings)+(costDays[date.toString()] ?: 0),snapshot?.newByDay?.get(date.toString()) ?: 0,activityDays[date.toString()] ?: 0) }.toList()
            val activeServers=c.rows("SELECT server,count(*) FROM sessions WHERE ended=0 AND seen>? GROUP BY server",now()-150_000){it.getString(1) to it.getLong(2)}.toMap()
            val breakdown=listOf("tier","channel","version","server").associateWith {dimension->c.rows("SELECT $dimension,sum(CASE WHEN kind='CONNECT_SUCCESS' THEN count ELSE 0 END),sum(CASE WHEN kind='TRAFFIC' THEN bytes ELSE 0 END) FROM hourly WHERE hour>=? AND hour<? GROUP BY $dimension ORDER BY sum(count) DESC LIMIT 100",range.first,range.second){Breakdown(it.getString(1),it.getLong(2),it.getLong(3),if(dimension=="server")activeServers[it.getString(1)] ?: 0 else 0)}}
            AnalyticsReport(from,to,coverageStart=c.rows("SELECT value FROM metadata WHERE key='coverage'"){it.getString(1).toLong()}.single(),generatedAt=now(),metrics=current,previous=previous,series=series,breakdown=breakdown,settings=settings,integrations=mapOf("admob" to "UNAVAILABLE_OAUTH_REPORT_ACCESS","payments" to "UNAVAILABLE_NO_VERIFIED_RECEIPTS","ga4" to "EXISTING_OPERATIONS_ENDPOINT","provider" to "CACHED_OBSERVATIONS_NO_NEW_POLLING"),queryMillis=(System.nanoTime()-started)/1e6,sourceSnapshotAt=snapshot?.at,retainedFrom=c.rows("SELECT min(hour) FROM hourly"){it.nullLong("min(hour)")}.single())
        };cached=key to(now() to report);return report
    }
    private fun cost(start:Long,end:Long,bytes:Long,s:AnalyticsSettings):Long {
        val variable=java.math.BigDecimal(bytes).multiply(java.math.BigDecimal(s.bandwidthCostMicrosPerGb)).divide(java.math.BigDecimal(1_000_000_000),0,java.math.RoundingMode.HALF_UP).longValueExact()
        var fixed=0.0;var date=Instant.ofEpochMilli(start).atOffset(ZoneOffset.UTC).toLocalDate();val last=Instant.ofEpochMilli(end-1).atOffset(ZoneOffset.UTC).toLocalDate()
        while(date<=last){fixed+=s.monthlyFixedCostMicros.toDouble()/date.lengthOfMonth();date=date.plusDays(1)}
        return variable+fixed.roundToLong()
    }
    companion object {
        const val DAY=86_400_000L
        val ID=Regex("[A-Za-z0-9_-]{8,128}")
        val KINDS=setOf("APP_OPEN","CONNECT_ATTEMPT","CONNECT_SUCCESS","CONNECT_FAILURE","DISCONNECT","SESSION_TICK","REWARD_REQUEST","REWARD_LOAD","REWARD_IMPRESSION","REWARD_FAILURE","REWARD_COMPLETION")
        fun day(at:Long)=Instant.ofEpochMilli(at).atOffset(ZoneOffset.UTC).toLocalDate().toString()
        fun range(from:String,to:String):Pair<Long,Long>{val a=LocalDate.parse(from);val b=LocalDate.parse(to);require(!b.isBefore(a) && java.time.temporal.ChronoUnit.DAYS.between(a,b)<1825);return a.atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli() to b.plusDays(1).atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli()}
    }
}
