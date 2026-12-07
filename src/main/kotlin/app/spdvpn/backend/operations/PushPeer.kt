package app.spdvpn.backend.operations

/** Opt-in only for an explicitly trusted immediate proxy that overwrites this header; never trusts arbitrary XFF. */
fun pushPeer(peer:String,forwarded:String?,trustedPeers:Set<String>):String {
    if(peer !in trustedPeers) return peer
    val value=forwarded?.takeIf { it.length in 2..45 && it.all { c->c in "0123456789abcdefABCDEF:." } } ?: return peer
    val ipv4=value.split('.').let { parts->parts.size==4 && parts.all { it.toIntOrNull()?.let { number -> number in 0..255 }==true } }
    val ipv6=':' in value && runCatching { java.net.InetAddress.getByName(value) is java.net.Inet6Address }.getOrDefault(false)
    return if(ipv4 || ipv6) value else peer
}
