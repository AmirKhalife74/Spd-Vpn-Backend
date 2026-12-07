# Phase 2.6 — deployment preparation, not deployment

2026-11-05. **NO-GO for production activation until the gates below pass.** No deployment, production migration, credential provisioning/change or real/bulk notification has been performed.

## Correct release source

Use this production-matching backend: `<backend-checkout>`, baseline Git HEAD `6b53ba8cd2dbe5f7ac2feb4a47fea622e2313abb`, plus the reviewed uncommitted Phase 2.6 delta. The pre-change `admin/app.js` SHA-256 was `2951b23c46f64d2248326d4e9c7da744cc90fce67d3e391dad05c5e20c2effb8`, identical to the live public asset. That source has Premium Users/Plans, sessions, SQLite accounts and PasarGuard synchronization, but originally no push registration routes. The user confirmed Phase 2/2.5 were not deployed. Missing deployed functionality is the supported explanation for the 404; the running image/revision and actual Caddy configuration still require operator inspection.

**Do not deploy the older `SpdVpn-panel-development` directory as a replacement.** Its admin, authentication and storage contracts differ and it lacks the live account/plan system. Its Phase 2/2.5 implementation was ported additively here: existing account/admin routes, product/purchase APIs, catalog and synchronization remain intact. The older checkout was not modified in this pass.

The existing untracked `src/main/resources/db/migrations/001_premium.sql` was present before this pass. Include its recorded unchanged content in the reviewed release artifact; a bare checkout of the baseline commit may omit it. The built JAR was checked to contain that resource and both operational migrations. Test fixtures are excluded from the production JAR.

## Local contract

All responses retain the existing `success/data` wrapper. Errors use fixed codes and contain no SDK/backend payloads. New private routes are excluded from request logging. Installation credentials grant only installation push management; they are not user/admin sessions.

| Method/path | Contract |
| --- | --- |
| POST `/v1/app/installations/enroll` | `{"notificationsAllowed":true}`. Server chooses a fresh UUID and CSPRNG 256-bit credential. Client-provided IDs/keys do not select ownership. Returns `installationId`, `credential` once, with `Cache-Control: no-store`; store privately, never log/export. Rate/capacity limited. |
| POST `/v1/app/installations/rotate` | `installationId`, random operation identifier; current `X-Installation-Key`. Returns a server-chosen replacement for the same installation. Old key cannot register/revoke. Same operation plus current/previous proof can replay the same response for ten minutes after a lost response. Other operations with old proof fail. |
| POST `/v1/app/push-tokens/register` | Existing token/platform/version/consent contract, but installation ID/key must have been issued by this server. `X-New-Installation-Key` is rejected: clients cannot choose replacements. Authenticated audience derives from the real session/account/plan rows. |
| POST `/v1/app/push-tokens/delete` | Valid server-issued installation ID/key; disables its registrations across channels, clears tokens/marketing/account association. No valid account session is required. |
| GET `/v1/app/bootstrap` | Existing query/response contract; existing ordinary announcements still work with operations disabled. Premium/marketing notices are filtered using verified account state and installation consent. |
| Existing heartbeat/disconnect | Existing contract preserved; optional operations sidecar failure cannot break presence handling. |
| `/admin/api/notifications`, `/push/*`, `/operations` | Existing production admin cookie, exact Origin and CSRF checks. Authorized test aliases, draft/preview/history/retry and aggregates are additive; no new admin credential system. |

When operations are disabled, registration/deletion paths remain present and valid-shaped requests receive 503 `PUSH_NOT_CONFIGURED`, not 404. Malformed JSON receives 400. A missing possession credential is 401, wrong/unissued ownership is 403, cross-install token takeover is 409. API smoke tests must distinguish these from successful registration.

### Enrollment and recovery limits

- Credentials and IDs are server-issued. Possession, not a client-provided UUID, authorizes updates/deletion. Server stores credential HMACs; Android stores the returned identity encrypted with an endpoint-specific AndroidKeyStore key. HTTPS is required for credential exchange except Debug loopback/emulator endpoints. Redirect following is disabled.
- Enrollment requires notification permission in the Android wiring. Revocation with valid installation proof bypasses expired/unavailable account authorization and clears all owned channel registrations. Marketing remains opt-in; no new Analytics event or collection scope is added.
- Ten issuances per effective peer/hour, 1,000 globally/hour and 10,000 retained credentials bound issuance. Never-activated credentials expire after fifteen minutes and are pruned. Active ownership expires after 180 days without refresh. Request limits and existing registration/outbox limits still apply.
- Rotation persists a non-secret operation identifier before Android network IO. A lost response/storage failure can recover the same replacement within ten minutes; it cannot silently select another secret. Recovery ciphertext is cleared on maintenance after expiry. Old proof plus the private operation identifier retains that narrow replay capability during the recovery window; it cannot perform ordinary updates/deletion.
- Permanent key loss or an expired recovery window **fails closed**. A UUID, username, token string or fresh anonymous credential cannot reclaim the old identity. Recovery requires the original credential or a separately reviewed re-enrollment process that invalidates the old FCM token and obtains a new token/identity; old registrations must not be reassigned based on an ID. No automatic token reset or insecure recovery override was added. Device-level key-loss/reinstall recovery is NOT TESTED.
- This is anonymous possession authentication, not device/app attestation or independent proof of initial FCM token receipt. Compromised devices/credentials, a leaked as-yet-unclaimed FCM token, bot enrollment and distributed abuse remain limitations. Existing token ownership cannot be replaced with another installation credential. Counts are retained enrollment records, not certified genuine people. Review whether stronger initial app/token attestation is required for the threat model; none is silently claimed here.

### Account truth and reporting

The actual `PremiumService` reads the existing SQLite account, plan and session rows. Registration derives the account from the bearer session; no client tier/subject/plan field grants membership. An encrypted account/durable-session reference (opaque session ID, not a bearer token) permits read-only rechecks during recipient selection and before each queued authenticated send. Queued targets retain their original account/session fingerprint so they cannot cross to another active Premium account. Normal access-token refresh/expiry does not terminate the durable session; logout/deletion and refresh-session expiry do. Logout/session revocation skips queued work; pending/disabled/expired memberships cannot receive Premium-targeted work. Account switching replaces the association. No PasarGuard mutation or tunnel action is performed by the notification recheck.

Active subscription totals mean active, synchronized, confirmed account subscriptions; pending/failed/disabled accounts are excluded. Expired means the service's existing expiry classification. Quota/connectability, subscriptions, installations, eligible notification registrations, GA4 active users and TTL heartbeats are separate concepts. Out-of-band remote changes only become known when the existing account synchronization/observation updates its records; this pass adds no remote polling system.

## Exact prerequisites — operator supplies, not generated here

- [ ] Approved source delta, complete migration resources, immutable backend image digest and corresponding Firebase-enabled Android APK/release channel. Record the old image digest/configuration for rollback. Do not build a large image on a busy VPN host.
- [ ] Actual Ubuntu/Docker/Compose/Caddy versions, current host/upstream/routing, named volume, running image, storage paths/ownership, free disk and resource headroom inspected read-only. No server shell/actual config was available in this pass.
- [ ] Existing account DB, admin sessions/users/plans, panel content, catalog/health cache and PasarGuard environment retained exactly. Do not bootstrap another administrator, copy old-panel JSON over production content, reseed plans, reset sessions or change VPN credentials.
- [ ] Separate operations DB path under the existing data volume. It must differ from account, content, catalog and health storage. The application rejects normalized-path collisions before optional push initialization. Operators must also verify resolved paths/inodes and prohibit symlink/hardlink aliases to protected storage.
- [ ] Protected, approved server storage key and FCM identity configuration from operator secret management. No real key/service account was generated or examined. FCM HTTP v1 permission/project must match Android sender configuration. Enable optional GA4 only with approved read-only property/stream/time-zone access. See [official FCM authorization guidance](https://firebase.google.com/docs/cloud-messaging/send/v1-api).
- [ ] Isolated staging clone with independent DB/content and fake PasarGuard or disabled synchronization to any live VPN account. Never run a second active account-sync/outbox instance against production records for rehearsal.
- [ ] Physical Android test device for notification permission, foreground/background/normal termination and VPN continuity validation. The available emulator is not evidence for those scenarios in Iran.
- [ ] Tested backups, restore destination, recovery objectives, maintenance window and explicit approval before any production deployment, DB migration, credential change or sender activation.

## Environment and resource candidates

`deploy/compose.phase26.example.yaml` and `deploy/compose.firebase.example.yaml` are optional reviewed overlays, not applied automatically. Their configuration parsed successfully; Docker daemon/image execution was unavailable.

| Variable | Required value/purpose |
| --- | --- |
| Existing `SPD_DATABASE_PATH`, `PANEL_CONTENT_PATH`, `SPD_ADMIN_ORIGIN`, `PASARGUARD_*` | Preserve the actual working deployment values. Never print `.env`, inspect full container environments or paste secrets into reports. |
| `SPD_BACKEND_IMAGE` | Approved immutable image reference/digest required by the candidate overlay; never deploy an unreviewed local tag. |
| `PUSH_ENABLED` | Default false. True opens/migrates the separate operations DB; production approval required first. |
| `PUSH_STORAGE_KEY` | Operator-managed base64 32-byte encryption/index key. Preserve with secure backups. Direct replacement breaks hashes/decryption; no online key-rotation migration is implemented. |
| `PUSH_DATABASE_PATH` | Dedicated `/app/data/push/operations.sqlite` candidate; never the accounts DB. |
| `PUSH_DELIVERY_MODE` | Default `PAUSED`. `TEST_ONLY` processes only authorized test jobs, never publishes/drains bulk jobs. `ALL` is a later separate authorization; **not authorized for this validation**. Bulk enqueue is rejected outside ALL. |
| `FIREBASE_PROJECT_ID`, `GOOGLE_APPLICATION_CREDENTIALS` | Operator's matching project and approved server-only ADC identity/config path. Optional secret-mount example references an external file, with no actual contents. |
| `GA4_PROPERTY_ID`, `GA4_STREAM_ID`, `GA4_TIME_ZONE` | Optional existing read-only Android report scope; absent/error data remain unavailable/stale. |
| `PUSH_TRUSTED_PROXY_PEERS` | Default empty. Exact immediate TCP proxy addresses only, after verifying topology; Docker's gateway may differ from loopback. Only those peers may supply `X-SPD-Client-IP`, and Caddy must overwrite it using the real remote host. No wildcard, public/header-derived trust or arbitrary XFF. The existing general API limiter still reads CF/XFF headers: review sanitation separately; the direct-Caddy candidate removes caller-selected CF-Connecting-IP. If a CDN is present, use its verified trusted-proxy configuration instead of blindly trusting that header. |

The candidate overlay caps API memory at 768 MiB, CPU at one core and pids at 256, with heap 384 MiB and direct memory 96 MiB. These are **unvalidated staging candidates**, not certified VPS sizing. Explicit `-Xmx` is used because the existing Docker entrypoint also specifies MaxRAMPercentage. Measure account hashing/sync, catalog parsing, SQLite contention, Netty/native memory, queue latency, OOM/restarts and disk pressure with Caddy/OS/prober headroom. Do not apply a cap that threatens existing traffic. No swap/network/engine changes are proposed. Only one active API/account-sync/outbox process is supported.

## Safe rollout checklist — PREPARED, NOT EXECUTED

### A. Before approval / staging

- [ ] Review changes against the production-matching baseline, not the older panel. Record source/image/APK hashes and inspect all migration resources.
- [ ] Build and run tests outside production. `./gradlew :test :prober:test buildFatJar` passed locally. Build the actual Docker image and run it in isolated staging: NOT TESTED here because the daemon is unavailable.
- [ ] Validate the existing Caddy config plus the minimal proposed upstream/header change using `caddy validate`; no reload yet. Check TLS hostname, `/admin` cookie scope, exact Origin, `/v1` prefix and `/internal` deny. Never replace unrelated working routes.
- [ ] Verify Compose merge without dumping secrets: `docker compose -f compose.yaml -f deploy/compose.phase26.example.yaml config --quiet`. Preserve the loopback-only host binding. Review candidate limits instead of blindly adopting them.
- [ ] Back up account SQLite, legacy content JSON, operational SQLite if any, and protected configuration/key custody. For SQLite use a consistent backup snapshot; do not copy a live main file while ignoring WAL/journal. Coordinate all writers for cross-file consistency. [SQLite backup documentation](https://www.sqlite.org/backup.html).
- [ ] Restore to isolated paths and run integrity/schema/count checks without exporting sensitive rows. Rehearse rollback, migration and key preservation. A synthetic encrypted DB snapshot/restore passed locally; production backups/restores remain NOT TESTED.
- [ ] Run old/new client bootstrap, product/plans, account login/refresh/logout, admin Users/Plans/content, heartbeat and catalog contracts in staging. Run existing VPN connection tests with fake data first, then an authorized physical device using the unchanged VPN services.

### B. Approved backend-only cutover, push still disabled

- [ ] Obtain explicit production change approval. Use a maintenance window and staged immutable image. Avoid building on the VPS.
- [ ] Replace only the API container using the existing volume/configuration with `PUSH_ENABLED=false`, `PUSH_DELIVERY_MODE=PAUSED`. Use the staged image with the service-scoped `up --no-build --no-deps -d api` operation only after approval. Keep one active sync process. Do not start a parallel copy on the same account DB; do not recreate PasarGuard/VPN services.
- [ ] Never use `compose down`, `down -v`, network teardown, broad service restart, Docker restart, host routing changes or image/volume pruning as part of this change.
- [ ] Check Docker health (`/health/live`), catalog readiness (`/v1/health`), bootstrap, product, heartbeat and authorized admin Users/Plans. Use approved test accounts; never dump their profiles/configurations.
- [ ] Registration/deletion malformed bodies should now return a bounded validation error, not 404; valid-shaped requests with push disabled should return 503 `PUSH_NOT_CONFIGURED`. This proves route exposure, not successful Firebase registration.
- [ ] Verify existing VPN sessions/new connection establishment and backend latency before proceeding. Any regression means rollback; local tests do not guarantee zero deployment interruption.

### C. Approved operations schema/registration activation, sender PAUSED

- [ ] Obtain approval for the new dedicated operations DB and key configuration. Account SQLite remains on its existing schema version 1; no account migration is introduced.
- [ ] New operations DB applies migrations 001 then 002. A prior local Phase 2 operations DB upgrades to version 2 and disables legacy client-issued registrations. Those credentials are intentionally not trusted. Never apply these migrations to account SQLite. Never downgrade operational schema in place.
- [ ] Enable operations with sender PAUSED. Invalid/missing push configuration fails optional push closed and preserves the established account/catalog services. A green `/health/live` alone does not establish operational readiness; test the authenticated operations endpoint as well.
- [ ] Deploy/approve the matching Android version for the new server-issued enrollment contract. Earlier clients with client-generated credentials cannot register. Existing normal announcements/presence remain compatible.
- [ ] Prepare/review a guarded staging-only enrollment/pairing path; the old Phase 2 loopback-only instrumentation is not authorized for a real deployment. Privately verify one consented test installation's enrollment, encrypted persistence, SDK token equality, refresh, rotation replay, revocation with expired user session, logout, account switch and expired plans. No token/credential in shell args, logs, screenshots or reports. Do not invoke enrollment smoke tests unless explicit issuance is authorized.

### D. Real single-device delivery / GA4 gates

- [ ] Separately approve the existing server FCM configuration and TEST_ONLY activation. Pair one authorized alias privately, send only an operational test draft using Test send. Never choose bulk send/retry and never set ALL during this validation.
- [ ] Record sanitized provider acceptance/error separately from observed device receipt in foreground/background/normal termination and permission denied/granted. Test duplicate publication handling and marketing opt-out/queued revocation. Do not intentionally fatal-crash a production app.
- [ ] Repeat with and without VPN on the physical device under documented network conditions. No tunnel/protocol changes. Test cloud failures in isolated staging, not by disabling shared production credentials or networking.
- [ ] With approved read-only GA4 access, compare property/stream/time-zone reports, existing event names, last-updated/cache/stale behavior and optional tier dimension. No new Analytics collection or BigQuery.
- [ ] Review ingress/application/SDK/native sinks for sensitive output and measure VPS impact. Only after all evidence and separate business approval could ALL delivery be considered; that action is outside this task.

## Abort and rollback checklist

- [ ] Abort on account/admin contract failures, unexpected plan/session changes, catalog or heartbeat failures, VPN connection degradation, schema/key errors, route 404, OOM/latency/disk pressure or unexpected sending.
- [ ] Keep/downgrade delivery to PAUSED first using an approved configuration change. A process/config restart cannot recall an already accepted/in-flight FCM message.
- [ ] Restore the previous approved API image with its working account/PasarGuard/content configuration. Preserve the current account database unless an approved tested restore is necessary; blanket restoration can discard legitimate subscriptions/session/admin changes made since backup.
- [ ] Leave the separate operational DB intact and disabled; do not point old code at it or downgrade it. Do not reuse a different encryption key. Rollback may restore the old push 404 behavior; that is preferable to disturbing existing VPN/account services.
- [ ] If a DB restore is essential, stop its writers, restore only the correct coordinated snapshot with its matching key, verify integrity, reconcile post-backup changes and keep sending PAUSED. Restoring queue snapshots can replay provider-accepted messages; finite client deduplication is not an exactly-once guarantee.
- [ ] Recheck health, bootstrap/product/accounts/admin/presence and real VPN connectivity. Retain sanitized evidence, image/config references and the incident timeline. No secret/endpoint/profile/token dumps.

## Local evidence and remaining gates

See `<client-checkout>/docs/firebase/ADMIN_PHASE26_READINESS_2026-11-05.md` for the matrix and actual counts. Backend/Android/shared tests, a backend fat JAR, JavaScript syntax and Compose structure were verified locally. The isolated browser fixture confirmed retained Users/Plans, draft-only behavior, subscription metrics, unavailable GA4 and logout; no send or pairing action occurred. Its stores were temporary, sender PAUSED, fake VPN/provider, fixed clock, loopback only; it was stopped afterward.

No production database, account, plan, credential, PasarGuard state or VPN engine was modified. Production/staging registration, credential storage on a device, real FCM/GA4 and VPS continuity/capacity remain unverified. No deployment/commit/push occurred.
