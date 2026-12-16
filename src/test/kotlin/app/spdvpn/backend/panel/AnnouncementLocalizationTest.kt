package app.spdvpn.backend.panel

import kotlinx.serialization.encodeToString
import app.spdvpn.backend.api.ApiBadRequestException
import app.spdvpn.backend.applicationJson
import java.nio.file.Files
import kotlinx.coroutines.runBlocking
import kotlin.test.*

class AnnouncementLocalizationTest {
    @Test fun `fallback is script independent and treats absent empty and blank content equally`() {
        for (lang in listOf("en", "fa", "en-US", "fa-IR")) {
            assertEquals("فارسی",AnnouncementLocalization.select(" فارسی ",emptyMap(),lang))
            assertEquals("English",AnnouncementLocalization.select("English",emptyMap(),lang))
            assertEquals("فارسی",AnnouncementLocalization.select(null,mapOf("fa" to "فارسی"),lang))
            assertEquals("English",AnnouncementLocalization.select(null,mapOf("en" to "English"),lang))
        }
        for (blank in listOf(null,""," \n\t","\u00a0")) {
            assertNull(AnnouncementLocalization.select(blank,mapOf("en" to " ","fa" to "\t"),"en"))
            assertEquals("فارسی",AnnouncementLocalization.select(blank,mapOf("en" to " ","fa" to "فارسی"),"en"))
        }
        assertEquals("English",AnnouncementLocalization.select("Legacy",mapOf("en" to "English","fa" to "فارسی"),"en"))
        assertEquals("فارسی",AnnouncementLocalization.select("Legacy",mapOf("en" to "English","fa" to "فارسی"),"fa"))
    }
    @Test fun `new maps persist across restart and legacy API fields remain populated`() = runBlocking<Unit> {
        val file=Files.createTempFile("localized-announcement", ".sqlite")
        try {
            val panel=testPanel(file)
            val notice=panel.createAnnouncement(AnnouncementDraft(localizedTitles=mapOf("fa" to " عنوان ","en" to "  "),
                localizedMessages=mapOf("fa" to "متن فارسی")))
            assertEquals("عنوان",notice.title)
            assertEquals("متن فارسی",notice.message)
            assertEquals(mapOf("fa" to "عنوان"),notice.localizedTitles)
            assertEquals(notice,testPanel(file).bootstrap(ClientPlatform.ANDROID_PLAY,13).announcements.single())
            val encoded=applicationJson().encodeToString(ManagedAnnouncement.serializer(),notice)
            assertTrue(encoded.contains("localizedTitles"))
            val old="""{"id":"old","title":"Legacy","message":"Body","severity":"INFO","startsAtEpochMillis":1,"createdAtEpochMillis":1}"""
            assertTrue(applicationJson().decodeFromString(ManagedAnnouncement.serializer(),old).localizedTitles.isEmpty())
            assertFailsWith<ApiBadRequestException> { panel.createAnnouncement(AnnouncementDraft(title=" \n",message="Body")) }
            assertFailsWith<ApiBadRequestException> { panel.createAnnouncement(AnnouncementDraft(title="Title",localizedMessages=mapOf("fa" to " \n"))) }
        } finally { Files.deleteIfExists(file) }
    }
    @Test fun `worst case bilingual data payload fits Firebase limit and does not split surrogate pairs`() {
        val content=AnnouncementLocalization.pushContent("😀".repeat(40),"😀".repeat(1000),
            mapOf("en" to "😀".repeat(40),"fa" to "😀".repeat(40)),
            mapOf("en" to "😀".repeat(1000),"fa" to "😀".repeat(1000)))
        val payload=content+mapOf("route" to "announcement","announcementId" to "a".repeat(128),
            "publicationId" to "p".repeat(128),"announcementVersion" to "2147483647","notificationKind" to "PREMIUM_PROMOTION")
        val raw=applicationJson().encodeToString(payload)
        assertTrue(raw.toByteArray().size < 4096)
        content.values.forEach { assertFalse(it.last().isHighSurrogate()) }
    }
}
