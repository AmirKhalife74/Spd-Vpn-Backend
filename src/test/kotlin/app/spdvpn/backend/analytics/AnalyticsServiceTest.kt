package app.spdvpn.backend.analytics

import java.nio.file.Files
import java.time.Instant
import kotlin.test.*

class AnalyticsServiceTest {
    private val time=Instant.parse("2026-12-16T12:00:00Z").toEpochMilli()
    private fun <T> fixture(block:(AnalyticsService)->T):T {
        val dir=Files.createTempDirectory("analytics-test")
        return AnalyticsDatabase(dir.resolve("analytics.sqlite")).use {db->block(AnalyticsService(db){time})}
    }
    private fun batch(vararg events:AnalyticsEvent)=EventBatch(events.toList(),"ANDROID_DIRECT",13,30,true)
    @Test fun dedupeUsersInstallationsAndSessionTtlAreDistinct()=fixture<Unit> {s->
        val e=AnalyticsEvent("event-one",time,"CONNECT_SUCCESS",sessionId="session-one")
        assertEquals(1,s.ingest("installation-a","account-one",batch(e)).accepted)
        assertEquals(1,s.ingest("installation-a","account-one",batch(e)).duplicates)
        s.ingest("installation-b","account-one",batch(e.copy(id="event-two",sessionId="session-two")))
        val r=s.report("2026-12-16","2026-12-16")
        assertEquals(2.0,r.metrics.getValue("1d_active_installations").value)
        assertEquals(1.0,r.metrics.getValue("1d_active_users").value)
        assertEquals(2.0,r.metrics.getValue("connected_sessions").value)
        assertNull(r.previous.getValue("connected_sessions").value)
        assertNull(r.metrics.getValue("admob_revenue").value)
    }
    @Test fun providerResetNeedsTwoSamplesAndLateAndDuplicateSamplesAddNothing()=fixture<Unit> {s->
        s.db.tx {c->
            assertEquals(0,s.counter(c,"PROVIDER","counter",1000,time,true))
            assertEquals(200,s.counter(c,"PROVIDER","counter",1200,time+1,true))
            assertEquals(0,s.counter(c,"PROVIDER","counter",1500,time,true))
            assertEquals(0,s.counter(c,"PROVIDER","counter",50,time+2,true))
            assertEquals(75,s.counter(c,"PROVIDER","counter",75,time+3,true))
            assertEquals(0,s.counter(c,"PROVIDER","counter",75,time+3,true))
            assertEquals(25,s.counter(c,"PROVIDER","counter",100,time+4,true))
        }
    }
    @Test fun countersFinanceAndDuplicatesDoNotDoubleBill()=fixture<Unit> {s->
        s.saveSettings(AnalyticsSettings(bandwidthCostMicrosPerGb=1_000_000,monthlyFixedCostMicros=31_000_000),"admin")
        s.ingest("install-one",null,batch(AnalyticsEvent("sample-one",time-1000,"CONNECT_SUCCESS",sessionId="session-one",uploadBytes=0,downloadBytes=0),AnalyticsEvent("sample-two",time,"SESSION_TICK",sessionId="session-one",uploadBytes=600_000_000,downloadBytes=400_000_000)))
        val entry=LedgerEntry("ledger-one","2026-12-16",10_000_000)
        s.ledger(entry,"admin");s.ledger(entry,"admin")
        val r=s.report("2026-12-16","2026-12-16")
        assertEquals(1_000_000_000.0,r.metrics.getValue("observed_client_bytes").value)
        assertEquals(2_000_000.0,r.metrics.getValue("estimated_cost_micros").value)
        assertEquals(8_000_000.0,r.metrics.getValue("estimated_net_micros").value)
        assertFails { s.ledger(entry.copy(amountMicros=42),"admin") }
    }
    @Test fun closedSchemaValidationAndUtcRanges()=fixture<Unit> {s->
        assertFails {s.ingest("install",null,batch(AnalyticsEvent("event-one",time,"VISITED_URL")))}
        assertFails {s.ingest("install",null,batch(AnalyticsEvent("event-one",time,"APP_OPEN",serverId="1.2.3.4")))}
        assertFails {s.ingest("install",null,batch(AnalyticsEvent("event-one",time-8*86_400_000,"APP_OPEN")))}
        assertFails {s.ingest("install",null,batch(AnalyticsEvent("event-one",time,"APP_OPEN")).copy(consent=false))}
        assertEquals(86_400_000,AnalyticsService.range("2026-03-08","2026-03-08").let {it.second-it.first})
        assertFails {AnalyticsService.range("2026-12-17","2026-12-16")}
        assertFails {s.page("2026-12-16","2026-12-16","server;DROP TABLE hourly","","bytes",0,25)}
    }
    @Test fun rollbackReopenAndRawRetentionPreserveAggregates() {
        val p=Files.createTempDirectory("analytics-reopen").resolve("analytics.sqlite")
        AnalyticsDatabase(p).use {db->AnalyticsService(db){time}.ingest("install-one",null,batch(AnalyticsEvent("event-one",time,"APP_OPEN")))}
        AnalyticsDatabase(p).use {db->val s=AnalyticsService(db){time+31L*86_400_000};s.prune()
            assertEquals(1.0,s.report("2026-12-16","2026-12-16").metrics.getValue("active_installations").value)
            assertEquals(0,db.tx {c->c.createStatement().use {q->q.executeQuery("SELECT count(*) FROM events").use {it.next();it.getInt(1)}}})
        }
    }
    @Test fun additiveMigrationAndBackupRollbackPreserveRecords() {
        val root=Files.createTempDirectory("analytics-migration")
        val path=root.resolve("analytics.sqlite");val backup=root.resolve("backup.sqlite")
        AnalyticsDatabase(path).use {db->AnalyticsService(db){time}.ingest("install-one",null,batch(AnalyticsEvent("event-one",time,"APP_OPEN")))}
        java.sql.DriverManager.getConnection("jdbc:sqlite:$path").use {c->c.createStatement().use {q->q.execute("ALTER TABLE imports DROP COLUMN at");q.execute("DROP TABLE user_days");q.execute("ALTER TABLE sessions DROP COLUMN user_hash");q.execute("PRAGMA user_version=1")}}
        Files.copy(path,backup)
        AnalyticsDatabase(path).use {db->assertEquals(1.0,AnalyticsService(db){time}.report("2026-12-16","2026-12-16").metrics.getValue("active_installations").value)}
        val restored=root.resolve("restored.sqlite");Files.copy(backup,restored)
        java.sql.DriverManager.getConnection("jdbc:sqlite:$restored").use {c->c.createStatement().use {q->q.executeQuery("PRAGMA user_version").use {it.next();assertEquals(1,it.getInt(1))};q.executeQuery("SELECT count(*) FROM events").use {it.next();assertEquals(1,it.getInt(1))}}}
    }
    @Test fun capacityRejectsAtomicallyAndDelayedTicksCannotDuplicateConcurrency()=fixture<Unit> {s->
        s.saveSettings(AnalyticsSettings(maxRawEvents=1000),"admin")
        val a=AnalyticsEvent("event-one",time,"CONNECT_SUCCESS",sessionId="session-one")
        s.ingest("install-one",null,batch(a))
        s.ingest("install-one",null,batch(a.copy(id="event-two",sessionId="session-two")))
        s.ingest("install-one",null,batch(a.copy(id="event-old",at=time-1000,kind="SESSION_TICK")))
        assertEquals(1.0,s.report("2026-12-16","2026-12-16").metrics.getValue("connected_sessions").value)
        s.db.tx {c->c.createStatement().use {it.execute("UPDATE metadata SET value='1000' WHERE key='raw_count'")}}
        assertFailsWith<AnalyticsLimitException>{s.ingest("install-one",null,batch(a.copy(id="event-over")))}
        assertEquals(2.0,s.report("2026-12-16","2026-12-16").metrics.getValue("connection_successes").value)
    }

    @Test fun matureRetentionCohortsSourceFactsAndCacheInvalidation() {
        val path=Files.createTempDirectory("analytics-cohort").resolve("analytics.sqlite")
        AnalyticsDatabase(path).use {db->
            var clock=time-31*AnalyticsService.DAY
            val s=AnalyticsService(db){clock}
            s.ingest("install-one",null,batch(AnalyticsEvent("first-seen",clock,"APP_OPEN")))
            clock+=AnalyticsService.DAY
            s.ingest("install-one",null,batch(AnalyticsEvent("next-day",clock,"APP_OPEN")))
            clock=time
            val r=s.report("2026-11-01","2026-12-16")
            assertEquals(time-31*AnalyticsService.DAY,r.retainedFrom)
            assertEquals(100.0,r.metrics.getValue("retention_d1").value)
            assertEquals(0.0,r.metrics.getValue("retention_d7").value)
            assertSame(r,s.report("2026-11-01","2026-12-16"))
            repeat(2){s.importFact("VERIFIED_REWARDS","transaction-one","FM_REWARD",time)}
            val changed=s.report("2026-11-01","2026-12-16")
            assertNotSame(r,changed);assertEquals(1.0,changed.metrics.getValue("verified_rewards").value)
            assertNull(changed.metrics.getValue("cost_per_reward_micros").value)
            assertNull(changed.metrics.getValue("freemium_to_premium").value)
        }
    }

}
