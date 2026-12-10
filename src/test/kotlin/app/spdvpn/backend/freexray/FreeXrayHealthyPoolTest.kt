package app.spdvpn.backend.freexray

import app.spdvpn.backend.applicationJson
import java.nio.file.Files
import java.util.Base64
import kotlin.test.*

class FreeXrayHealthyPoolTest {
    private val path=Files.createTempDirectory("healthy-pool").resolve("catalog.sqlite")
    private val key=ByteArray(32){9}
    private val catalog=FreeXrayCatalog(path,key,applicationJson())
    private val link="vless://b1668f83-e366-4a05-83c0-02811fba63fc@relay.example.org:443?security=reality&type=tcp&encryption=none&sni=example.org&fp=chrome&pbk="+Base64.getUrlEncoder().withoutPadding().encodeToString(ByteArray(32){8})
    private val pass=ProbeOutcome.Passed(ProbeMetrics(100,100000,3),"1.1.1.1")
    private fun seed(): List<FreeXrayCandidate> {
        catalog.saveSettings(FreeXraySettings(poolCapacity=3,poolRefillThreshold=2),"fixture",0)
        val id=catalog.create(FreeXraySourceDraft("Fixture","https://feeds.example.org/feed","authorized fixture",1440),"fixture",0)
        catalog.transition(id,SourceState.APPROVED,"fixture",0)
        val parsed=VlessSubscriptionParser.parse(link.toByteArray()).profiles.single()
        catalog.apply(catalog.approved().single(),ParsedSubscription((443..447).map{parsed.copy(port=it)},0),1)
        return catalog.candidates(2)
    }
    @Test fun capacityHysteresisPersistenceAndFailureConfirmation() {
        val c=seed()
        c.take(3).forEachIndexed{i,v->catalog.recordProbe(v,10+i*2L,11+i*2L,pass)}
        assertFalse(catalog.poolStats(20).discovering)
        assertEquals(3,catalog.published(20).size)
        assertTrue(catalog.claimCandidates(20,4,true).isEmpty())
        assertFalse(FreeXrayCatalog(path,key,applicationJson()).poolStats(20).discovering)
        catalog.recordProbe(c[0],21,22,ProbeOutcome.Failed("PROXIED_HTTPS"))
        assertEquals(2,catalog.poolStats(23).healthy)
        assertEquals(1,catalog.poolStats(23).quarantined)
        assertFalse(catalog.poolStats(23).discovering) // Equal to threshold: remain paused.
        catalog.recordProbe(c[1],24,25,ProbeOutcome.Failed("PROXIED_DNS"))
        assertTrue(catalog.poolStats(26).discovering)
        assertTrue(catalog.claimCandidates(26,4,true).isEmpty()) // Unconfirmed failures still reserve slots.
        catalog.recordProbe(c[0],27,28,ProbeOutcome.Failed("PROXIED_HTTPS"))
        assertEquals(1,catalog.poolStats(29).confirmedFailures)
        val next=catalog.claimCandidates(30,4,true)
        assertEquals(1,next.size) // One vacancy, remaining concurrency cannot oversubscribe it.
        assertTrue(catalog.claimCandidates(30,4,true).isEmpty())
        catalog.recordProbe(next.single(),31,32,pass)
        assertEquals(3,catalog.poolStats(33).retained)
    }
    @Test fun fullPoolRefreshesOnlyRetainedProfilesAndKeepsRevision() {
        val c=seed();c.take(3).forEachIndexed{i,v->catalog.recordProbe(v,10+i*2L,11+i*2L,pass)}
        val source=catalog.approved().single()
        val original=VlessSubscriptionParser.parse(link.toByteArray()).profiles.single()
        catalog.apply(source,ParsedSubscription((443..450).map{original.copy(port=it)},0),100)
        val remaining=catalog.candidates(101)
        assertEquals(3,remaining.size)
        assertTrue(remaining.all{r->c.take(3).any{it.endpointId==r.endpointId && it.revision==r.revision}})
        assertFalse(catalog.poolStats(101).discovering)
        assertTrue(catalog.beginFetch(source,900101,"fixture"))
    }
    @Test fun clientFailureCannotQuarantineAndServerInfrastructureDoesNotRenewHealth() {
        val c=seed().first();catalog.recordProbe(c,10,11,pass)
        val r=FreeClientReport(catalog.clientHealth.issue(c.endpointId,c.revision,20),c.endpointId,c.revision,"FAILURE",null,1,0,0,"CELLULAR","HTTPS_FAILED")
        catalog.clientHealth.accept(r,1020)
        assertEquals(1,catalog.poolStats(1021).healthy)
        catalog.recordProbe(c,1022,1023,ProbeOutcome.InfrastructureFailure)
        assertEquals(1,catalog.poolStats(1024).healthy)
        assertTrue(catalog.published(11+HEALTH_TTL_MS).isEmpty())
        assertEquals(1,catalog.poolStats(11+HEALTH_TTL_MS).quarantined)
    }
    @Test fun revalidationUsesConfiguredIntervalsAndWithdrawalRemovesEligibility() {
        val c=seed().first()
        catalog.saveSettings(catalog.settings().copy(poolRevalidationMinutes=7),"fixture",3)
        catalog.recordProbe(c,10,11,pass)
        assertTrue(catalog.claimCandidates(11+6*60000,1,false).isEmpty())
        assertEquals(c.endpointId,catalog.claimCandidates(11+7*60000,1,false).single().endpointId)
        catalog.transition(c.sourceId,SourceState.WITHDRAWN,"fixture",11+7*60000+1)
        assertEquals(0,catalog.poolStats(11+7*60000+2).retained)
        assertTrue(catalog.published(11+7*60000+2).isEmpty())
    }
    @Test fun poolSettingsHaveStrictBounds() {
        assertFailsWith<IllegalArgumentException>{FreeXraySettings(poolCapacity=0).validate()}
        assertFailsWith<IllegalArgumentException>{FreeXraySettings(poolCapacity=5,poolRefillThreshold=6).validate()}
        assertFailsWith<IllegalArgumentException>{FreeXraySettings(poolVerifiedRevalidationMinutes=6).validate()}
    }
    @Test fun cachedOutsidersDoNotBypassTheRefillHysteresis() {
        val c=seed();c.take(3).forEachIndexed{i,v->catalog.recordProbe(v,10+i*2L,11+i*2L,pass)}
        catalog.recordProbe(c[3],20,21,pass)
        catalog.recordProbe(c[0],22,23,ProbeOutcome.Failed("PROXIED_HTTPS"))
        catalog.recordProbe(c[0],24,25,ProbeOutcome.Failed("PROXIED_HTTPS"))
        assertEquals(2,catalog.poolStats(26).healthy)
        assertEquals(2,catalog.poolStats(26).retained)
        assertFalse(catalog.poolStats(26).discovering)
    }
    @Test fun shorterIntervalsRescheduleExistingMembersWithoutExtendingFreshness() {
        val c=seed().first();catalog.recordProbe(c,10,11,pass)
        catalog.saveSettings(catalog.settings().copy(poolRevalidationMinutes=1,poolVerifiedRevalidationMinutes=1),"fixture",12)
        assertEquals(c.endpointId,catalog.claimCandidates(60012,1,false).single().endpointId)
        assertTrue(catalog.published(120012).isEmpty())
    }
    @Test fun clientVerifiedMembersGetFirstDueRecheckWithoutEvictingOthers() {
        val c=seed().take(3)
        c.forEachIndexed{i,v->catalog.recordProbe(v,10+i*2L,11+i*2L,pass)}
        val target=c.last()
        for(i in 0..3) {
            val r=FreeClientReport(catalog.clientHealth.issue(target.endpointId,target.revision,i*300000L),target.endpointId,target.revision,"SUCCESS",100,60,65536,262144,"WIFI")
            catalog.clientHealth.accept(r,i*300000L+60000)
        }
        c.forEachIndexed{i,v->catalog.recordProbe(v,960010+i*2L,960011+i*2L,pass)}
        val claim=catalog.claimCandidates(1260020,1,false).single()
        assertEquals(target.endpointId,claim.endpointId)
        assertEquals(3,catalog.poolStats(1260020).retained)
        assertFalse(catalog.poolStats(1260020).discovering)
    }
    @Test fun unpublishedProfilesNeverOccupyPoolAndFullPoolSkipsOtherFeeds() {
        val c=seed();c.take(3).forEachIndexed{i,v->catalog.recordProbe(v,10+i*2L,11+i*2L,pass)}
        val id=catalog.create(FreeXraySourceDraft("Research","https://feeds.example.org/research","research only",1440,publicationEnabled=false),"fixture",20)
        catalog.transition(id,SourceState.APPROVED,"fixture",21)
        val source=catalog.approved().first{it.id==id}
        assertFalse(catalog.beginFetch(source,22,"fixture"))
        assertEquals("POOL_PAUSED",catalog.fetchRequestStatus(id,22))
        assertNull(catalog.sources(22).first{it.id==id}.nextFetchAt)
        assertEquals(3,catalog.poolStats(23).healthy)
        catalog.setPublication(c[0].sourceId,false,"fixture",24)
        assertEquals(0,catalog.poolStats(25).retained)
        assertTrue(catalog.published(25).isEmpty())
    }
}
