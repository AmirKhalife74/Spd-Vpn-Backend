package app.spdvpn.backend.panel

import kotlinx.serialization.Serializable

@Serializable
enum class ClientPlatform {
    ANDROID_DIRECT,
    ANDROID_PLAY,
    DESKTOP_MACOS,
    DESKTOP_WINDOWS,
}

@Serializable
enum class AnnouncementSeverity {
    INFO,
    SUCCESS,
    WARNING,
    CRITICAL,
}

@Serializable
data class ManagedRelease(
    val id: String,
    val platform: ClientPlatform,
    val versionCode: Int,
    val versionName: String,
    val downloadUrl: String,
    val sha256: String,
    val changelog: String,
    val mandatory: Boolean,
    val minimumSupportedVersionCode: Int,
    val enabled: Boolean,
    val publishedAtEpochMillis: Long,
    val published: Boolean = true, // Legacy API requests retain their publication semantics.
    val notificationsEnabled: Boolean = true,
    val reminderIntervalSeconds: Long = 86_400,
    val localizedChangelogs: Map<String, String> = emptyMap(),
    val telegramUrl: String? = null,
)

@Serializable
data class ReleaseDraft(
    val platform: ClientPlatform,
    val versionCode: Int,
    val versionName: String,
    val downloadUrl: String,
    val sha256: String,
    val changelog: String,
    val mandatory: Boolean = false,
    val minimumSupportedVersionCode: Int = 1,
    val enabled: Boolean = true,
    val published: Boolean = true, // Legacy API requests retain their publication semantics.
    val notificationsEnabled: Boolean = true,
    val reminderIntervalSeconds: Long = 86_400,
    val localizedChangelogs: Map<String, String> = emptyMap(),
    val telegramUrl: String? = null,
)

@Serializable
data class ManagedAnnouncement(
    val id: String,
    val title: String,
    val message: String,
    val severity: AnnouncementSeverity,
    val platforms: List<ClientPlatform> = emptyList(),
    val minimumVersionCode: Int? = null,
    val maximumVersionCode: Int? = null,
    val startsAtEpochMillis: Long,
    val endsAtEpochMillis: Long? = null,
    val dismissible: Boolean = true,
    val enabled: Boolean = true,
    val createdAtEpochMillis: Long,
    val version: Int = 1,
    val publicationId: String? = null,
    val notificationAudience: String = "ALL",
    val marketing: Boolean = false,
    val localizedTitles: Map<String, String> = emptyMap(),
    val localizedMessages: Map<String, String> = emptyMap(),
)

@Serializable
data class AnnouncementHistoryItem(val announcement: ManagedAnnouncement, val active: Boolean)

@Serializable
data class AnnouncementDraft(
    val title: String = "",
    val message: String = "",
    val severity: AnnouncementSeverity = AnnouncementSeverity.INFO,
    val platforms: List<ClientPlatform> = emptyList(),
    val minimumVersionCode: Int? = null,
    val maximumVersionCode: Int? = null,
    val startsAtEpochMillis: Long? = null,
    val endsAtEpochMillis: Long? = null,
    val dismissible: Boolean = true,
    val enabled: Boolean = true,
    val localizedTitles: Map<String, String> = emptyMap(),
    val localizedMessages: Map<String, String> = emptyMap(),
)

@Serializable
data class ServerRecommendation(
    val countryCode: String? = null,
    val serverId: String? = null,
    val title: String,
    val message: String,
    val enabled: Boolean = true,
    val updatedAtEpochMillis: Long,
)

@Serializable
data class RecommendationDraft(
    val countryCode: String? = null,
    val serverId: String? = null,
    val title: String,
    val message: String,
    val enabled: Boolean = true,
)

@Serializable
data class VpnFeatureAvailability(val freeEnabled: Boolean = true, val freemiumEnabled: Boolean = true, val revision: Long = 0)

@Serializable
data class VpnFeatureUpdate(val freeEnabled: Boolean, val freemiumEnabled: Boolean, val expectedRevision: Long)

@Serializable
data class PanelContentSnapshot(
    val schemaVersion: Int = 1,
    val releases: List<ManagedRelease> = emptyList(),
    val announcements: List<ManagedAnnouncement> = emptyList(),
    val recommendation: ServerRecommendation? = null,
    val premiumPurchase: PremiumPurchaseSettings = PremiumPurchaseSettings(),
    val vpnFeatures: VpnFeatureAvailability = VpnFeatureAvailability(),
    val androidApk: HostedApk? = null,
    val androidApkDraft: HostedApk? = null,
)

@Serializable
data class PremiumPurchaseSettings(
    val premiumPurchaseUrl: String? = null,
    val premiumPurchaseEnabled: Boolean = false,
)

@Serializable
data class AppUpdate(
    val versionCode: Int,
    val versionName: String,
    val downloadUrl: String,
    val sha256: String,
    val changelog: String,
    val required: Boolean,
    val publishedAtEpochMillis: Long,
    val releaseId: String = "",
    val reminderIntervalSeconds: Long = 86_400,
    val localizedChangelogs: Map<String, String> = emptyMap(),
    val telegramUrl: String? = null,
    val distribution: String = "APK",
)

@Serializable
data class AppBootstrapData(
    val serverTimeEpochMillis: Long,
    val heartbeatIntervalSeconds: Int,
    val update: AppUpdate? = null,
    val announcements: List<ManagedAnnouncement> = emptyList(),
    val recommendation: ServerRecommendation? = null,
    val vpnFeatures: VpnFeatureAvailability = VpnFeatureAvailability(),
)

@Serializable
data class ClientHeartbeatRequest(
    val sessionId: String,
    val installationId: String,
    val platform: ClientPlatform,
    val appVersionCode: Int,
    val appVersionName: String,
    val serverId: String? = null,
    val serverCountryCode: String? = null,
    val protocol: String? = null,
    val connectedAtEpochMillis: Long,
)

@Serializable
data class ClientDisconnectRequest(
    val sessionId: String,
)

@Serializable
data class PresenceAcceptedData(
    val accepted: Boolean = true,
    val activeConnections: Int,
    val expiresAfterSeconds: Int,
)

@Serializable
data class CountSummary(
    val label: String,
    val count: Int,
)

@Serializable
data class PresenceDashboard(
    val activeConnections: Int,
    val uniqueActiveInstallations: Int,
    val byCountry: List<CountSummary>,
    val byProtocol: List<CountSummary>,
    val byVersion: List<CountSummary>,
    val generatedAtEpochMillis: Long,
)

@Serializable
data class AdminDashboardData(
    val presence: PresenceDashboard,
    val enabledReleaseCount: Int,
    val activeAnnouncementCount: Int,
    val recommendationEnabled: Boolean,
)
