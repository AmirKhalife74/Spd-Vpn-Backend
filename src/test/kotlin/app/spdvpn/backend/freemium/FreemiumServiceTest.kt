package app.spdvpn.backend.freemium

import app.spdvpn.backend.applicationJson
import app.spdvpn.backend.premium.*
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.async
import kotlinx.coroutines.CompletableDeferred
import java.nio.file.Files
import java.security.KeyPairGenerator
import java.security.Signature
import java.util.Base64
import kotlin.test.*

class FreemiumServiceTest {
    private var now=1_800_000_000_000L
    private val path=Files.createTempDirectory("freemium-tests").resolve("freemium.sqlite")
    private val store=FreemiumStore(path,applicationJson())
    private val pg=FakePg()
    private val service=FreemiumService(store,pg){now}
    private val owner="installation-a"
    private val request=FreemiumStart("operation-key-0001",true)
    private fun enable(settings:FreemiumSettings=FreemiumSettings(enabled=true,eligibleServers=listOf("server")))=store.save(settings,"fixture",now)
    @Test fun defaultsAreDisabledAndCannotProvisionPremiumAccounts()=runBlocking<Unit> {
        assertEquals(503,assertFailsWith<FreemiumProblem>{service.start(owner,request,"fixture")}.status)
        assertEquals(0,pg.creates)
        assertFailsWith<IllegalArgumentException>{store.save(FreemiumSettings(enabled=true),"fixture",now)}
    }
    @Test fun trialSettingsAllowNewCeilingPreserveLegacyAndRejectExcess() {
        val settings=FreemiumSettings(enabled=true,eligibleServers=listOf("server"))
        store.save(settings,"fixture",now)
        assertEquals(180,store.settings().temporarySeconds)
        assertEquals(50_000_000L,store.settings().temporaryBytes)
        store.save(settings.copy(temporarySeconds=120,temporaryBytes=20_000_000),"fixture",now)
        assertEquals(120,FreemiumStore(path,applicationJson()).settings().temporarySeconds)
        assertEquals(20_000_000L,store.settings().temporaryBytes)
        assertFailsWith<IllegalArgumentException>{store.save(settings.copy(temporarySeconds=181),"fixture",now)}
        assertFailsWith<IllegalArgumentException>{store.save(settings.copy(temporaryBytes=50_000_001),"fixture",now)}
    }
    @Test fun temporaryQuotaIdempotencyOwnershipAndPersistence()=runBlocking<Unit> {
        enable();val a=service.start(owner,request,"fixture");val b=service.start(owner,request,"fixture")
        assertEquals(a.id,b.id);assertEquals(1,pg.creates)
        assertEquals(180L,a.remainingSeconds);assertEquals(50_000_000L,a.remainingBytes)
        assertEquals(now+180_000,pg.user!!.expiresAtEpochMillis);assertEquals(50_000_000L,pg.user!!.quotaBytes)
        assertEquals(404,assertFailsWith<FreemiumProblem>{service.status(a.id,"other-installation")}.status)
        assertEquals(a.id,FreemiumService(FreemiumStore(path,applicationJson()),pg){now}.status(a.id,owner).id)
        assertTrue(pg.user!!.username.startsWith("fm_"));assertTrue(pg.user!!.note!!.startsWith("SPD_FREEMIUM:"))
    }
    @Test fun verifiedRewardAndRenewalKeepCredentialsAndUseAbsoluteQuota()=runBlocking<Unit> {
        enable();val a=service.start(owner,request,"fixture");val credential=pg.user!!.username
        val offer=service.offer(a.id,owner);pg.user=pg.user!!.copy(usedBytes=3_000_000)
        service.reward(VerifiedReward("transaction1",offer.customData,now))
        val first=service.status(a.id,owner)
        assertEquals(1800L,first.remainingSeconds);assertEquals(250_000_000L,first.remainingBytes)
        assertEquals(credential,pg.user!!.username);assertEquals(1,pg.creates);assertEquals(1,first.rewardCount)
        service.reward(VerifiedReward("transaction1",offer.customData,now));assertEquals(1,service.status(a.id,owner).rewardCount)
        assertFailsWith<FreemiumProblem>{service.reward(VerifiedReward("transaction2",offer.customData,now))}
        val next=service.offer(a.id,owner);pg.user=pg.user!!.copy(usedBytes=10_000_000)
        service.reward(VerifiedReward("transaction3",next.customData,now))
        assertEquals(260_000_000L,pg.user!!.quotaBytes);assertEquals(2,service.status(a.id,owner).rewardCount)
    }
    @Test fun lostRemoteUpdateIsRetriedWithoutDoubleGrant()=runBlocking<Unit> {
        enable();val a=service.start(owner,request,"fixture");val offer=service.offer(a.id,owner)
        pg.fail=true
        assertFailsWith<IllegalStateException>{service.reward(VerifiedReward("transaction",offer.customData,now))}
        assertFalse(store.session(a.id).applied)
        pg.fail=false;service.reward(VerifiedReward("transaction",offer.customData,now))
        assertEquals(1,service.status(a.id,owner).rewardCount);assertEquals(250_000_000L,pg.user!!.quotaBytes)
    }
    @Test fun trafficTimeAndDisabledSwitchStopOnlyOwnedCredential()=runBlocking<Unit> {
        enable();val a=service.start(owner,request,"fixture")
        pg.user=pg.user!!.copy(usedBytes=50_000_000)
        assertEquals(0L,service.status(a.id,owner).remainingBytes);assertEquals("disabled",pg.user!!.status)
        assertFailsWith<FreemiumProblem>{service.profile(a.id,owner)}
        enable(FreemiumSettings(enabled=false));service.reconcile();assertEquals("disabled",pg.user!!.status)
    }
    @Test fun revalidationRevokesNewlyObservedExhaustionInSamePass()=runBlocking<Unit> {
        enable();service.start(owner,request,"fixture")
        pg.user=pg.user!!.copy(usedBytes=50_000_001)
        service.reconcile();assertEquals("disabled",pg.user!!.status)
    }
    @Test fun expiredSessionIsExplicitlyRevokedAfterLongBackendOutage()=runBlocking<Unit> {
        enable();val a=service.start(owner,request,"fixture")
        assertEquals(50_000_000L,a.grantedBytes)
        now+=600_000
        service.reconcile()
        assertEquals("disabled",pg.user!!.status)
        assertEquals("STOPPED",service.status(a.id,owner).state)
        assertTrue(store.session(a.id).applied)
    }
    @Test fun explicitRevocationRetriesAfterProviderFailureAndPreservesOwnership()=runBlocking<Unit> {
        enable();val a=service.start(owner,request,"fixture")
        pg.fail=true
        assertFailsWith<IllegalStateException>{service.stop(a.id,owner)}
        assertFalse(store.session(a.id).applied)
        assertEquals("STOPPED",store.session(a.id).state)
        pg.fail=false;service.reconcile()
        assertEquals("disabled",pg.user!!.status);assertTrue(store.session(a.id).applied)
        assertEquals(404,assertFailsWith<FreemiumProblem>{service.stop(a.id,"other-owner")}.status)
    }
    @Test fun expiryAndDailyLimitsAreNotClientControlled()=runBlocking<Unit> {
        enable(FreemiumSettings(enabled=true,eligibleServers=listOf("server"),dailySessions=1))
        val a=service.start(owner,request,"fixture");now+=181_000
        assertEquals(0L,service.status(a.id,owner).remainingSeconds)
        assertFailsWith<FreemiumProblem>{service.profile(a.id,owner)}
        assertEquals(429,assertFailsWith<FreemiumProblem>{service.start(owner,request.copy(operation="operation-key-0002"),"fixture")}.status)
    }
    @Test fun dailyGrantBudgetAndRewardCountBlockOffersBeforeLoadingAnotherAd()=runBlocking<Unit> {
        enable(FreemiumSettings(enabled=true,eligibleServers=listOf("server"),dailyRewards=1,dailyGrantedBytes=300_000_000))
        val a=service.start(owner,request,"fixture");val offer=service.offer(a.id,owner)
        service.reward(VerifiedReward("first",offer.customData,now))
        assertEquals(429,assertFailsWith<FreemiumProblem>{service.offer(a.id,owner)}.status)
    }
    @Test fun nativeIdentityMismatchNeverUpdatesAnExistingPremiumAccount()=runBlocking<Unit> {
        enable();pg.user=RemoteUser(100,"fm_"+"a".repeat(28),"active",now+120_000,50_000_000,0,"Premium fixture")
        // Missing identity maps to a new dedicated user; a reused/mismatching remote is refused during recovery.
        val a=service.start(owner,request,"fixture")
        pg.user=pg.user!!.copy(note="Premium fixture")
        assertEquals(503,assertFailsWith<FreemiumProblem>{service.status(a.id,owner)}.status)
    }

    @Test fun cleanupDeletesOnlyCatalogBoundExpiredFreemiumUsers()=runBlocking<Unit> {
        enable(FreemiumSettings(enabled=true,eligibleServers=listOf("server"),cleanupAfterMinutes=5))
        val a=service.start(owner,request,"fixture")
        service.stop(a.id,owner)
        now+=481_000
        assertEquals(1,service.cleanup())
        assertEquals(listOf(100L),pg.deleted)
        assertNotNull(store.session(a.id).cleanedAt)
        assertEquals("STOPPED",service.status(a.id,owner).state)
        assertEquals(0,service.cleanup())
    }
    @Test fun cleanupRefusesWrongIdentityAndRetainsRecordForRetry()=runBlocking<Unit> {
        enable(FreemiumSettings(enabled=true,eligibleServers=listOf("server"),cleanupAfterMinutes=5))
        val a=service.start(owner,request,"fixture");service.stop(a.id,owner)
        now+=481_000
        val owned=pg.user!!
        pg.user=owned.copy(username="premium-fixture",note="Premium fixture")
        assertEquals(0,service.cleanup());assertTrue(pg.deleted.isEmpty());assertNull(store.session(a.id).cleanedAt)
        pg.user=owned
        assertEquals(1,service.cleanup())
    }
    @Test fun schemaOneCatalogUpgradesWithoutLosingSessionOrPolicies()=runBlocking<Unit> {
        enable();val a=service.start(owner,request,"fixture")
        java.sql.DriverManager.getConnection("jdbc:sqlite:$path").use{db->db.createStatement().use{
            it.execute("ALTER TABLE sessions DROP COLUMN cleaned_at");it.execute("PRAGMA user_version=1")
        }}
        val upgraded=FreemiumStore(path,applicationJson())
        assertEquals(a.id,upgraded.session(a.id).id);assertTrue(upgraded.settings().enabled)
        assertNull(upgraded.session(a.id).cleanedAt)
    }

    @Test fun ssvOriginalBytesSignaturesBindingAndTimestamp() {
        val pair=KeyPairGenerator.getInstance("EC").apply{initialize(256)}.generateKeyPair()
        val verifier=AdMobSsv("123456",{if(it==1L)pair.public else null}){now}
        val raw="ad_network=1&ad_unit=123456&custom_data=${nonce()}&reward_amount=1&reward_item=freemium&timestamp=$now&transaction_id=abcdef"
        fun sign(value:String):String { val s=Signature.getInstance("SHA256withECDSA");s.initSign(pair.private);s.update(value.toByteArray());return value+"&signature="+Base64.getUrlEncoder().withoutPadding().encodeToString(s.sign())+"&key_id=1" }
        assertEquals("abcdef",verifier.verify(sign(raw)).transaction)
        assertFailsWith<FreemiumProblem>{verifier.verify(sign(raw).replace("reward_amount=1","reward_amount=2"))}
        assertFailsWith<FreemiumProblem>{verifier.verify(sign(raw.replace("ad_unit=123456","ad_unit=999999")))}
        assertFailsWith<SsvMalformed>{verifier.verify(sign(raw+"&ad_unit=123456"))}
        now+=700_000;assertFailsWith<FreemiumProblem>{verifier.verify(sign(raw))}
    }
    @Test fun signedConsoleSetupIsAcknowledgedWithoutBecomingAReward() {
        val pair=KeyPairGenerator.getInstance("EC").apply{initialize(256)}.generateKeyPair()
        val verifier=AdMobSsv("8354168432",{if(it==1L)pair.public else null}){now}
        fun sign(value:String):String {
            val sig=Signature.getInstance("SHA256withECDSA");sig.initSign(pair.private);sig.update(value.toByteArray())
            return value+"&signature="+Base64.getUrlEncoder().withoutPadding().encodeToString(sig.sign())+"&key_id=1"
        }
        val setup="ad_network=1&ad_unit=1234567890&reward_amount=1&reward_item=freemium&timestamp=$now&transaction_id=setup"
        assertNull(verifier.verifyOrSetup(sign(setup)))
        val misconfigured=AdMobSsv("1234567890",{pair.public}){now}
        assertNull(misconfigured.verifyOrSetup(sign(setup)))
        assertFailsWith<FreemiumProblem>{misconfigured.verify(sign(setup))}
        assertFailsWith<FreemiumProblem>{verifier.verify(sign(setup))}
        assertFailsWith<FreemiumProblem>{verifier.verifyOrSetup(sign(setup).replace("reward_amount=1","reward_amount=2"))}
        assertFailsWith<FreemiumProblem>{verifier.verifyOrSetup(sign(setup.replace("ad_unit=1234567890","ad_unit=999999")))}
        assertFailsWith<FreemiumProblem>{verifier.verifyOrSetup(sign(setup.replace("timestamp=$now","timestamp=${now-700_000}")))}
        val real=setup.replace("ad_unit=1234567890","ad_unit=8354168432")+"&custom_data="+nonce()
        assertNotNull(verifier.verifyOrSetup(sign(real)))
        assertEquals(0,pg.creates)
    }
    @Test fun ssvMalformedReasonsAndEncodedSignedContent() {
        val pair=KeyPairGenerator.getInstance("EC").apply{initialize(256)}.generateKeyPair()
        val rotated=KeyPairGenerator.getInstance("EC").apply{initialize(256)}.generateKeyPair()
        val verifier=AdMobSsv("123456",{when(it){1L->pair.public;2L->rotated.public;else->null}}){now}
        fun sign(value:String,id:Long=1,privateKey:java.security.PrivateKey=pair.private):String {
            val s=Signature.getInstance("SHA256withECDSA");s.initSign(privateKey);s.update(value.toByteArray())
            return "$value&signature=${Base64.getUrlEncoder().withoutPadding().encodeToString(s.sign())}&key_id=$id"
        }
        val data=nonce()
        val base="ad_network=1&ad_unit=123456&custom_data=${data.take(20)}%32${data.drop(21)}&reward_amount=1&reward_item=freemium&timestamp=$now&transaction_id=abcdef"
        assertEquals(data.replaceRange(20,21,"2"),verifier.verify(sign(base)).customData)
        assertEquals("abcdef",verifier.verify(sign(base,2,rotated.private)).transaction)
        val reordered=base.replace("reward_amount=1&reward_item=freemium","reward_item=freemium&reward_amount=1")
        assertEquals("abcdef",verifier.verify(sign(reordered)).transaction)
        assertEquals("SIGNATURE_MISSING",assertFailsWith<SsvMalformed>{verifier.verify(base)}.reason)
        assertEquals("SIGNATURE_ORDER_INVALID",assertFailsWith<SsvMalformed>{verifier.verify(sign(base).replace("&key_id=1","&key_id=1&extra=x"))}.reason)
        assertEquals("QUERY_DUPLICATE_KEY",assertFailsWith<SsvMalformed>{verifier.verify(sign(base+"&ad_unit=123456"))}.reason)
        assertEquals("QUERY_ENCODING_INVALID",assertFailsWith<SsvMalformed>{verifier.verify(sign(base.replace("%32","%ZZ")))}.reason)
        assertEquals("CUSTOM_DATA_INVALID",assertFailsWith<SsvMalformed>{verifier.verify(sign(base.replace("custom_data=${data.take(20)}%32${data.drop(21)}","custom_data=x")))}.reason)
    }
    @Test fun availabilityBlocksOnlyAdmissionsAndHonorsAnAlreadyIssuedReward()=runBlocking<Unit> {
        enable();val existing=service.start(owner,request,"fixture");val offer=service.offer(existing.id,owner)
        val identity=pg.user!!.username
        service.featureAvailability={false}
        assertEquals(503,assertFailsWith<FreemiumProblem>{service.start("another",request.copy(operation="different-operation-001"),"fixture")}.status)
        assertEquals(503,assertFailsWith<FreemiumProblem>{service.offer(existing.id,owner)}.status)
        assertEquals(existing.id,service.start(owner,request,"fixture").id)
        service.reconcile();assertEquals("TEMPORARY",service.status(existing.id,owner).state)
        assertEquals("active",pg.user!!.status)
        // Profile authorization reached the provider, not a feature-disabled rejection.
        pg.issued=listOf(IssuedProfile(PremiumServerSummary("server","ZZ","Fixture","Fixture","VLESS","tcp"),kotlinx.serialization.json.JsonObject(emptyMap())))
        assertEquals(existing.id,service.profile(existing.id,owner).session.id)
        service.reward(VerifiedReward("before-disable-reward",offer.customData,now))
        val rewarded=service.status(existing.id,owner)
        assertEquals(1,rewarded.rewardCount);assertEquals(identity,pg.user!!.username);assertEquals(1,pg.creates)
        service.reward(VerifiedReward("before-disable-reward",offer.customData,now));assertEquals(1,service.status(existing.id,owner).rewardCount)
        now+=1_801_000;service.reconcile();assertEquals("disabled",pg.user!!.status)
    }

    @Test fun disableDuringProvisioningPreservesOnlyTheAlreadyAdmittedSession()=runBlocking<Unit> {
        enable();var available=true;service.featureAvailability={available}
        val entered=CompletableDeferred<Unit>();val release=CompletableDeferred<Unit>()
        pg.beforeCreate={entered.complete(Unit);release.await()}
        val first=async {service.start(owner,request,"fixture")}
        entered.await();available=false;release.complete(Unit)
        val admitted=first.await();assertTrue(admitted.quotaApplied)
        assertEquals("TEMPORARY",service.status(admitted.id,owner).state)
        assertEquals(503,assertFailsWith<FreemiumProblem>{service.start("other",request.copy(operation="new-operation-after-disable"),"fixture")}.status)
        assertEquals(1,pg.creates)
    }

    private class FakePg:PasarGuard {
        override val configured=true
        var issued=emptyList<IssuedProfile>()
        var beforeCreate:suspend ()->Unit = {}
        var user:RemoteUser?=null;var creates=0;var fail=false;val deleted=mutableListOf<Long>()
        override suspend fun byId(id:Long)=user?.takeIf{it.id==id}
        override suspend fun byUsername(username:String)=user?.takeIf{it.username==username}
        override suspend fun create(username:String,marker:String,target:SyncTarget):RemoteUser {
            beforeCreate();creates++;return RemoteUser(100,username,"active",target.expiresAtEpochMillis,target.quotaBytes,0,marker).also{user=it}
        }
        override suspend fun update(id:Long,target:SyncTarget):RemoteUser {
            check(!fail);check(id==100L)
            return user!!.copy(status=if(target.disabled)"disabled" else "active",expiresAtEpochMillis=target.expiresAtEpochMillis,quotaBytes=target.quotaBytes).also{user=it}
        }
        override suspend fun delete(id:Long){check(user?.id==id);deleted+=id;user=null}
        override suspend fun profiles(id:Long)=issued
    }
}
