# Free Xray Phase 1

The API returns an empty catalog at `GET /v2/free/servers` (generation 0). The profile route always returns 404 with `Cache-Control: no-store`. Source approval allows collection only. Phase 2 must add health-qualified publication.

The collector is disabled unless the backend process receives `FREE_XRAY_DATABASE_PATH`, a distinct path on writable storage. Supply `FREE_XRAY_SOURCE_HOSTS` as a comma-separated list of exact HTTPS hostnames and `FREE_XRAY_CATALOG_KEY` as a Base64-encoded 32-byte secret. Retain the same key when restarting or restoring the catalog. Configuration errors disable collection and log a sanitized error. The legacy API and Premium services remain available.

Administrators can register a source from the free-server page. Record the operator's permission to fetch, health-check, and redistribute credentials for public use before approval. Keep secrets out of the permission note. The source is fetched approximately every 15 minutes while approved. Only enroll sources whose operators allow this cadence. Pause stops collection and invalidates its candidates. Withdrawal is terminal. Sources can be replaced by registering and approving a new entry.

Phase 1 accepts plain-text or Base64 VLESS REALITY over TCP/RAW. Profiles expire according to the source TTL, measured from the last successful fetch. An invalid or unavailable feed does not extend the expiry. Changes to credential material increment the profile revision, as does reappearance after removal or expiry. Phase 2 should identify probe work by endpoint ID, source ID, and revision and recheck eligibility before publication.
