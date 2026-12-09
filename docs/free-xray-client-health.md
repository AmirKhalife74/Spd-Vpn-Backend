# Passive client evidence and ranking

This is an additive Free v2 change. Premium, v1/VPN Gate data, worker schedules, source permission evidence, source approval/publication switches and server qualification thresholds are unchanged. No production deployment is performed by this change.

## API and admission

A currently published profile response adds optional `reportReceipt`: a random per-fetch, HMAC-SHA256 signed grant binding the endpoint ID, exact revision and issue time. It is not an account/device identifier. Existing clients ignore it. New clients on old backends remain functional without reporting.

`POST /v2/free/client-health` requires JSON with only:

| Field | Meaning |
| --- | --- |
| receipt | Opaque grant, valid for 24 hours |
| endpointId, revision | Exact served endpoint/revision |
| outcome | SUCCESS or FAILURE |
| latencyMs | Coarse client HTTPS-verification latency; nullable on early failure |
| durationSeconds | Elapsed session duration |
| uploadBytes, downloadBytes | Aggregate proxy traffic, each bounded at 4 GiB |
| networkType | WIFI, CELLULAR, ETHERNET or UNKNOWN |
| failureCode | Only HTTPS_FAILED, DNS_FAILED, TLS_FAILED or VPN_NETWORK_UNAVAILABLE; null for success |

Admission enforces a 4096-byte body, three-second read limit, strict fields, signature, revision and elapsed-time bounds. SUCCESS requires at least 60 seconds since issuance, duration >=60 seconds, at least 256 KiB total and 16 KiB in each direction. FAILURE accepts a nonnegative elapsed duration so fast DNS/TLS failures are not silently discarded. An approved, publication-enabled, present, unexpired source profile with the exact revision must still exist. A relay may have failed server validation after the session: failure evidence remains admissible but cannot restore eligibility. Research-only/unpublished and withdrawn sources cannot supply reports.

No authentication account, IP, device ID, user agent, URL, profile credential or configuration is stored in the health table. Receipts are stored only as hashes. Unknown body fields are rejected without echoing them. Existing transport/proxy access logs are outside the health table; do not enable request-body logging. The caller's transport address is necessarily visible to the HTTPS service.

Replay keys are receipt-hash + outcome: one success and at most one later failure for the same attempt. Backend budgets are 240 POST attempts/minute globally before parsing, 120 accepted reports/minute globally and 20 reports/endpoint/10 minutes, with at most 50,000 rows. Android adds persistent 12 new reports/hour and endpoint/revision/outcome deduplication for 15 minutes, a private bounded retry queue and no debug-build reporting. These limits protect resources, not identity: anonymous clients are not attested or Sybil-resistant and a fabricated report with a legitimately obtained receipt remains possible.

## Scoring and Admin

Reports aggregate by endpoint and exact revision. Replays are not additional sessions; success followed by remote failure remains one attempt and contributes a failure to its success rate. Local Android network loss is counted separately and excluded from success-rate/ranking evidence. Successful-session count means sessions that crossed the stable-minute/traffic threshold, not unique users or flawless complete sessions. Last success uses server receipt time, not a supplied client clock.

Evidence weight decays exponentially with a one-day time constant. Confidence is min(weight / 20, 0.5). The displayed success rate is freshness-weighted. Client Verified requires at least three successful sessions across three distinct five-minute time buckets, rate >=80%, confidence >=15%, a success within 24 hours, and current independent server qualification/publication eligibility. With decay, a fourth session will generally be needed to cross the confidence threshold. The badge is operational evidence, not proof of independent people.

Only after evidence spans three five-minute buckets can it adjust ranking: round((successRate - 0.5) * 12 * confidence), bounded to +/-3 points. It does not modify `probe_health`, probe schedules, health TTL, source authorization, revision, expiry, DNS/IP pinning or publication eligibility. Server validation runs first; a failed, expired or unpublished endpoint remains absent regardless of reports. The diverse shortlist remains at most ten. Ranking changes affect subsequent catalog requests and never instruct an existing client tunnel to switch.

Authenticated `GET /admin/api/free-xray/client-health` returns at most 100 aggregate rows, including Client Verified, freshness-weighted success rate, successful/failed session counts, local network failures, last successful client connection, confidence and coarse latency. English/Persian cards wrap on mobile without horizontal scrolling. Raw receipts and credentials are never returned.

## Storage, rollout and rollback

Migration `008_client_health.sql` extends only the separate Free SQLite catalog. Rows older than seven days are ignored immediately and removed at startup and every 15 minutes, and on report acceptance. A cleanup error is retried on the next sweep without stopping workers. At most 15 minutes of deletion lag applies while the backend is running. A stopped service cannot run cleanup; startup removes expired rows before the retention job waits. Backup retention must follow the same policy independently.

Before deployment, quiesce and back up the Free SQLite database including its SQLite journal/WAL correctly; retain the paired previous image/environment. Deploy backend first, update/publish the client repository's privacy-policy addendum, then distribute a consent-version-2 release. Verify a real Free HTTPS session for at least 60 seconds with meaningful traffic and confirm one accepted report; manual refresh, manual disconnect, Premium and ads must behave as before. Debug sessions intentionally cannot populate production evidence.

Rollback of Android to the preceding release simply stops new reports. Older backend binaries enforce their supported schema ceiling: to roll back backend, stop only the affected candidate service and restore its pre-migration quiescent Free database backup with the previous image/environment. Do not point the old binary at schema 8 or alter Premium databases. Preserve the newer Free catalog securely for forward recovery; do not manually downgrade schema markers. Source permissions remain unchanged by migration.

## Local verification

- `./gradlew --offline --max-workers=2 test :prober:test`
- `npm run check && npm test`
- `SPD_BROWSER_EXECUTABLE='/path/to/chrome' npm run test:free-xray-ui`
- Android paired tests: `./gradlew --offline --max-workers=2 :androidApp:testPlayDebugUnitTest :androidApp:testDirectDebugUnitTest -Pspdvpn.debugAdPlacement=AFTER_MANUAL_CONNECT -Pspdvpn.firebaseDisabled=true`

Tests cover stable-minute and traffic thresholds, missing/reset metrics, local budgets, receipts/revisions, replay rejection, strict HTTP fields/body size, endpoint/global quotas, failure classification, freshness decay, retention, server-health supremacy, Admin authentication, bilingual layouts, consent upgrade and existing regression suites. The exact pinned SPD core additionally passed a separate private Unix-socket metrics contract check without a public listener or external traffic. That contract check is not a user-traffic benchmark.
