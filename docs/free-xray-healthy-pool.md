# Persistent Healthy Server Pool

The pool is independent of the diverse public shortlist (still at most ten). SQLite migration 9 stores one membership per endpoint, its source/revision, admission time, quarantine/failure state, and a persisted discovery latch. Default capacity is 50; discovery pauses at capacity and resumes strictly below 40 healthy endpoints. Equal to the refill threshold does not reopen discovery. Existing qualified records are adopted on upgrade within capacity. Existing members are not replaced because another endpoint has a better ranking.

## Retention and admission

All existing public-IP, DNS pinning, HTTPS, stability, throughput, source approval, source publication, revision and expiry gates still apply. The pool never extends profile TTL or infers new authorization. At capacity, only sources owning retained profiles are fetched at their existing allowed interval, and only retained endpoint identities are staged. This refreshes source validity, observes removal/revision changes, and avoids admitting new candidates from large feeds. Failed fetches do not renew expiry. Disabling collection still disables these refreshes; a retained endpoint eventually expires without renewed source evidence. Research-only profiles cannot occupy a production pool slot.

The existing Collector and Prober remain the only workers. Retained rechecks take precedence; discovery claims reserve vacancies transactionally, including in-flight leases, so parallel workers cannot oversubscribe capacity. While discovery is paused neither new nor previously failed non-pool candidates are claimed. Retained quarantines reserve a slot until confirmed failure. Confirmed failures have a 30-minute retry cooldown and are retried only when discovery has room. No endpoint credentials appear in pool statistics.

## Revalidation and quarantine

Admin settings: poolCapacity (1..500), poolRefillThreshold (1..capacity), poolRevalidationMinutes (1..60), poolVerifiedRevalidationMinutes (1..normal interval), poolQuarantineMinutes (1..15). Defaults: 50, 40, 5, 5, 2. Health validity is twice the normal recheck interval; an infrastructure outage does not extend it. Existing sweep/concurrency budgets still bound work, so choose an interval sustainable by the configured budget and actual benchmark duration.

A failed server-probe round includes the existing bounded retry. The first failed round immediately quarantines and excludes the endpoint from new catalog/profile responses. A second independent failed round releases its slot; a successful qualified recheck restores it. Infrastructure/benchmark failures do not increment the failure count. Stale health enters quarantine for independent revalidation, without pretending a confirmed relay failure. Source withdrawal, expiry, conflicting credentials and changed revision remove eligibility immediately. Capacity reductions retain the strongest existing members and release excess membership, without changing Android VPN sessions.

Existing passive client evidence prioritizes admission of prequalified endpoints and due retained rechecks; the bounded ranking adjustment and freshness rules remain unchanged. Single or repeated client failures do not quarantine, evict or bypass server checks. Client Verified is evidence, not unique-user attestation.

## Admin and compatibility

Authenticated GET /admin/api/free-xray/pool reports capacity, refill threshold, discovery state, healthy/retained/quarantined/confirmed-failure counts, Client Verified count and due rechecks. English/Persian cards and settings wrap on mobile. Approval records and independent collection/probing/publication switches are preserved.

No Android code changes are needed. Catalog refresh remains manual-only; the server does not push ranking or pool changes into active tunnels. A currently healthy active tunnel is preserved by the existing Android runtime. Premium, advertising, authentication, notifications and legacy API paths remain unchanged. The previously committed passive-health backend is included in this release; installed old Android versions simply do not report.

## Deployment and rollback

Test: ./gradlew --offline --max-workers=2 test :prober:test buildFatJar; npm run check; npm test; npm run test:free-xray-ui (provide SPD_BROWSER_EXECUTABLE when necessary).

Before rollout record the running image/revision and exact Compose chain. Make online SQLite snapshots of Free and Premium and verify integrity on copies. Save rendered configuration privately, then rehearse schema 7 -> 9 on a copy without network workers. Verify a copy of the pre-migration database still opens under the previous image. Capture a final quiescent archive before recreating only the API service. Keep prior images, configuration and source states.

Rollback stops only the candidate API, preserves the failed Free directory privately, restores the quiescent Free catalog snapshot and restarts the previous exact Compose/image chain. Do not feed schema 9 to a schema-7/8 binary. Keep current Premium/authentication data and shared volumes; no Premium database restoration is needed for this additive Free-only migration. Preserve the quiescent Premium snapshot as emergency recovery material. Never restore an old Premium snapshot over intervening account writes automatically.
