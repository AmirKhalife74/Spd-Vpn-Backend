package app.spdvpn.backend.freexray

import app.spdvpn.backend.applicationJson
import kotlinx.serialization.json.Json
import java.nio.file.Files
import java.util.Base64
import kotlin.test.*

class FreeXrayClientHealthTest {
    private val catalog=FreeXrayCatalog(Files.createTempDirectory("client-health").resolve("catalog.sqlite"),ByteArray(32){9},applicationJson())
    private val link="vless://b1668f83-e366-4a05-83c0-02811fba63fc@relay.example.org:443?security=reality&type=tcp&encryption=none&sni=example.org&fp=chrome&pbk="+Base64.getUrlEncoder().withoutPadding().encodeToString(ByteArray(32){8})
    private fun seed(): FreeXrayCandidate {
        val id=catalog.create(FreeXraySourceDraft("Fixture","https://feeds.example.org/feed","authorized fixture",1440),"admin",0)
        catalog.transition(id,SourceState.APPROVED,"admin",0)
        catalog.apply(catalog.approved().single(),VlessSubscriptionParser.parse(link.toByteArray()),1)
        return catalog.candidates(2).single()
    }
    private fun report(c:FreeXrayCandidate,issued:Long)=FreeClientReport(catalog.clientHealth.issue(c.endpointId,c.revision,issued),
        c.endpointId,c.revision,"SUCCESS",200,60,65536,262144,"CELLULAR")

    @Test fun receiptsBindRevisionAndEnforceRealElapsedTimeAndTraffic() {
        val c=seed();val r=report(c,10)
        assertFailsWith<ClientReportRejected>{catalog.clientHealth.accept(r,60009)}
        assertFailsWith<ClientReportRejected>{catalog.clientHealth.accept(r.copy(revision=c.revision+1),60010)}
        assertFailsWith<ClientReportRejected>{catalog.clientHealth.accept(r.copy(uploadBytes=0),60010)}
        assertFailsWith<ClientReportRejected>{catalog.clientHealth.accept(r.copy(receipt=r.receipt.dropLast(5)+"aaaaa"),60010)}
        assertTrue(catalog.clientHealth.accept(r,60010))
        assertFalse(catalog.clientHealth.accept(r,60011))
        assertEquals(1,catalog.clientHealth.signals(60011).single().successfulSessions)
    }
    @Test fun clientSuccessCannotPublishFailedServersAndEvidenceDecays() {
        val c=seed()
        for(i in 0..3) catalog.clientHealth.accept(report(c,i*300000L),i*300000L+60000)
        val now=960001L
        assertTrue(catalog.published(now).isEmpty())
        assertFalse(catalog.clientHealthViews(now).single().clientVerified)
        catalog.recordProbe(c,now,now+1,ProbeOutcome.Passed(ProbeMetrics(100,100000,3),"1.1.1.1"))
        val view=catalog.clientHealthViews(now+2).single()
        assertTrue(view.clientVerified);assertTrue(view.rankingAdjustment in -3..3)
        assertEquals(4,view.successfulSessions)
        assertTrue(catalog.clientHealth.signals(now+2*86_400_000L).single().confidence<view.confidence)
        catalog.recordProbe(c,now+3,now+4,ProbeOutcome.Failed("PROXIED_DNS"))
        assertTrue(catalog.published(now+5).isEmpty())
        assertFalse(catalog.clientHealthViews(now+5).single().clientVerified)
        assertTrue(catalog.clientHealth.signals(now+8*86_400_000L).isEmpty())
    }
    @Test fun failureIsDeduplicatedAndLaterFailureReducesSuccessRate() {
        val c=seed();val r=report(c,0)
        catalog.clientHealth.accept(r,60000)
        val failure=r.copy(outcome="FAILURE",failureCode="HTTPS_FAILED",durationSeconds=90)
        assertTrue(catalog.clientHealth.accept(failure,90000))
        assertFalse(catalog.clientHealth.accept(failure,90001))
        val v=catalog.clientHealth.signals(90002).single()
        assertEquals(1,v.successfulSessions);assertEquals(1,v.failedSessions);assertEquals(0.0,v.successRate)
    }
    @Test fun floodBudgetAndWithdrawnSourceRemainProtected() {
        val c=seed()
        repeat(20){catalog.clientHealth.accept(report(c,0),60000+it.toLong())}
        assertEquals(429,assertFailsWith<ClientReportRejected>{catalog.clientHealth.accept(report(c,0),60030)}.status)
        catalog.transition(c.sourceId,SourceState.WITHDRAWN,"admin",70000)
        assertEquals(409,assertFailsWith<ClientReportRejected>{catalog.clientHealth.accept(report(c,0),70001)}.status)
    }
    @Test fun genuineFailuresLowerRankingButLocalNetworkLossDoesNot() {
        val c=seed()
        for(i in 0..3) {
            val r=report(c,i*300000L).copy(outcome="FAILURE",durationSeconds=5,failureCode="TLS_FAILED")
            catalog.clientHealth.accept(r,i*300000L+5000)
        }
        val signal=catalog.clientHealth.signals(960000).single()
        assertEquals(4,signal.failedSessions)
        assertTrue(signal.rankingAdjustment<0)
        val r=report(c,960000).copy(outcome="FAILURE",durationSeconds=5,failureCode="VPN_NETWORK_UNAVAILABLE")
        catalog.clientHealth.accept(r,965000)
        val local=catalog.clientHealth.signals(965000).single()
        assertEquals(1,local.localFailures)
        assertEquals(0.0,local.successRate)
        assertEquals(signal.rankingAdjustment,local.rankingAdjustment)
        catalog.clientHealth.prune(8*86_400_000L)
        val retained=catalog.tx{db->db.rows("SELECT count(*) FROM client_health_reports"){it.getInt(1)}.single()}
        assertEquals(0,retained)
    }
    @Test fun invalidRequestFloodHasAnonymousGlobalBudget() {
        repeat(240){assertTrue(catalog.clientHealth.allowRequest(100000))}
        assertFalse(catalog.clientHealth.allowRequest(100000))
        assertTrue(catalog.clientHealth.allowRequest(180000))
    }
    @Test fun fastGenuineFailuresAreNotDiscardedByTheSuccessTimeGate() {
        val c=seed()
        val r=report(c,1000).copy(outcome="FAILURE",durationSeconds=0,failureCode="DNS_FAILED")
        assertTrue(catalog.clientHealth.accept(r,1500))
        assertEquals(1,catalog.clientHealth.signals(1501).single().failedSessions)
    }
}
