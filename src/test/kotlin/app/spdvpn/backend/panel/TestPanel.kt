package app.spdvpn.backend.panel

import app.spdvpn.backend.applicationJson
import app.spdvpn.backend.premium.PremiumDatabase
import java.nio.file.Path
import kotlin.time.Duration.Companion.seconds

internal suspend fun testPanel(path: Path, clock: () -> Long = System::currentTimeMillis): PanelService {
    val announcements = AnnouncementStore(PremiumDatabase(path), applicationJson(), clock)
    announcements.initialize(emptyList())
    return PanelService(InMemoryPanelContentStore(), announcements, ClientPresenceTracker(150.seconds, clock), clock = clock)
}
