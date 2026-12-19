# Phase 8 — implementation and verification report

Completed locally on codex/admin-analytics-v1 in both repositories. No deployment,
push, Android publication, production access, provider polling change or version bump.
Android remains 1.2.0 (13). No signed APK/AAB or physical-device testing was required
or performed for this analytics task; Direct and Play Release Kotlin compilation passed.

## Preserved baseline and commits

Before this task, existing uncommitted announcement localization and app-update work
was preserved as Android 8cc55ce and backend 8b4c5ae. Their prior histories remain intact.

Backend phases:
- 170ba7e — audit and definitions.
- e8a2d8f — isolated incremental SQLite models/store.
- 6d182e7 — opt-in ingestion, source snapshots, Freemium/SSV observations, admin APIs.
- c891e50 — manual finance interface and official AdMob integration assessment.
- 2d01664 — responsive green shell, analytics pages, bilingual navigation/themes/charts.
- 682826c — capacity, migrations, retention and synthetic performance benchmark.
- 508b689 — privacy, rollback, authorization and honest CSV availability.
- Final Phase 8 commit — verification, complete metric-definition localization,
  retained-history range selection and unavailable-cost edge-case coverage.

Android 936421e adds separately consented operational telemetry and privacy text,
queue/tracker tests and rewarded callback instrumentation. No VPN, ad-request timing,
quota, cooldown, entitlement or authentication decision logic was changed.

## Implemented surfaces and sources

| Surface | Evidence and delivery requirement |
| --- | --- |
| Accounts, account growth, subscription expiration | Existing SPD account records; backend only |
| Provider bandwidth | Deltas of cached owned-provider observations after first baseline; backend only; no new PasarGuard polling |
| Freemium starts, committed grants, verified rewards, retained consumption | Existing source stores and signed SSV transaction records; backend only |
| SSV results and future stop reasons | New non-authoritative observer after existing validation/policy operations; backend only |
| DAU/WAU/MAU accounts and installations, reported concurrency, duration, successes/failures | New consented Android events; requires Android update and opt-in |
| Rewarded request/load/impression/failure/completion funnel | New SDK callback telemetry; requires Android update and opt-in; cannot grant rewards |
| D1/D7/D30 | Mature first-observed installation cohorts; requires consented observations and elapsed time, not invented acquisition history |
| Channel, app version, Android SDK, per-server observations | New consented events; only opaque server IDs when available; unknown attribution retained |
| Manual finance, cost configuration, observed-cost model | Backend/Admin only; currency-filtered micro-unit ledger; not verified receipts or actual profit |
| Responsive shell, grouped existing navigation, themes, RTL/LTR, filters, comparisons, CSV | Backend static Admin assets; no Android requirement |

Implementation: src/main/kotlin/app/spdvpn/backend/analytics, db/analytics SQL resources,
PremiumRuntime/PremiumRoutes integration, safe Freemium observers; admin shell.js,
analytics.js, finance.js, additive styles and existing app.js. Android changes are in
telemetry/OperationalTelemetry, ConnectionTelemetry, FirebaseTelemetry, PanelApi,
PushRegistrationIdentity, AndroidAppGraph, FreemiumCoordinator and consent Settings UI.

## Truthfulness and limitations

- Accounts, installations and sessions are distinct; client samples are untrusted.
  Current connected counts use a 150-second heartbeat TTL, not provider-confirmed live
  connections. Existing Operations/GA4 pages remain available for older data sources.
- No complete historical client session/funnel metrics are reconstructed. Source
  history has finite retention; coverage and source snapshot timestamps are exposed.
- Total external VPN Gate traffic is unavailable. Android does not substitute UID-wide
  traffic for VPN counters. Upload/download and per-server traffic remain unavailable
  or unattributed where reliable meter/attribution data is absent. Provider cached
  combined counters cannot be split into upload/download or attributed to relays.
- Freemium rewarded-session average is a retained-source snapshot including trial
  consumption, not selected-period or grant-attributed usage. Old STOPPED records do
  not reliably encode expiration reasons; future policy-application reasons are tracked
  without claiming that all established streams were closed.
- Anonymous Freemium-to-Premium conversion is unavailable; no fingerprinting was added.
- No verified payment receipts or authorized AdMob OAuth reporting integration exists.
  Earnings remain unavailable. Official reporting integration requirements and estimated
  versus settled earnings distinctions are documented in finance.md.
- Costs use current configured rates and observed coverage; not invoices or full-provider
  expenditure. Manual entries and costs are separate from verified actual revenue.
- Date boundaries are UTC, visibly labeled; no arbitrary reporting-timezone selector.
  Current-only snapshots do not receive fabricated previous-period percentages.
- The full retained source sweep is bounded at 100k Freemium sessions/rewards per refresh;
  exceeding it signals unavailable/stale analytics instead of silently truncating totals.
- Public privacy-policy and store Data Safety review remain operator rollout steps.
  New operational collection is off by default on Android. No WordPress edits were made.

## Verification results (2026-12-19)

- Backend: 255 tests, zero failures/errors, four pre-existing opt-in/environment-dependent
  skips (signed APK hosting, two live/core benchmark checks, pinned core matrix).
- Prober: 36 tests, zero failures/errors/skips.
- Android Direct: 367 tests, zero failures/errors, three existing skips.
- Android Play: 368 tests, zero failures/errors, three existing skips.
- Direct and Play Release Kotlin compilation passed, without signing/publishing.
- Admin API JavaScript tests: 11/11 pass.
- Four local Chrome/Playwright suites pass: new analytics/themes/RTL/responsive/sidebar,
  announcements publish/history/delete, announcement localization fallback, and update
  management drafts/publication/reminders/channel separation. Only loopback fake-provider
  fixtures; no real pushes, rewards, ad requests or production publication.
- Controlled analytics tests cover duplicate retries, account/installation separation,
  restored/late sessions and concurrency, provider resets, counter deltas, ledger
  idempotency, exact UTC ranges, mature retention cohorts, raw retention, capacity rollback,
  cache invalidation, missing costs, closed-schema rejection, admin auth/CSRF/audit/CSV,
  additive v1 migration and restoration of the original backup/schema/rows.
- The explicit 100k-event benchmark ran separately and verified 5,000 installations and
  two hourly aggregate rows. It is gated to avoid making routine regression runs heavy.

Commands:

```
# Backend repository, JDK 17
./gradlew test
node --test scripts/admin-api-test.mjs
./gradlew runPhase26Fixture
# Separate terminal, after npm ci; set SPD_BROWSER_EXECUTABLE for local Chrome
node scripts/admin-analytics-browser-test.mjs
node scripts/admin-messages-browser-test.mjs
node scripts/admin-announcement-localization-browser-test.mjs
node scripts/admin-updates-browser-test.mjs
# Start with a fresh fixture before message-history tests, which expect empty history.

# Android repository, JDK 21
./gradlew :androidApp:testDirectDebugUnitTest :androidApp:testPlayDebugUnitTest \
  :androidApp:compileDirectReleaseKotlin :androidApp:compilePlayReleaseKotlin
```

SQLite/query, HTTP API, heap and dashboard-render measurements and their limitations
are in performance.md and measurements/*.json. They are local synthetic results,
not production benchmarks; old/new HTTP dashboards have different feature coverage.

## Local setup and future rollout

No additional services or credentials are required for local analytics. With existing
Premium infrastructure enabled, analytics.sqlite is created beside SPD_DATABASE_PATH
(default data/premium.sqlite). It contains a private generated HMAC key and must stay
outside Git. Existing admin authentication/CSRF applies to controls and exports.

Admin → System → Analytics settings controls enabled state, event capacity, raw and
aggregate retention, currency and cost rates. Enabled affects analytics only. Client
collection additionally requires both existing analytics consent and the new operational
choice. New endpoints are additive /v2/analytics/*; older clients continue unchanged.

Before any future deployment follow security-and-rollback.md: consistent source backups,
optional analytics backup, explicit policy/permissions review and reversible application
rollback. Do not copy a live SQLite main file without its WAL or online backup.
