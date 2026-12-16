package app.spdvpn.backend.operations

import kotlinx.serialization.Serializable

@Serializable enum class NotificationKind { GENERAL, UPDATE, PREMIUM_PROMOTION }
@Serializable enum class Audience { ALL, FREE, PREMIUM }
@Serializable data class RegistrationRequest(
    val token: String, val installationId: String, val platform: String,
    val appVersionCode: Int, val appVersionName: String,
    val notificationsAllowed: Boolean = false, val marketingAllowed: Boolean = false,
    val testEnrollmentCode: String? = null,
) { override fun toString() = "RegistrationRequest(redacted)" }
@Serializable data class Accepted(val accepted: Boolean = true)
@Serializable data class NotificationDraft(
    val announcementId: String? = null,
    val title: String = "", val message: String = "",
    val localizedTitles: Map<String, String> = emptyMap(),
    val localizedMessages: Map<String, String> = emptyMap(),
    val kind: NotificationKind = NotificationKind.GENERAL,
    val audience: Audience = Audience.ALL,
    val platforms: List<String> = listOf("ANDROID_DIRECT", "ANDROID_PLAY"),
)
@Serializable data class NotificationView(val id: String, val draft: NotificationDraft, val createdAt: Long, val updatedAt: Long)
@Serializable data class SendRequest(val operationKey: String, val confirmBulk: Boolean = false, val testDevice: String? = null)
@Serializable data class JobView(
    val id: String, val notificationId: String, val status: String,
    val targets: Int, val providerAccepted: Int, val failed: Int, val skipped: Int,
    val attempts: Int, val createdAt: Long, val updatedAt: Long, val nextAttemptAt: Long?,
    val test: Boolean, val lastError: String? = null, val deviceDeliveryVerified: Boolean = false,
)
@Serializable data class TestDevice(val handle: String, val label: String = "دستگاه آزمون مجاز")
@Serializable data class PairingCode(val code: String, val expiresAt: Long)
@Serializable data class AnalyticsSnapshot(
    val status: String, val updatedAt: Long? = null, val timeZone: String = "UTC",
    val dailyActiveUsers: Long? = null, val weeklyActiveUsers: Long? = null, val monthlyActiveUsers: Long? = null,
    val connectionSuccesses: Long? = null, val connectionFailures: Long? = null,
    val freeEvents: Long? = null, val premiumEvents: Long? = null,
    val daily: List<ChartPoint> = emptyList(), val reason: String? = null,
)
@Serializable data class ChartPoint(val date: String, val count: Long)
@Serializable data class OperationalDashboard(
    val generatedAt: Long, val windowDays: Int, val windowStart: Long,
    val registeredInstallations: Long, val activeNotificationRegistrations: Long,
    val estimatedConnectedSessions: Long, val heartbeatTtlSeconds: Long,
    val providerAccepted: Long, val sendFailures: Long, val versions: Map<String, Long>,
    val activeSubscriptions: Long? = null, val expiredSubscriptions: Long? = null,
    val subscriptionStatus: String = "UNAVAILABLE_NO_ACCOUNT_DATABASE",
    val analytics: AnalyticsSnapshot, val validationOnly: Boolean = false, val deliveryMode:String="PAUSED", val recentErrors: List<OperationalError>,
)
@Serializable data class OperationalError(val code: String, val at: Long)
/** Fixed exceptions only; never accepts SDK/backend exception messages. */
class OperationException(val status: Int, val code: String) : RuntimeException(code)
data class VerifiedAudience(val tier: Audience = Audience.FREE, val subject: String? = null, val validUntil: Long = Long.MAX_VALUE)
fun interface AccountAudienceResolver {
    suspend fun resolve(authorization: String?): VerifiedAudience
    suspend fun current(subject: String): VerifiedAudience = throw OperationException(503,"ACCOUNT_VERIFICATION_UNAVAILABLE")
}
fun interface MessagingAdapter {
    suspend fun send(token: String, payload: Map<String, String>): SendOutcome
    val retryAfterMillis: Long get() = 0L
}
enum class SendOutcome { ACCEPTED, UNREGISTERED, INVALID_REGISTRATION, RETRYABLE, CONFIGURATION, INVALID_PAYLOAD }
fun interface AnalyticsAdapter { suspend fun fetch(days: Int): AnalyticsSnapshot
    val sourceKey: String get() = "configured-adapter"
}

@Serializable class IssuedInstallation(val installationId: String, val credential: String) {
    override fun toString() = "IssuedInstallation(redacted)"
}
@Serializable data class InstallationRotation(val installationId: String, val operationKey: String)
@Serializable data class SubscriptionTotals(val active: Long, val expired: Long)
fun interface SubscriptionSource { suspend fun totals(): SubscriptionTotals }
enum class DeliveryMode { PAUSED, TEST_ONLY, ALL }
