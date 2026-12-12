# Freemium Phase 1 — local implementation, not deployed

Freemium uses native PasarGuard quotas and a separate Android Xray session owner.
The feature is off by default. Free VPN Gate, Free interstitial placement/cooldown,
Premium credentials/sessions, authentication and notifications remain independent.
See [native preparation and blockers](pasarguard-native-5.6.0.md) before enabling.

Flow: explicit bilingual offer acceptance → anonymous server-issued possession
credential → idempotent temporary native session → existing Android Xray TUN → real
1 MiB HTTPS verification (one request, strict 10-second budget, no retries) → separate
rewarded ad → signed Google SSV → durable absolute native quota update → same tunnel.
The one-MiB verification is included in the temporary 20 MB allowance. Premium and
Free verifier behavior is unchanged by the Freemium-specific download check.

Android debug uses Google's rewarded test unit; release requires
`-Pspdvpn.rewardedAdUnitId=ca-app-pub-…/…`. Existing interstitial IDs are unchanged.
The client-earned reward callback only starts waiting; it cannot grant access.
The SDK uses normal Android routing, unchanged UMP/privacy/account eligibility,
no geography overrides, no custom advertising tunnel or traffic manipulation.
UMP permission alone is not certification of regional advertising availability;
operator/AdMob regional-policy eligibility and real test-ad E2E remain release gates.

The Freemium tab shows temporary/rewarded state and remaining time/data. Renewal
requires another explicit offer acceptance and replaces rather than stacks allowance.
Android uses a distinct encrypted installation identity; Freemium enrollment does
not assert notification consent or register a push token. A pending stop is retained
for retry; restart/resume uses the same server session and does not mint another trial.
Server-side expiration/data limits remain authoritative if Android disappears.

APIs under `/v2/freemium`:
- `GET /settings`: public offer quotas, no credentials or source URLs.
- `POST /installation`: explicit acceptance, existing bounded anonymous issuance.
- `POST /sessions`: accepted offer + idempotency operation; installation proof required.
- `GET /sessions/{id}`, `GET /sessions/{id}/profile`: owner-only native state/profile.
- `POST /sessions/{id}/offer`: rate-limited one-time SSV nonce; no quota grant.
- `DELETE /sessions/{id}`: bounded revocation of that session's native user.
- `GET /ssv`: fixed-unit, ECDSA-verified Google callback, original escaped bytes,
  bounded key fetch/cache, timestamp window, transaction/nonce replay protection.

Admin reuses cookie, exact Origin and CSRF validation. Its bilingual Freemium page
provides enable/disable, quota/daily/capacity limits, eligible logical server IDs,
active quota-session count and aggregate observed PasarGuard usage. Active quota
sessions are not an assertion of current TCP connection counts. There is no client
traffic-report endpoint and no separate SPD packet-accounting system.

The separate SQLite database stores session ownership, native identity references,
observed aggregate usage, absolute pending targets, reward replay records and daily
grant budgets. No VPN profiles, proxy secrets, browsing destinations or content are
stored. Session/reward records expire after seven days; expired pending operations
are retained until safely reconciled. Admin audit metadata expires after 90 days.
Freemium credentials require native per-user lifecycle cleanup as described in the
operator preparation; no Premium/global deletion policy is changed.

Rollback before deployment: leave the database variable unset. After a future rollout,
disable Freemium in Admin to stop new grants and revoke its users during reconciliation;
retain the database to recover pending operations/replays. Do not restore or mutate
Premium data to roll back Freemium.

Freemium request throttling reuses the existing trusted-proxy peer resolver rather
than trusting arbitrary forwarded IP headers or counting every user as the proxy's
loopback address. Installation activation occurs once at explicit enrollment; status
polling verifies possession without modifying notification registration or repeatedly
writing installation credentials. The separate anonymous credential follows the existing
180-day server lifetime; native VPN/account retention must be reviewed before release.
