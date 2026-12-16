package app.spdvpn.backend.panel

import app.spdvpn.backend.api.ApiBadRequestException
import app.spdvpn.backend.applicationJson
import java.nio.file.Files
import kotlinx.coroutines.runBlocking
import kotlin.test.*

class AppUpdatesTest {
    private fun draft(platform:ClientPlatform=ClientPlatform.ANDROID_DIRECT, code:Int=14)=ReleaseDraft(platform,code,"1.2.1",
        if(platform==ClientPlatform.ANDROID_PLAY) "https://play.google.com/store/apps/details?id=io.spdvpn.android" else "https://example.org/spd.apk",
        "a".repeat(64),"Release notes")
    @Test fun `current outdated optional mandatory draft disabled and channel releases remain independent`() = runBlocking {
        val path=Files.createTempFile("update-metadata", ".sqlite")
        try {
            val panel=testPanel(path)
            val direct=panel.createRelease(draft().copy(published=false))
            assertNull(panel.bootstrap(ClientPlatform.ANDROID_DIRECT,13).update)
            panel.updateRelease(direct.id,draft().copy(published=true))
            assertNull(panel.bootstrap(ClientPlatform.ANDROID_DIRECT,14).update)
            assertFalse(panel.bootstrap(ClientPlatform.ANDROID_DIRECT,13).update!!.required)
            assertNull(panel.bootstrap(ClientPlatform.ANDROID_PLAY,13).update)
            val play=panel.createRelease(draft(ClientPlatform.ANDROID_PLAY,15).copy(minimumSupportedVersionCode=14,
                localizedChangelogs=mapOf("fa" to " بهبودها ","en" to " "),reminderIntervalSeconds=3600))
            val update=panel.bootstrap(ClientPlatform.ANDROID_PLAY,13).update!!
            assertTrue(update.required);assertEquals("PLAY",update.distribution);assertEquals(3600L,update.reminderIntervalSeconds)
            assertEquals(mapOf("fa" to "بهبودها"),update.localizedChangelogs)
            assertEquals(play.id,update.releaseId)
            panel.updateRelease(play.id,draft(ClientPlatform.ANDROID_PLAY,15).copy(notificationsEnabled=false))
            assertNull(panel.bootstrap(ClientPlatform.ANDROID_PLAY,13).update)
            assertNotNull(panel.bootstrap(ClientPlatform.ANDROID_DIRECT,13).update)
            panel.updateRelease(direct.id,draft().copy(mandatory=true))
            assertTrue(panel.bootstrap(ClientPlatform.ANDROID_DIRECT,13).update!!.required)
            panel.updateRelease(direct.id,draft().copy(enabled=false))
            assertNull(panel.bootstrap(ClientPlatform.ANDROID_DIRECT,13).update)
        } finally { Files.deleteIfExists(path) }
    }
    @Test fun `old serialized releases keep defaults and hosted policies preserve the verified artifact`() {
        val old="""{"id":"old","platform":"ANDROID_PLAY","versionCode":14,"versionName":"1.2.1","downloadUrl":"https://play.google.com/store/apps/details?id=io.spdvpn.android","sha256":"${"a".repeat(64)}","changelog":"Notes","mandatory":false,"minimumSupportedVersionCode":1,"enabled":true,"publishedAtEpochMillis":1}"""
        val release=applicationJson().decodeFromString(ManagedRelease.serializer(),old)
        assertTrue(release.published);assertTrue(release.notificationsEnabled);assertEquals(86_400L,release.reminderIntervalSeconds)
        val hosted=HostedApk("verified",14,"1.2.1",1234,"a".repeat(64),1,enabled=true,
            notificationsEnabled=false,localizedChangelogs=mapOf("fa" to "بهبودها"),minimumSupportedVersionCode=13)
        val metadata=hosted.release()
        assertEquals(hosted.sha256,metadata.sha256);assertEquals(APK_DOWNLOAD_URL,metadata.downloadUrl)
        assertFalse(metadata.notificationsEnabled);assertEquals(hosted.localizedChangelogs,metadata.localizedChangelogs)
        assertTrue(hosted.enabled) // Pausing notifications never disables the verified download.
    }
    @Test fun `invalid reminders minimum versions untrusted Play links and Telegram links are rejected`() = runBlocking {
        val path=Files.createTempFile("update-validation", ".sqlite")
        try {
            val panel=testPanel(path)
            for(value in listOf(draft().copy(reminderIntervalSeconds=0),draft().copy(minimumSupportedVersionCode=15),
                draft().copy(telegramUrl="https://t.me.evil.test/channel"),draft().copy(localizedChangelogs=mapOf("xx" to "Bad")),
                draft(ClientPlatform.ANDROID_PLAY).copy(downloadUrl="https://example.org/a.apk"),
                draft(ClientPlatform.ANDROID_PLAY).copy(downloadUrl="https://play.google.com/store/apps/details?id=io.spdvpn.other"))) {
                assertFailsWith<ApiBadRequestException> { panel.createRelease(value) }
            }
        } finally { Files.deleteIfExists(path) }
    }
}
