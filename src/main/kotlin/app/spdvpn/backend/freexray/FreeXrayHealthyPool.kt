package app.spdvpn.backend.freexray

import java.sql.Connection
import kotlinx.serialization.Serializable

@Serializable data class HealthyPoolStats(
    val capacity:Int,val refillThreshold:Int,val discovering:Boolean,
    val healthy:Int,val retained:Int,val quarantined:Int,val confirmedFailures:Int,
    val clientVerified:Int,val queuedRechecks:Int,
)

/** Persisted endpoint membership, independent of the public ten-server shortlist. */
internal class FreeXrayHealthyPool(private val catalog:FreeXrayCatalog) {
    fun reconcile(db:Connection,now:Long):HealthyPoolStats = with(catalog) {
        val settings=db.readSettings()
        // Never prolong source validity or override withdrawal, publication or revision gates.
        db.update("""DELETE FROM healthy_pool WHERE NOT EXISTS (
            SELECT 1 FROM source_profiles p JOIN sources s ON s.id=p.source_id
            WHERE p.endpoint_id=healthy_pool.endpoint_id AND p.source_id=healthy_pool.source_id
            AND p.revision=healthy_pool.revision AND p.present=1 AND p.expires_at>?
            AND s.state='APPROVED' AND s.publication_enabled=1
            AND NOT EXISTS (SELECT 1 FROM source_profiles other JOIN sources owner ON owner.id=other.source_id
              WHERE other.endpoint_id=p.endpoint_id AND other.present=1 AND other.expires_at>?
              AND owner.state='APPROVED' AND other.content_fingerprint<>p.content_fingerprint))""",now,now)
        val qualified=db.eligibleRows(now,publication=settings)
        var eligible=db.eligibleRows(now,publication=settings,poolMode=1).associateBy{it.endpoint}
        val evidence=clientHealth.signals(db,now).associateBy{it.endpointId to it.revision}
        val members=db.rows("SELECT endpoint_id FROM healthy_pool WHERE failures<2"){it.getString(1)}
        members.filter{it !in eligible}.forEach { id ->
            db.update("UPDATE healthy_pool SET state='QUARANTINED',changed_at=? WHERE endpoint_id=? AND state='HEALTHY'",now,id)
        }
        // Capacity reductions keep the strongest existing members; no churn at equal capacity.
        if(members.size>settings.poolCapacity) {
            members.sortedWith(compareByDescending<String>{ id->eligible[id]?.let{evidence[id to it.revision]?.clientVerified}==true }
                .thenByDescending{eligible[it]?.score ?: 0}.thenBy{it}).drop(settings.poolCapacity).forEach {
                db.update("DELETE FROM healthy_pool WHERE endpoint_id=?",it)
            }
        }
        var occupied=db.rows("SELECT count(*) FROM healthy_pool WHERE failures<2"){it.getInt(1)}.single()
        val previous=db.rows("SELECT discovering FROM healthy_pool_control WHERE id=1"){it.getInt(1)==1}.single()
        val healthyBefore=db.rows("SELECT endpoint_id FROM healthy_pool WHERE state='HEALTHY' AND failures=0"){it.getString(1)}.count{it in eligible}
        val admit=previous || healthyBefore<settings.poolRefillThreshold
        // Adopt pre-upgrade qualified rows, and admit newly passed probes. Existing members are never
        // rotated out merely because a different server has a better score or client evidence.
        val ranked=qualified.sortedWith(compareByDescending<FreeXrayCatalog.CandidateRow>{evidence[it.endpoint to it.revision]?.clientVerified==true}
            .thenByDescending{it.score}.thenBy{it.endpoint})
        for(row in if(admit)ranked else emptyList()) {
            if(occupied>=settings.poolCapacity)break
            val existing=db.rows("SELECT failures FROM healthy_pool WHERE endpoint_id=?",row.endpoint){it.getInt(1)}.singleOrNull()
            if(existing!=null)continue
            db.update("INSERT INTO healthy_pool VALUES(?,?,?,?,'HEALTHY',0,?)",row.endpoint,row.source,row.revision,now,now)
            occupied++
        }
        eligible=db.eligibleRows(now,publication=settings,poolMode=1).associateBy{it.endpoint}
        val healthy=db.rows("SELECT endpoint_id FROM healthy_pool WHERE state='HEALTHY' AND failures=0"){it.getString(1)}.filter{it in eligible}
        val discovering=when{healthy.size>=settings.poolCapacity->false;healthy.size<settings.poolRefillThreshold->true;else->previous}
        db.update("UPDATE healthy_pool_control SET discovering=? WHERE id=1",if(discovering)1 else 0)
        val quarantine=db.rows("SELECT count(*) FROM healthy_pool WHERE state='QUARANTINED' AND failures<2"){it.getInt(1)}.single()
        val confirmed=db.rows("SELECT count(*) FROM healthy_pool WHERE failures>=2"){it.getInt(1)}.single()
        val due=db.rows("SELECT count(*) FROM healthy_pool hp JOIN candidate_queue q ON q.endpoint_id=hp.endpoint_id AND q.source_id=hp.source_id AND q.revision=hp.revision WHERE hp.failures<2 AND q.next_due<=? AND q.lease_until<=?",now,now){it.getInt(1)}.single()
        HealthyPoolStats(settings.poolCapacity,settings.poolRefillThreshold,discovering,healthy.size,occupied,quarantine,confirmed,
            healthy.count{id->eligible[id]?.let{evidence[id to it.revision]?.clientVerified}==true},due)
    }

    fun record(db:Connection,c:FreeXrayCandidate,passed:Boolean,infrastructure:Boolean,now:Long) {
        if(infrastructure)return // Benchmark outages do not accuse a relay or extend health freshness.
        if(passed) {
            // A new server is admitted only by reconciliation of independently qualified rows.
            db.update("UPDATE healthy_pool SET state='HEALTHY',failures=0,changed_at=? WHERE endpoint_id=? AND source_id=? AND revision=?",now,c.endpointId,c.sourceId,c.revision)
        } else {
            // A probe round already includes the existing retry. Two separate failed rounds are
            // required to release a retained slot. Client reports never call this method.
            db.update("UPDATE healthy_pool SET state='QUARANTINED',failures=min(failures+1,2),changed_at=? WHERE endpoint_id=? AND source_id=? AND revision=?",now,c.endpointId,c.sourceId,c.revision)
        }
        reconcile(db,now)
    }
}
