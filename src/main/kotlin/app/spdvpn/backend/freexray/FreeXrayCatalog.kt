package app.spdvpn.backend.freexray

import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.nio.file.Files
import java.nio.file.Path
import java.security.SecureRandom
import java.sql.Connection
import java.sql.DriverManager
import java.sql.PreparedStatement
import java.sql.ResultSet
import java.util.Base64
import java.util.UUID
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

@Serializable
data class FreeXraySourceDraft(val name: String, val url: String, val permissionEvidence: String, val ttlMinutes: Int = 60, val publicationEnabled: Boolean = true, val collectionEnabled: Boolean = true, val probingEnabled: Boolean = true)

@Serializable
enum class SourceState { PENDING, APPROVED, PAUSED, WITHDRAWN }

@Serializable
data class FreeXraySourceView(
    val id: String, val name: String, val state: SourceState, val host: String,
    val permissionEvidence: String,
    val lastFetchAt: Long?, val lastSuccessAt: Long?, val rejectedCount: Int, val activeProfiles: Int,
    val publicationEnabled: Boolean = true,
    val collectionEnabled: Boolean = true, val probingEnabled: Boolean = true,
    val acceptedCount: Int = 0, val queuedCount: Int = 0, val qualifiedCount: Int = 0, val publishedCount: Int = 0,
    val nextFetchAt: Long? = null, val fetchStatus: String = "NEVER", val fetchErrorCode: String? = null,
)

internal data class FreeXrayCandidate(
    val endpointId: String, val sourceId: String, val revision: Long, val expiresAt: Long, val profile: RealityProfile,
    val leaseUntil: Long? = null,
    val newCandidate: Boolean = false,
    val countryCode: String? = null,
)

internal data class ApprovedSource(val id: String, val url: String, val epoch: Long, val ttlMs: Long)

class FreeXrayCatalog(
    path: Path, encryptionKey: ByteArray, private val json: Json,
    private val defaultSettings: FreeXraySettings = FreeXraySettings(),
) {
    private val jdbc = "jdbc:sqlite:${path.toAbsolutePath()}"
    private val key = SecretKeySpec(encryptionKey.copyOf().also { require(it.size == 32) }, "AES")
    private val random = SecureRandom()

    private companion object {
        const val APPLICATION_ID = 0x53504458
        val exitCountryCodes = java.util.Locale.getISOCountries().toSet()
    }

    init {
        Files.createDirectories(path.toAbsolutePath().parent)
        tx { db ->
            val version = db.rows("PRAGMA user_version") { it.getInt(1) }.single()
            val applicationId = db.rows("PRAGMA application_id") { it.getInt(1) }.single()
            require((version == 0 && applicationId == 0) || (version in 1..9 && applicationId == APPLICATION_ID))
            if (version == 0) require(db.rows("SELECT count(*) FROM sqlite_master WHERE name NOT LIKE 'sqlite_%'") {
                it.getInt(1)
            }.single() == 0)
            if (version == 0) {
                db.migrate("001_catalog.sql", 1)
                db.createStatement().use { it.execute("PRAGMA application_id=$APPLICATION_ID") }
            }
            if (version < 2) db.migrate("002_probe_health.sql", 2)
            if (version < 3) db.migrate("003_streaming_queue.sql", 3)
            if (version < 4) db.migrate("004_probe_country.sql", 4)
            if (version < 5) db.migrate("005_source_publication.sql", 5)
            if (version < 6) db.migrate("006_source_processing.sql", 6)
            if (version < 7) db.migrate("007_collection_status.sql", 7)
            if (version < 8) db.migrate("008_client_health.sql", 8)
            if (version < 9) db.migrate("009_healthy_pool.sql", 9)
            db.update("DELETE FROM collection_stage WHERE staged_at<?", System.currentTimeMillis() - 5 * 60_000L)
        }
    }

    internal val pool = FreeXrayHealthyPool(this)
    fun poolStats(now: Long) = tx { pool.reconcile(it,now) }

    val clientHealth = FreeXrayClientHealth(this, encryptionKey)

    fun clientHealthViews(now: Long): List<FreeClientHealth> {
        val eligible = published(now).map { it.first.endpointId to it.first.revision }.toSet()
        return clientHealth.signals(now).map { it.copy(serverQualified = (it.endpointId to it.revision) in eligible,
            clientVerified = it.clientVerified && (it.endpointId to it.revision) in eligible) }
    }

    fun create(draft: FreeXraySourceDraft, actor: String, now: Long): String {
        require(draft.name.isNotBlank() && draft.name.length <= 100 && draft.name.none(Char::isISOControl))
        require(draft.permissionEvidence.isNotBlank() && draft.permissionEvidence.length <= 2000)
        require(draft.ttlMinutes in 20..1440)
        return tx { db ->
            require(db.rows("SELECT count(*) FROM sources WHERE state <> 'WITHDRAWN'") { it.getInt(1) }.single() < 25)
            val id = UUID.randomUUID().toString()
            db.update("INSERT INTO sources(id,name,url_secret,permission_evidence,state,ttl_ms,publication_enabled,collection_enabled,probing_enabled) VALUES(?,?,?,?,'PENDING',?,?,?,?)",
                id, draft.name.trim(), seal(draft.url, id), seal(draft.permissionEvidence, "$id:evidence"), draft.ttlMinutes * 60_000L, if (draft.publicationEnabled) 1 else 0, if (draft.collectionEnabled) 1 else 0, if (draft.probingEnabled) 1 else 0)
            db.audit(id, actor, "CREATE", now)
            id
        }
    }

    fun transition(id: String, state: SourceState, actor: String, now: Long): Boolean = tx { db ->
        val current = db.rows("SELECT state FROM sources WHERE id=?", id) { SourceState.valueOf(it.getString(1)) }
            .singleOrNull() ?: return@tx false
        if (current == state) return@tx true
        require(current != SourceState.WITHDRAWN && state != SourceState.PENDING &&
            (state != SourceState.PAUSED || current == SourceState.APPROVED))
        db.update("UPDATE sources SET state=?, approval_epoch=approval_epoch+1 WHERE id=?", state.name, id)
        db.update("UPDATE source_profiles SET present=0,profile_secret='' WHERE source_id=?", id)
        db.audit(id, actor, state.name, now)
        true
    }

    fun setProcessing(id: String, collection: Boolean, probing: Boolean, actor: String, now: Long): Boolean = tx { db ->
        val state = db.rows("SELECT state FROM sources WHERE id=?", id) { SourceState.valueOf(it.getString(1)) }
            .singleOrNull() ?: return@tx false
        require(state != SourceState.WITHDRAWN)
        val collect = if (collection) 1 else 0
        db.update("""UPDATE sources SET collection_enabled=?,probing_enabled=?,
            approval_epoch=approval_epoch+CASE WHEN collection_enabled<>? THEN 1 ELSE 0 END WHERE id=?""",
            collect, if (probing) 1 else 0, collect, id)
        db.audit(id, actor, "PROCESSING_COLLECTION_${collection}_PROBING_${probing}", now)
        true
    }

    fun setPublication(id: String, enabled: Boolean, actor: String, now: Long): Boolean = tx { db ->
        val state = db.rows("SELECT state FROM sources WHERE id=?", id) { SourceState.valueOf(it.getString(1)) }
            .singleOrNull() ?: return@tx false
        require(state != SourceState.WITHDRAWN && (!enabled || state == SourceState.APPROVED))
        db.update("UPDATE sources SET publication_enabled=? WHERE id=?", if (enabled) 1 else 0, id)
        db.audit(id, actor, if (enabled) "PUBLICATION_ENABLED" else "PUBLICATION_DISABLED", now)
        true
    }

    fun fetchRequestStatus(id: String, now: Long): String = tx { db ->
        if (!db.readSettings().xrayCollectionEnabled) return@tx "DISABLED"
        val row = db.rows("SELECT state,collection_enabled,last_fetch_at FROM sources WHERE id=?", id) {
            Triple(it.getString(1), it.getInt(2), it.nullLong("last_fetch_at"))
        }.singleOrNull() ?: return@tx "MISSING"
        val plan=pool.reconcile(db,now)
        when {
            row.first != "APPROVED" -> "NOT_APPROVED"
            row.second != 1 -> "DISABLED"
            !plan.discovering && db.rows("SELECT count(*) FROM healthy_pool WHERE source_id=? AND failures<2",id){it.getInt(1)}.single()==0 -> "POOL_PAUSED"
            row.third != null && now < row.third!! + db.readSettings().collectionIntervalMinutes * 60_000L -> "NOT_DUE"
            else -> "READY"
        }
    }

    internal fun beginFetch(source: ApprovedSource, now: Long, actor: String): Boolean = tx { db ->
        if (!db.readSettings().xrayCollectionEnabled) return@tx false
        val plan=pool.reconcile(db,now)
        if(!plan.discovering && db.rows("SELECT count(*) FROM healthy_pool WHERE source_id=? AND failures<2",source.id){it.getInt(1)}.single()==0)return@tx false
        val cutoff = now - db.readSettings().collectionIntervalMinutes * 60_000L
        val changed = db.update("""UPDATE sources SET last_fetch_at=?,fetch_status='FETCHING',fetch_error_code=NULL
            WHERE id=? AND state='APPROVED' AND collection_enabled=1 AND approval_epoch=?
            AND (last_fetch_at IS NULL OR last_fetch_at<=?)""", now, source.id, source.epoch, cutoff)
        if (changed > 0) db.audit(source.id, actor, "FETCH_STARTED", now)
        changed > 0
    }

    fun sources(now: Long): List<FreeXraySourceView> = tx { db ->
        val plan=pool.reconcile(db,now)
        val retainedSources=db.rows("SELECT DISTINCT source_id FROM healthy_pool WHERE failures<2"){it.getString(1)}.toSet()
        val settings = db.readSettings()
        val metrics = db.rows("""
            SELECT p.source_id,
             sum(CASE WHEN q.revision=p.revision AND q.next_due<=? AND q.lease_until<=? AND s.probing_enabled=1 THEN 1 ELSE 0 END) queued,
             sum(CASE WHEN h.revision=p.revision AND h.valid_until>? AND h.score>0 AND h.latency_ms BETWEEN 1 AND ?
               AND h.bytes_per_second>=? AND h.successful_samples=3 THEN 1 ELSE 0 END) qualified
            FROM source_profiles p JOIN sources s ON s.id=p.source_id
            LEFT JOIN candidate_queue q ON q.source_id=p.source_id AND q.endpoint_id=p.endpoint_id
            LEFT JOIN probe_health h ON h.source_id=p.source_id AND h.endpoint_id=p.endpoint_id
            WHERE s.state='APPROVED' AND p.present=1 AND p.expires_at>?
            AND NOT EXISTS (SELECT 1 FROM source_profiles other JOIN sources owner ON owner.id=other.source_id
              WHERE other.endpoint_id=p.endpoint_id AND other.present=1 AND other.expires_at>?
              AND owner.state='APPROVED' AND other.content_fingerprint<>p.content_fingerprint)
            GROUP BY p.source_id
        """.trimIndent(), now, now, now, settings.maxLatencyMs, settings.minDownloadBytesPerSecond, now, now) {
            it.getString(1) to (it.getInt(2) to it.getInt(3))
        }.toMap()
        val signals = clientHealth.signals(db,now).associateBy { it.endpointId to it.revision }
        val published = diverseFreeShortlist(db.eligibleRows(now, limit=500, publication=settings,poolMode=1).map {
            candidate(it) to (it.score + (signals[it.endpoint to it.revision]?.rankingAdjustment ?: 0)).coerceIn(1,100)
        }).groupingBy { it.first.sourceId }.eachCount()
        db.rows("""
            SELECT s.*, (SELECT count(*) FROM source_profiles p WHERE p.source_id=s.id AND p.present=1 AND p.expires_at>?) AS active
            FROM sources s WHERE s.state <> 'WITHDRAWN' ORDER BY s.name,s.id
        """.trimIndent(), now) {
            val id = it.getString("id")
            val active = it.getString("state") == "APPROVED" && it.getInt("collection_enabled") == 1
            val last = it.nullLong("last_fetch_at")
            val status = it.getString("fetch_status").let { value ->
                if (value == "FETCHING" && last != null && now-last>60_000) "INTERRUPTED" else value
            }
            FreeXraySourceView(id, it.getString("name"), SourceState.valueOf(it.getString("state")),
                java.net.URI(open(it.getString("url_secret"), id)).host,
                open(it.getString("permission_evidence"), "$id:evidence"),
                last, it.nullLong("last_success_at"), it.getInt("rejected_count"), it.getInt("active"),
                it.getInt("publication_enabled") == 1, it.getInt("collection_enabled") == 1, it.getInt("probing_enabled") == 1,
                it.getInt("accepted_count"), metrics[id]?.first ?: 0, metrics[id]?.second ?: 0, published[id] ?: 0,
                if (active && (plan.discovering || id in retainedSources)) last?.plus(settings.collectionIntervalMinutes*60_000L) ?: now else null,
                status, it.getString("fetch_error_code"))
        }
    }

    internal fun approved(): List<ApprovedSource> = tx { db ->
        db.rows("SELECT id,url_secret,approval_epoch,ttl_ms FROM sources WHERE state='APPROVED' AND collection_enabled=1 ORDER BY id") {
            val id = it.getString(1)
            ApprovedSource(id, open(it.getString(2), id), it.getLong(3), it.getLong(4))
        }
    }

    internal fun failure(source: ApprovedSource, now: Long, rejected: Int? = null, errorCode: String = "FETCH_FAILED") = tx { db ->
        db.update("""
            UPDATE sources SET last_fetch_at=?, fetch_status='FAILED',fetch_error_code=?, rejected_count=CASE WHEN ?<0 THEN rejected_count ELSE ? END
            WHERE id=? AND state='APPROVED' AND approval_epoch=?
        """.trimIndent(), now, errorCode, rejected ?: -1, rejected ?: -1, source.id, source.epoch)
    }

    fun settings(): FreeXraySettings = tx { it.readSettings() }

    fun saveSettings(settings: FreeXraySettings, actor: String, now: Long): FreeXraySettings {
        settings.validate()
        return tx { db ->
            db.update("""
                INSERT INTO free_xray_settings(id,value,updated_by,updated_at) VALUES(1,?,?,?)
                ON CONFLICT(id) DO UPDATE SET value=excluded.value,updated_by=excluded.updated_by,updated_at=excluded.updated_at
            """.trimIndent(), json.encodeToString(FreeXraySettings.serializer(), settings), actor, now)
            // Tightening intervals takes effect for existing members immediately; settings never
            // extend a previous server validation or postpone an already scheduled check.
            db.update("UPDATE probe_health SET valid_until=min(valid_until,checked_at+?)",settings.poolRevalidationMinutes*120_000L)
            db.update("""UPDATE candidate_queue SET next_due=min(next_due,COALESCE((SELECT h.checked_at
                FROM probe_health h WHERE h.source_id=candidate_queue.source_id AND h.endpoint_id=candidate_queue.endpoint_id
                AND h.revision=candidate_queue.revision),?)+?) WHERE endpoint_id IN
                (SELECT endpoint_id FROM healthy_pool WHERE state='HEALTHY' AND failures=0)""",now,
                minOf(settings.poolRevalidationMinutes,settings.poolVerifiedRevalidationMinutes)*60_000L)
            pool.reconcile(db,now)
            settings
        }
    }

    internal fun Connection.readSettings(): FreeXraySettings =
        rows("SELECT value FROM free_xray_settings WHERE id=1") {
            json.decodeFromString(FreeXraySettings.serializer(), it.getString(1)).also(FreeXraySettings::validate)
        }.singleOrNull() ?: defaultSettings

    internal fun stage(source: ApprovedSource, runId: String, profiles: List<RealityProfile>, now: Long) = tx { db ->
        val discovering=pool.reconcile(db,now).discovering
        val retained=if(discovering)emptySet() else db.rows("SELECT e.fingerprint FROM endpoints e JOIN healthy_pool hp ON hp.endpoint_id=e.id WHERE hp.failures<2"){it.getString(1)}.toSet()
        for (profile in profiles) {
            if(!discovering && profile.identity !in retained)continue
            val fingerprint = profile.identity
            val endpoint = db.rows("SELECT id FROM endpoints WHERE fingerprint=?", fingerprint) { it.getString(1) }
                .singleOrNull() ?: UUID.randomUUID().toString().also { db.update(
                    "INSERT INTO endpoints(id,fingerprint) VALUES(?,?)", it, fingerprint,
                ) }
            db.update("""
                INSERT INTO collection_stage(run_id,source_id,endpoint_id,content_fingerprint,profile_secret,staged_at)
                VALUES(?,?,?,?,?,?)
                ON CONFLICT(run_id,endpoint_id) DO UPDATE SET
                    conflict=CASE WHEN content_fingerprint<>excluded.content_fingerprint THEN 1 ELSE conflict END,
                    row_count=row_count+1
            """.trimIndent(), runId, source.id, endpoint, profile.revision,
                seal(json.encodeToString(RealityProfile.serializer(), profile), "${source.id}:$endpoint"), now)
        }
    }

    internal fun finish(source: ApprovedSource, runId: String, rejected: Int, now: Long): Boolean = tx { db ->
        val staged = db.rows("""
            SELECT count(CASE WHEN conflict=0 THEN 1 END),COALESCE(sum(CASE WHEN conflict=1 THEN row_count ELSE 0 END),0)
            FROM collection_stage WHERE run_id=? AND source_id=?
        """.trimIndent(), runId, source.id) { it.getInt(1) to it.getInt(2) }.single()
        if (staged.first == 0) {
            db.update("""
                UPDATE sources SET last_fetch_at=?,fetch_status='EMPTY',fetch_error_code='NO_VALID_PROFILES',accepted_count=0,rejected_count=?
                WHERE id=? AND state='APPROVED' AND approval_epoch=?
            """.trimIndent(), now, rejected + staged.second, source.id, source.epoch)
            return@tx false
        }
        val updated = db.update("""
            UPDATE sources SET last_fetch_at=?,last_success_at=?,fetch_status='SUCCESS',fetch_error_code=NULL,accepted_count=?,rejected_count=?
            WHERE id=? AND state='APPROVED' AND approval_epoch=?
        """.trimIndent(), now, now, staged.first, rejected + staged.second, source.id, source.epoch)
        if (updated == 0) return@tx false
        db.update("""
            INSERT INTO source_profiles(source_id,endpoint_id,revision,content_fingerprint,profile_secret,expires_at,present)
            SELECT source_id,endpoint_id,1,content_fingerprint,profile_secret,?,1
            FROM collection_stage WHERE run_id=? AND source_id=? AND conflict=0
            ON CONFLICT(source_id,endpoint_id) DO UPDATE SET
                revision=revision+CASE WHEN content_fingerprint<>excluded.content_fingerprint OR present=0 OR expires_at<=? THEN 1 ELSE 0 END,
                content_fingerprint=excluded.content_fingerprint,profile_secret=excluded.profile_secret,
                expires_at=excluded.expires_at,present=1
        """.trimIndent(), now + source.ttlMs, runId, source.id, now)
        db.update("""
            UPDATE source_profiles SET present=0,profile_secret='' WHERE source_id=? AND present=1
            AND NOT EXISTS (SELECT 1 FROM collection_stage s WHERE s.run_id=? AND s.conflict=0 AND s.endpoint_id=source_profiles.endpoint_id)
        """.trimIndent(), source.id, runId)
        db.update("""
            INSERT INTO candidate_queue(source_id,endpoint_id,revision,next_due)
            SELECT source_id,endpoint_id,revision,? FROM source_profiles WHERE source_id=? AND present=1
            ON CONFLICT(source_id,endpoint_id) DO UPDATE SET revision=excluded.revision,
                next_due=excluded.next_due,lease_until=0,attempted=0
            WHERE candidate_queue.revision<>excluded.revision
        """.trimIndent(), now, source.id)
        true
    }

    internal fun discardStage(runId: String) = tx { db ->
        db.update("DELETE FROM collection_stage WHERE run_id=?", runId)
    }

    internal fun apply(source: ApprovedSource, parsed: ParsedSubscription, now: Long) {
        val runId = UUID.randomUUID().toString()
        try {
            stage(source, runId, parsed.profiles, now)
            finish(source, runId, parsed.rejected, now)
        } finally {
            discardStage(runId)
        }
    }

    internal fun candidates(now: Long): List<FreeXrayCandidate> = tx { db ->
        db.eligibleRows(now).distinctBy { it.endpoint }.map(::candidate)
    }

    internal fun claimCandidates(now: Long, limit: Int, newcomers: Boolean): List<FreeXrayCandidate> = tx { db ->
        if (!db.readSettings().xrayProbingEnabled) return@tx emptyList()
        require(limit in 1..4)
        val plan=pool.reconcile(db,now)
        val retained=db.eligibleRows(now,queue=true,newcomers=newcomers,limit=500,poolMode=1)
        val evidence=clientHealth.signals(db,now).associateBy { it.endpointId to it.revision }
        val prioritized=retained.sortedWith(compareByDescending<CandidateRow>{evidence[it.endpoint to it.revision]?.clientVerified==true}.thenBy{it.checkedAt ?: 0})
        val occupied=db.rows("SELECT count(*) FROM healthy_pool WHERE failures<2"){it.getInt(1)}.single()
        val reserved=db.rows("SELECT count(DISTINCT endpoint_id) FROM candidate_queue WHERE lease_until>? AND endpoint_id NOT IN (SELECT endpoint_id FROM healthy_pool WHERE failures<2)",now){it.getInt(1)}.single()
        val slots=minOf(limit-prioritized.take(limit).size,(plan.capacity-occupied-reserved).coerceAtLeast(0))
        val discovery=if(plan.discovering && slots>0)db.eligibleRows(now,queue=true,newcomers=newcomers,limit=slots,poolMode=-1) else emptyList()
        val rows=prioritized.take(limit)+discovery
        val expires = now + 120_000
        rows.map { row ->
            db.update("UPDATE candidate_queue SET lease_until=? WHERE source_id=? AND endpoint_id=?",
                expires, row.source, row.endpoint)
            candidate(row).copy(leaseUntil = expires, newCandidate = newcomers)
        }
    }

    internal fun isCurrent(candidate: FreeXrayCandidate, now: Long): Boolean = tx { db ->
        if (!db.readSettings().xrayProbingEnabled) return@tx false
        db.eligibleRows(now, candidate.endpointId).any {
            it.source == candidate.sourceId && it.revision == candidate.revision &&
                (candidate.leaseUntil == null || it.leaseUntil == candidate.leaseUntil && it.leaseUntil > now)
        }
    }

    internal fun published(now: Long): List<Pair<FreeXrayCandidate, Int>> = tx { db ->
        if (!db.readSettings().xrayPublicationEnabled) return@tx emptyList()
        pool.reconcile(db,now)
        val signals = clientHealth.signals(db,now).associateBy { it.endpointId to it.revision }
        db.eligibleRows(now, limit = 500, publication = db.readSettings(),poolMode=1).asSequence()
            .map {
                val candidate = candidate(it)
                candidate.copy(expiresAt = minOf(candidate.expiresAt, it.validUntil),
                    profile = candidate.profile.copy(host = requireNotNull(it.address))) to
                    (it.score + (signals[it.endpoint to it.revision]?.rankingAdjustment ?: 0)).coerceIn(1,100)
            }
            .toList()
    }

    internal fun recordProbe(candidate: FreeXrayCandidate, started: Long, finished: Long, outcome: ProbeOutcome) =
        tx { db ->
            if (started > finished || finished - started > 90_000) return@tx
            val active = db.eligibleRows(finished, candidate.endpointId)
                .firstOrNull { it.source == candidate.sourceId && it.revision == candidate.revision } ?: return@tx
            if (candidate.leaseUntil != null && (active.leaseUntil != candidate.leaseUntil || active.leaseUntil <= finished)) return@tx
            if (active.checkedAt != null && started <= active.checkedAt) return@tx
            val pass = outcome as? ProbeOutcome.Passed
            val metrics = pass?.metrics
            val infrastructure = outcome == ProbeOutcome.InfrastructureFailure
            val qualifies = metrics?.qualifies(db.readSettings()) == true
            val reason = when (outcome) {
                is ProbeOutcome.Passed -> if (qualifies) "PASS" else "QUALITY_THRESHOLD"
                is ProbeOutcome.Failed -> outcome.reason
                ProbeOutcome.InfrastructureFailure -> "INFRASTRUCTURE"
            }
            db.update("""
                INSERT INTO probe_health(source_id,endpoint_id,revision,checked_at,valid_until,reason,score,latency_ms,bytes_per_second,successful_samples,address,country_code)
                VALUES(?,?,?,?,?,?,?,?,?,?,?,NULLIF(?,''))
                ON CONFLICT(source_id,endpoint_id) DO UPDATE SET
                  checked_at=excluded.checked_at,
                  valid_until=CASE WHEN probe_health.revision=excluded.revision AND excluded.reason='INFRASTRUCTURE'
                    THEN probe_health.valid_until ELSE excluded.valid_until END,
                  score=CASE WHEN probe_health.revision=excluded.revision AND excluded.reason='INFRASTRUCTURE'
                    THEN probe_health.score ELSE excluded.score END,
                  address=CASE WHEN probe_health.revision=excluded.revision AND excluded.reason='INFRASTRUCTURE'
                    THEN probe_health.address ELSE excluded.address END,
                  revision=excluded.revision,reason=excluded.reason,
                  latency_ms=CASE WHEN probe_health.revision=excluded.revision AND excluded.reason='INFRASTRUCTURE'
                    THEN probe_health.latency_ms ELSE excluded.latency_ms END,
                  bytes_per_second=CASE WHEN probe_health.revision=excluded.revision AND excluded.reason='INFRASTRUCTURE'
                    THEN probe_health.bytes_per_second ELSE excluded.bytes_per_second END,
                  successful_samples=CASE WHEN probe_health.revision=excluded.revision AND excluded.reason='INFRASTRUCTURE'
                    THEN probe_health.successful_samples ELSE excluded.successful_samples END,
                  country_code=CASE WHEN probe_health.revision=excluded.revision AND excluded.reason='INFRASTRUCTURE'
                    THEN probe_health.country_code ELSE excluded.country_code END
            """.trimIndent(), candidate.sourceId, candidate.endpointId, candidate.revision, finished,
                if (!qualifies) finished else finished + db.readSettings().poolRevalidationMinutes * 2 * 60_000L,
                reason, if (qualifies) metrics!!.score else 0, metrics?.latencyMs ?: 0L, metrics?.bytesPerSecond ?: 0L,
                metrics?.successfulSamples ?: 0, pass?.address.orEmpty(),
                metrics?.countryCode?.takeIf { qualifies && it in exitCountryCodes }.orEmpty())
            pool.record(db,candidate,qualifies,infrastructure,finished)
            val settings=db.readSettings()
            val verified=clientHealth.signals(db,finished).any{it.endpointId==candidate.endpointId && it.revision==candidate.revision && it.clientVerified}
            val confirmed=db.rows("SELECT failures FROM healthy_pool WHERE endpoint_id=?",candidate.endpointId){it.getInt(1)}.singleOrNull() ?: 0
            val next = finished + when {
                infrastructure -> 60_000L
                qualifies -> (if(verified)settings.poolVerifiedRevalidationMinutes else settings.poolRevalidationMinutes)*60_000L
                confirmed>=2 -> 30*60_000L
                else -> settings.poolQuarantineMinutes * 60_000L
            }
            db.update("""
                UPDATE candidate_queue SET lease_until=0,next_due=?,attempted=1,
                    previously_healthy=max(previously_healthy,?)
                WHERE source_id=? AND endpoint_id=? AND revision=?
            """.trimIndent(), next, if (qualifies) 1 else 0, candidate.sourceId, candidate.endpointId, candidate.revision)
        }

    internal data class CandidateRow(
        val endpoint: String, val source: String, val revision: Long, val expiresAt: Long, val secret: String,
        val checkedAt: Long?, val validUntil: Long, val score: Int, val address: String?, val leaseUntil: Long,
        val countryCode: String?,
    )

    private fun candidate(row: CandidateRow) = FreeXrayCandidate(row.endpoint, row.source, row.revision, row.expiresAt,
        json.decodeFromString(RealityProfile.serializer(), open(row.secret, "${row.source}:${row.endpoint}")), countryCode = row.countryCode)

    internal fun Connection.eligibleRows(
        now: Long, endpoint: String? = null, queue: Boolean = false, newcomers: Boolean = false,
        limit: Int = Int.MAX_VALUE, publication: FreeXraySettings? = null, poolMode: Int = 0,
    ): List<CandidateRow> {
        val args = mutableListOf<Any>(now, now)
        val extra = when {
            endpoint != null -> "AND p.endpoint_id=?".also { args.add(endpoint) }
            queue -> """
                AND q.next_due<=? AND q.lease_until<=? AND q.revision=p.revision
                AND (q.previously_healthy=0 AND q.attempted=0)=?
                AND NOT EXISTS (
                    SELECT 1 FROM candidate_queue leased WHERE leased.endpoint_id=p.endpoint_id AND leased.lease_until>?
                )
            """.trimIndent().also { args.addAll(listOf(now, now, if (newcomers) 1 else 0, now)) }
            publication != null -> """
                AND h.score>0 AND h.valid_until>? AND h.latency_ms BETWEEN 1 AND ?
                AND h.bytes_per_second>=? AND h.successful_samples=?
            """.trimIndent().also { args.addAll(listOf(now, publication.maxLatencyMs,
                publication.minDownloadBytesPerSecond, STABILITY_SAMPLES)) }
            else -> ""
        }
        val poolFilter=when(poolMode){
            1 -> "AND EXISTS (SELECT 1 FROM healthy_pool hp WHERE hp.endpoint_id=p.endpoint_id AND hp.source_id=p.source_id AND hp.revision=p.revision AND hp.failures<2)"
            -1 -> "AND p.endpoint_id NOT IN (SELECT endpoint_id FROM healthy_pool WHERE failures<2)"
            else -> ""
        }
        val ordering = when {
            queue -> "previously_healthy DESC,source_activity_at ASC,next_due ASC,endpoint_id,source_id"
            publication != null -> "score DESC,endpoint_id,source_id"
            else -> "expires_at DESC,source_id"
        }
        args.add(limit)
        val selection = if (queue || publication != null) "WHERE endpoint_rank=1" else ""
        return rows("""
            WITH eligible AS (
                SELECT p.endpoint_id,p.source_id,p.revision,p.expires_at,p.profile_secret,h.checked_at,
                    h.valid_until,h.score,h.address,h.country_code,q.lease_until,q.previously_healthy,q.next_due,
                    row_number() OVER (PARTITION BY p.endpoint_id ORDER BY
                        ${if (queue) "q.previously_healthy DESC,q.next_due ASC," else ""}
                        ${if (publication != null) "h.score DESC," else ""} p.expires_at DESC,p.source_id) AS endpoint_rank
                FROM source_profiles p JOIN sources s ON s.id=p.source_id
                LEFT JOIN probe_health h ON h.source_id=p.source_id AND h.endpoint_id=p.endpoint_id AND h.revision=p.revision
                LEFT JOIN candidate_queue q ON q.source_id=p.source_id AND q.endpoint_id=p.endpoint_id
                WHERE s.state='APPROVED' AND p.present=1 AND p.expires_at>?
                  ${if (publication != null) "AND s.publication_enabled=1" else "AND s.probing_enabled=1"}
                  AND NOT EXISTS (
                      SELECT 1 FROM source_profiles other JOIN sources owner ON owner.id=other.source_id
                      WHERE other.endpoint_id=p.endpoint_id AND other.present=1 AND other.expires_at>?
                        AND owner.state='APPROVED' AND other.content_fingerprint<>p.content_fingerprint
                  ) $extra $poolFilter
            )
            ${if (queue) """,
            source_activity AS (
                SELECT activity_source,max(activity_at) last_activity FROM (
                    SELECT source_id activity_source,checked_at activity_at FROM probe_health
                    UNION ALL SELECT source_id,lease_until-120000 FROM candidate_queue WHERE lease_until>0
                ) GROUP BY activity_source
            )
            SELECT eligible.*,coalesce(source_activity.last_activity,0) source_activity_at
            FROM eligible LEFT JOIN source_activity ON source_activity.activity_source=eligible.source_id
            """ else "SELECT * FROM eligible"} $selection ORDER BY $ordering LIMIT ?
        """.trimIndent(), *args.toTypedArray()) {
            CandidateRow(it.getString(1), it.getString(2), it.getLong(3), it.getLong(4), it.getString(5),
                it.nullLong("checked_at"), it.getLong("valid_until"), it.getInt("score"),
                it.getString("address"), it.getLong("lease_until"), it.getString("country_code"))
        }
    }

    internal fun prune(now: Long) = tx { db ->
        // Keep recent tombstones to preserve revision counters across short feed interruptions.
        db.update("UPDATE source_profiles SET present=0,profile_secret='' WHERE profile_secret<>'' AND (expires_at<=? OR present=0)", now)
        db.update("DELETE FROM collection_stage WHERE staged_at<?", now - 5 * 60_000L)
        val cutoff = now - 7 * 24 * 60 * 60_000L
        db.update("""
            DELETE FROM probe_health WHERE (source_id,endpoint_id) IN (
                SELECT source_id,endpoint_id FROM source_profiles WHERE present=0 AND expires_at<=?
            )
        """.trimIndent(), cutoff)
        db.update("""
            DELETE FROM candidate_queue WHERE (source_id,endpoint_id) IN (
                SELECT source_id,endpoint_id FROM source_profiles WHERE present=0 AND expires_at<=?
            )
        """.trimIndent(), cutoff)
        db.update("DELETE FROM source_profiles WHERE present=0 AND expires_at<=?", cutoff)
        db.update("""
            DELETE FROM endpoints WHERE NOT EXISTS (SELECT 1 FROM source_profiles p WHERE p.endpoint_id=endpoints.id)
            AND NOT EXISTS (SELECT 1 FROM collection_stage s WHERE s.endpoint_id=endpoints.id)
        """.trimIndent())
    }

    @Synchronized
    internal fun <T> tx(block: (Connection) -> T): T = DriverManager.getConnection(jdbc).use { db ->
        db.createStatement().use { it.execute("PRAGMA foreign_keys=ON"); it.execute("PRAGMA busy_timeout=5000") }
        db.autoCommit = false
        try {
            block(db).also { db.commit() }
        } catch (error: Exception) {
            db.rollback()
            throw error
        }
    }

    private fun seal(value: String, context: String): String {
        val nonce = ByteArray(12).also(random::nextBytes)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key, GCMParameterSpec(128, nonce))
        cipher.updateAAD(context.toByteArray())
        return Base64.getEncoder().encodeToString(nonce + cipher.doFinal(value.toByteArray()))
    }

    private fun open(value: String, context: String): String {
        val bytes = Base64.getDecoder().decode(value)
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, bytes.copyOfRange(0, 12)))
        cipher.updateAAD(context.toByteArray())
        return cipher.doFinal(bytes, 12, bytes.size - 12).decodeToString()
    }

    private fun Connection.migrate(resource: String, version: Int) {
        val schema = requireNotNull(javaClass.getResourceAsStream("/db/freexray/$resource"))
            .bufferedReader().use { it.readText() }
        createStatement().use { statement ->
            schema.split(';').filter(String::isNotBlank).forEach(statement::execute)
            statement.execute("PRAGMA user_version=$version")
        }
    }

    private fun Connection.audit(id: String, actor: String, action: String, now: Long) {
        update("INSERT INTO source_audit(source_id,actor,action,occurred_at) VALUES(?,?,?,?)", id, actor, action, now)
    }
}

private fun PreparedStatement.bind(args: Array<out Any>) = args.forEachIndexed { i, arg -> setObject(i + 1, arg) }
internal fun Connection.update(sql: String, vararg args: Any): Int =
    prepareStatement(sql).use { it.bind(args); it.executeUpdate() }
internal fun <T> Connection.rows(sql: String, vararg args: Any, map: (ResultSet) -> T): List<T> =
    prepareStatement(sql).use { statement ->
        statement.bind(args)
        statement.executeQuery().use { rows -> buildList { while (rows.next()) add(map(rows)) } }
    }
private fun ResultSet.nullLong(name: String): Long? = getLong(name).let { if (wasNull()) null else it }
