package app.spdvpn.backend.panel

import app.spdvpn.backend.api.ApiBadRequestException
import java.net.URI
import java.net.URLDecoder

internal fun validPlayReleaseUrl(value: String): Boolean = runCatching {
    val u=URI(value)
    u.scheme=="https" && u.host=="play.google.com" && u.path=="/store/apps/details" &&
        u.rawUserInfo==null && u.port in listOf(-1,443) && u.fragment==null &&
        u.rawQuery?.split('&')?.filter { it.substringBefore('=')=="id" }?.let {
            it.size==1 && URLDecoder.decode(it.single().substringAfter('=',""),"UTF-8")=="io.spdvpn.android"
        }==true
}.getOrDefault(false)

internal fun validateUpdatePolicy(minimum: Int, version: Int, reminder: Long, notes: String,
    translations: Map<String,String>, telegram: String?) {
    if (minimum !in 1..version || reminder !in 60..2_592_000 || notes.length>4000 ||
        translations.keys.any { it !in setOf("en","fa") } || translations.values.any { it.trim().length>4000 })
        throw ApiBadRequestException("Invalid update policy")
    if (!telegram.isNullOrBlank() && !runCatching { URI(telegram.trim()).let {
            it.scheme=="https" && it.host=="t.me" && it.rawUserInfo==null &&
                it.port in listOf(-1,443) && it.fragment==null && it.path.matches(Regex("/[A-Za-z0-9_]{5,64}(/[0-9]+)?")) && it.rawQuery==null
        } }.getOrDefault(false)) throw ApiBadRequestException("Use a public HTTPS Telegram channel or post URL")
}
