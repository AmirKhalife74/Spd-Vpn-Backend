package app.spdvpn.backend.freemium

import kotlinx.serialization.json.*
import java.net.URI
import java.net.URLDecoder
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.security.KeyFactory
import java.security.PublicKey
import java.security.Signature
import java.security.spec.X509EncodedKeySpec
import java.time.Duration
import java.util.Base64

internal data class VerifiedReward(val transaction: String, val customData: String, val timestamp: Long)
internal class SsvMalformed(val reason: String, val unverifiedOfferRef: String? = null): RuntimeException(reason)
private fun diagnosticOfferRef(value:String?):String? = value?.takeIf { it.matches(Regex("[A-Za-z0-9_-]{43}")) }
    ?.let { java.security.MessageDigest.getInstance("SHA-256").digest(it.toByteArray(Charsets.UTF_8)).take(6).joinToString("") { byte -> "%02x".format(byte) } }
/** Verifies the original escaped bytes. Never reconstruct the signed query from decoded parameters. */
class AdMobSsv(private val unit: String, private val keys: (Long)->PublicKey?, private val now: ()->Long=System::currentTimeMillis) {
    internal fun verify(raw: String): VerifiedReward = reward(validated(raw))
    /** AdMob's signed console URL check uses its placeholder unit. Acknowledge only; never grant. */
    internal fun verifyOrSetup(raw:String):VerifiedReward? {
        val values=validated(raw)
        return if(values["ad_unit"]=="1234567890")null else reward(values)
    }
    private fun reward(values:Map<String,String>):VerifiedReward {
        if(values["ad_unit"]=="1234567890" || values["ad_unit"]!=unit)fmFail(403,"SSV_REWARD_MISMATCH")
        val ref=diagnosticOfferRef(values["custom_data"])
        val transaction=values["transaction_id"]?.takeIf { it.matches(Regex("[A-Za-z0-9_-]{1,128}")) } ?: throw SsvMalformed("TRANSACTION_ID_INVALID",ref)
        val data=values["custom_data"]?.takeIf { it.matches(Regex("[A-Za-z0-9_-]{43}")) } ?: throw SsvMalformed("CUSTOM_DATA_INVALID")
        return VerifiedReward(transaction,data,values.getValue("timestamp").toLong())
    }
    private fun validated(raw:String):Map<String,String> {
        if(raw.length !in 50..8192)throw SsvMalformed("QUERY_LENGTH_INVALID")
        val parts=raw.split('&');val values=linkedMapOf<String,String>()
        try { for(part in parts) {
            val pair=part.split('=',limit=2);if(pair.size!=2)throw SsvMalformed("QUERY_PAIR_INVALID")
            val key=URLDecoder.decode(pair[0],Charsets.UTF_8);if(key in values)throw SsvMalformed("QUERY_DUPLICATE_KEY")
            values[key]=URLDecoder.decode(pair[1],Charsets.UTF_8)
        } } catch(error:SsvMalformed){throw error}
          catch(_:IllegalArgumentException){throw SsvMalformed("QUERY_ENCODING_INVALID")}
        val index=raw.indexOf("&signature=")
        if(index<0)throw SsvMalformed("SIGNATURE_MISSING")
        if(parts.takeLast(2).map { it.substringBefore('=') }!=listOf("signature","key_id"))throw SsvMalformed("SIGNATURE_ORDER_INVALID")
        val signature=values["signature"] ?: throw SsvMalformed("SIGNATURE_MISSING")
        val key=values["key_id"]?.toLongOrNull()?.let(keys) ?: fmFail(503,"SSV_KEY_UNAVAILABLE")
        val valid=runCatching { Signature.getInstance("SHA256withECDSA").run {
            initVerify(key);update(raw.substring(0,index).toByteArray(Charsets.UTF_8));verify(Base64.getUrlDecoder().decode(signature))
        } }.getOrDefault(false)
        if(!valid)fmFail(403,"SSV_SIGNATURE_INVALID")
        if(values["reward_amount"]!="1" || values["reward_item"]!="freemium")fmFail(403,"SSV_REWARD_MISMATCH")
        val timestamp=values["timestamp"]?.toLongOrNull() ?: throw SsvMalformed("TIMESTAMP_INVALID")
        if(timestamp<now()-600_000 || timestamp>now()+60_000)fmFail(403,"SSV_STALE")
        return values
    }
}

/** Fixed HTTPS origin, bounded body/time, no redirects and a 24h maximum key age. */
class GoogleSsvKeys(private val now: ()->Long=System::currentTimeMillis) {
    private var cached: Map<Long,PublicKey> = emptyMap();private var fetched=0L;private var attempted=0L
    @Synchronized fun key(id: Long): PublicKey? {
        if(now()-fetched<86_400_000 && cached.containsKey(id))return cached[id]
        if(now()-attempted<60_000)return null
        attempted=now()
        try {
            val client=okhttp3.OkHttpClient.Builder().proxy(java.net.Proxy.NO_PROXY)
                .followRedirects(false).followSslRedirects(false).callTimeout(5,java.util.concurrent.TimeUnit.SECONDS).build()
            val bytes=client.newCall(okhttp3.Request.Builder().url("https://www.gstatic.com/admob/reward/verifier-keys.json").build()).execute().use { response ->
                require(response.code==200)
                val body=requireNotNull(response.body).byteStream().use { it.readNBytes(65_537) }
                require(body.size<=65_536);body
            }
            val list=Json.parseToJsonElement(bytes.toString(Charsets.UTF_8)).jsonObject.getValue("keys").jsonArray
            require(list.size in 1..20)
            val next=list.associate { e ->
                val obj=e.jsonObject
                val encoded=obj.getValue("base64").jsonPrimitive.content
                obj.getValue("keyId").jsonPrimitive.long to KeyFactory.getInstance("EC").generatePublic(X509EncodedKeySpec(Base64.getDecoder().decode(encoded)))
            }
            cached=next;fetched=now()
        }catch(_:Exception){return null}
        return cached[id]
    }
}
