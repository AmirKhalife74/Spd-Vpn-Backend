package app.spdvpn.backend.freemium

import app.spdvpn.backend.premium.*
import kotlinx.serialization.json.*

/** PasarGuard is the traffic/expiry authority. This wrapper validates native isolation before any write. */
internal class NativeFreemiumPasarGuard(
    private val delegate: HttpPasarGuard,
    private val groups: Set<Long>,
    private val temporaryTemplateId: Long,
    private val rewardedTemplateId: Long,
    private val settings: ()->FreemiumSettings,
    private val now: ()->Long=System::currentTimeMillis,
): PasarGuard {
    override val configured get()=delegate.configured
    private var validatedAt=0L
    private var validatedSettings: FreemiumSettings?=null
    init { require(groups.size==1 && temporaryTemplateId>0 && rewardedTemplateId>0 && temporaryTemplateId!=rewardedTemplateId) }
    private fun requireNative(value:Boolean) { if(!value)fmFail(503,"FREEMIUM_NATIVE_SCOPE_INVALID") }
    private fun JsonObject.flag(key:String)=get(key)?.jsonPrimitive?.booleanOrNull
    private fun JsonObject.ids(key:String)=(get(key) as? JsonArray)?.map { it.jsonPrimitive.long }?.toSet()
    private fun JsonObject.objectOrEmpty(key:String)=get(key) as? JsonObject ?: buildJsonObject{}
    internal suspend fun validateConfiguration(expected: FreemiumSettings) = preflight(expected)
    private suspend fun preflight(expected: FreemiumSettings = settings()) {
        if(expected==validatedSettings && now()-validatedAt in 0..30_000)return
        val admin=delegate.freemiumRead("/api/admin")
        val role=admin.objectOrEmpty("role")
        requireNative(role.flag("is_owner")==false && admin["permission_overrides"].let { it==null || it is JsonNull })
        requireNative(role["name"]?.jsonPrimitive?.content=="SPD_Freemium_Runtime")
        val limits=role.objectOrEmpty("limits")
        requireNative(limits["max_users"]?.jsonPrimitive?.intOrNull?.let { it in 1..5000 }==true)
        requireNative(limits["expire_max"]?.jsonPrimitive?.longOrNull?.let { it in maxOf(expected.temporarySeconds,expected.rewardedSeconds).toLong()..7200L }==true)
        requireNative(limits["data_limit_max"]?.jsonPrimitive?.longOrNull?.let { it in maxOf(expected.temporaryBytes,expected.rewardedBytes)..100_000_000_000L }==true)
        val access=role.objectOrEmpty("access")
        requireNative(access.flag("require_template")==false && access.ids("allowed_group_ids")==groups &&
            access.ids("allowed_template_ids")==setOf(temporaryTemplateId,rewardedTemplateId))
        val permissions=role.objectOrEmpty("permissions")
        fun allowed(value:JsonElement):Boolean = when(value) {
            is JsonNull -> false
            is JsonPrimitive -> value.booleanOrNull==true
            is JsonObject -> (value["scope"]?.jsonPrimitive?.intOrNull ?: 0)>0
            else -> true
        }
        for(resource in listOf("admins","nodes","hosts","cores","settings","admin_roles","api_keys","client_templates","hwids"))
            requireNative(permissions.objectOrEmpty(resource).values.none(::allowed))
        for(resource in listOf("groups","templates"))for(action in listOf("create","update","delete"))
            requireNative(permissions.objectOrEmpty(resource)[action]?.let(::allowed)!=true)
        val users=permissions.objectOrEmpty("users")
        requireNative(users.flag("create")==true)
        for(action in listOf("read","update"))requireNative(users.objectOrEmpty(action)["scope"]?.jsonPrimitive?.intOrNull==1)
        for(action in listOf("reset_usage","revoke_sub","set_owner","activate_next_plan"))
            requireNative(users[action]==null || users[action] is JsonNull || users.flag(action)==false)
        val features=role.objectOrEmpty("features")
        requireNative(features.flag("can_use_reset_strategy")==false && features.flag("can_use_next_plan")==false)
        for(id in groups) {
            val group=delegate.freemiumRead("/api/group/$id")
            requireNative(group["id"]?.jsonPrimitive?.longOrNull==id && group["name"]?.jsonPrimitive?.content=="SPD_Freemium" && group.flag("is_disabled")==false &&
                (group["inbound_tags"] as? JsonArray)?.isNotEmpty()==true)
        }
        suspend fun validateTemplate(id:Long,seconds:Int,bytes:Long) {
            val t=delegate.freemiumRead("/api/user_template/$id")
            requireNative(t["id"]?.jsonPrimitive?.longOrNull==id && t["name"]?.jsonPrimitive?.content==
                (if(id==temporaryTemplateId) "SPD_Freemium_Temporary" else "SPD_Freemium_Rewarded") && t.ids("group_ids")==groups &&
                t.flag("is_disabled")==false && t.flag("reset_usages")==false &&
                t["status"]?.jsonPrimitive?.content=="active" && t["data_limit_reset_strategy"]?.jsonPrimitive?.content=="no_reset" &&
                t["expire_duration"]?.jsonPrimitive?.intOrNull==seconds && t["data_limit"]?.jsonPrimitive?.longOrNull==bytes)
            for(field in listOf("username_prefix","username_suffix"))requireNative(t[field].let { it==null || it is JsonNull || it.jsonPrimitive.content.isEmpty() })
            requireNative(t["extra_settings"].let { it==null || it is JsonNull })
        }
        validateTemplate(temporaryTemplateId,expected.temporarySeconds,expected.temporaryBytes)
        validateTemplate(rewardedTemplateId,expected.rewardedSeconds,expected.rewardedBytes)
        validatedSettings=expected;validatedAt=now()
    }
    override suspend fun create(username:String,marker:String,target:SyncTarget):RemoteUser {
        preflight()
        val expected=settings()
        requireNative(target.quotaBytes==expected.temporaryBytes && target.expiresAtEpochMillis?.let { it>now() && it<=now()+expected.temporarySeconds*1000L }==true)
        // Native template supplies bounded quota, expiry, groups, no_reset and new proxy credentials.
        return delegate.createFreemiumFromTemplate(username,marker,temporaryTemplateId)
    }
    override suspend fun update(id:Long,target:SyncTarget):RemoteUser {
        // Revocation must remain possible if an operator disables a group/template.
        if(!target.disabled)preflight()
        val user=delegate.byId(id) ?: fmFail(503,"FREEMIUM_REMOTE_MISSING")
        requireNative(user.username.startsWith("fm_") && user.note?.startsWith("SPD_FREEMIUM:")==true)
        requireNative(target.quotaBytes?.let { it>0 }==true && target.expiresAtEpochMillis?.let { it<=now()+maxOf(settings().temporarySeconds,settings().rewardedSeconds)*1000L }==true)
        // Absolute native user modification is retry-safe. Do not apply a relative-duration template
        // to an active user: it could extend expiry on retry or shrink a cumulative byte ceiling.
        // No proxy_settings, group_ids, reset_usage or next_plan is sent.
        return delegate.update(id,target)
    }
    override suspend fun byId(id:Long)=delegate.byId(id)
    override suspend fun byUsername(username:String)=delegate.byUsername(username)
    override suspend fun profiles(id:Long)=delegate.profiles(id)
    override fun close()=delegate.close()
}
