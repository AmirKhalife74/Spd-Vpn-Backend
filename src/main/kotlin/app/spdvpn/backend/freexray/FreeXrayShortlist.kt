package app.spdvpn.backend.freexray

/** Soft diversity constraints: rank each new network/source/country before repeated ones. */
internal fun diverseFreeShortlist(
    candidates: List<Pair<FreeXrayCandidate, Int>>,
): List<Pair<FreeXrayCandidate, Int>> {
    val remaining = candidates.distinctBy { it.first.endpointId }.toMutableList()
    val selected = mutableListOf<Pair<FreeXrayCandidate, Int>>()
    val networks = mutableMapOf<String, Int>()
    val sources = mutableMapOf<String, Int>()
    val countries = mutableMapOf<String, Int>()
    fun network(c: FreeXrayCandidate): String = c.profile.host.let { host ->
        if (':' in host) host.split(':').take(3).joinToString(":") else host.substringBeforeLast('.')
    }
    while (remaining.isNotEmpty() && selected.size < 10) {
        val next = remaining.minWith(compareBy<Pair<FreeXrayCandidate, Int>> {
            (networks[network(it.first)] ?: 0) * 4 +
                (sources[it.first.sourceId] ?: 0) +
                (it.first.countryCode?.let { country -> countries[country] } ?: 0)
        }.thenByDescending { it.second }.thenBy { it.first.endpointId })
        remaining.remove(next)
        selected += next
        networks.merge(network(next.first), 1, Int::plus)
        sources.merge(next.first.sourceId, 1, Int::plus)
        next.first.countryCode?.let { countries.merge(it, 1, Int::plus) }
    }
    return selected
}
