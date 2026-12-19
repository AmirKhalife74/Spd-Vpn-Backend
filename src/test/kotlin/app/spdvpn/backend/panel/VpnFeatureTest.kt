package app.spdvpn.backend.panel

import app.spdvpn.backend.applicationJson
import app.spdvpn.backend.premium.*
import java.nio.file.Files
import kotlinx.coroutines.runBlocking
import kotlin.test.*
import kotlin.time.Duration.Companion.seconds

class VpnFeatureTest {
 @Test fun defaultsCombinationsPersistenceAndUnrelatedContent()=runBlocking {
  val file=Files.createTempDirectory("feature-policy").resolve("panel.json")
  val db=PremiumDatabase(file.resolveSibling("accounts.sqlite"));db.initialize(1000)
  val announcements=AnnouncementStore(db,applicationJson(),System::currentTimeMillis);announcements.initialize(emptyList())
  fun panel()=PanelService(FilePanelContentStore(file,applicationJson()),announcements,ClientPresenceTracker(150.seconds,System::currentTimeMillis))
  var p=panel();assertEquals(VpnFeatureAvailability(),p.vpnFeatures())
  assertEquals(VpnFeatureAvailability(),applicationJson().decodeFromString(PanelContentSnapshot.serializer(),"{}").vpnFeatures)
  val release=p.createRelease(ReleaseDraft(ClientPlatform.ANDROID_DIRECT,14,"1.2.1","https://example.test/a.apk","a".repeat(64),"notes"))
  var revision=0L
  for((free,fm) in listOf(false to true,false to false,true to false,true to true)) {
   val saved=p.updateVpnFeatures(VpnFeatureUpdate(free,fm,revision));revision++
   assertEquals(revision,saved.revision);p=panel();assertEquals(saved,p.vpnFeatures())
   for(channel in ClientPlatform.entries){val b=p.bootstrap(channel,13);assertEquals(saved,b.vpnFeatures)}
   assertEquals(release.id,p.releases().single().id)
   assertEquals(409,assertFailsWith<PremiumProblem>{p.updateVpnFeatures(VpnFeatureUpdate(true,true,revision-1))}.status)
   assertEquals(saved,p.vpnFeatures())
  }
 }
}
