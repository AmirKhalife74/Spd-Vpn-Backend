package app.spdvpn.backend.freexray

import kotlin.test.*

class FreeXrayShortlistTest {
    private fun candidate(n: Int, host: String, source: String = "a", country: String? = null) =
        FreeXrayCandidate("id-$n", source, 1, 999999, RealityProfile(host, 443,
            "b1668f83-e366-4a05-83c0-02811fba63fc", "example.org", "chrome", "key", "", "", ""),
            countryCode = country) to (100 - n)

    @Test fun capsDeduplicatesAndDiversifiesHealthyInputs() {
        val crowded = (1..15).map { candidate(it, "1.1.1.$it") }
        val diverse = candidate(16, "8.8.8.8", "b", "JP")
        val result = diverseFreeShortlist(crowded + diverse + crowded)
        assertEquals(10, result.size)
        assertEquals(10, result.map { it.first.endpointId }.distinct().size)
        assertEquals(diverse, result[1])
        assertEquals(crowded.first(), result.first())
    }
    @Test fun neverInventsCandidatesOrRequiresCountryMetadata() {
        assertTrue(diverseFreeShortlist(emptyList()).isEmpty())
        val available = (1..3).map { candidate(it, "1.1.1.$it") }
        assertEquals(available, diverseFreeShortlist(available))
    }
}
