# VPN feature availability

## Audit and implementation

Reuse the existing PanelContentSnapshot, atomic FilePanelContentStore (`panel-content.json`), bootstrap API, authenticated Admin API, CSRF protection and admin audit log. No database migration or new service is required. Existing announcement localization, update management and analytics remain in place.

The existing Freemium settings `enabled` switch is an operational/emergency control and may revoke sessions. It is intentionally unchanged. The new Feature Management controls provide graceful admission policy instead; enabling them does not provision servers or override the operational switch.

## Contract

Bootstrap adds optional `vpnFeatures`:

```json
{"freeEnabled":true,"freemiumEnabled":true,"revision":0}
```

Both flags default to true when absent; Premium is always available and has no disable field. Existing clients can ignore this additive field.

Authenticated `GET /admin/api/vpn-features` reads the configuration. CSRF-protected `PUT` accepts `freeEnabled`, `freemiumEnabled`, and `expectedRevision`. A stale revision returns 409 FEATURES_CHANGED; a successful update atomically increments revision and records VPN_FEATURES_CHANGED in the existing admin audit log. Feature Management has Persian/English labels, inherited RTL/theme support and confirmation before disabling. Frontend asset versions were updated to invalidate stale browser assets.

| Free | Freemium | Updated Android modes |
| --- | --- | --- |
| on | on | Free / Freemium / Premium |
| on | off | Free / Premium |
| off | on | Freemium / Premium |
| off | off | Premium; no selector |

## Admission and session semantics

- Disabled Free returns 403 FREE_DISABLED for v1 countries/server/config and v2 Free catalog/profile requests, before conditional-cache responses. Internal collection, probes and health reporting continue unchanged.
- Disabled Freemium rejects new installation enrollment, new temporary sessions and new reward offers with 503 FREEMIUM_DISABLED.
- Existing owned valid sessions, profile retrieval, applied idempotent starts and recovery remain available. No additional quota is granted by recovery.
- A valid signed SSV for an offer issued before disable is still processed once under existing expiry, replay and quota rules. Existing signature verification is unchanged.
- Requests admitted before a policy change may finish provisioning; policy updates do not retroactively revoke them.
- Premium APIs, identities and providers are unchanged.

This policy cannot revoke cached/shared credentials on externally operated Free nodes or stop legacy clients from directly using them. Older apps may still display disabled tabs. Android caches the last valid configuration for offline startup and learns changes only through existing bootstrap refresh opportunities. Active healthy tunnels are preserved. Strong revocation of external Free nodes requires cooperation from those nodes and is outside this feature.

## Verification

Backend: 259 tests, zero failures/errors, four existing skips. Prober: 36 tests, zero failures/errors. Coverage includes atomic persistence/restart, stale revisions, defaults, all four combinations, auth/CSRF, Free v1/v2 guards, Premium login/catalog/account availability, audit, pending signed reward completion/replay, and concurrent admitted-session preservation.

Admin: static undefined-reference checks and JavaScript tests passed. Authenticated loopback browser fixtures passed all four combinations, disable confirmation/cancellation, bootstrap/persistence, FA/EN, mobile RTL/LTR and light theme. The full 13-section navigation suite passed in both languages on desktop/mobile, including isolated creation/edit/subscription/pagination/device-limit/revocation fixtures. Announcement, localization, updates and analytics browser regressions also passed. No production user records were touched.

```sh
./gradlew test buildFatJar
npm test
SPD_ADMIN_FULL_FIXTURE=true ./gradlew runPhase26Fixture
# In another terminal, with the local fixture running:
node scripts/admin-features-browser-test.mjs
node scripts/admin-all-pages-browser-test.mjs
```

Browser scripts require the existing Playwright setup/Chrome configuration. They are fixture tests, not production mutation scripts. Android Direct/Play tests and release Kotlin compilation passed; see the client repository documentation for counts and commands. No physical-device/live-ad validation was performed for this change.

## Deployment requirements and rollback

No deployment, push, publication or Android version change is included in this implementation. Before a future deployment, back up the existing panel-content.json and existing application databases using the established production runbook. Deploy the backend/Admin assets first, verify both flags and revision, then publish the matching Android client. No additional credentials or infrastructure are needed.

Use Feature Management to restore flags reversibly. For binary rollback preserve the backup of panel-content.json; an older backend may ignore or drop unknown fields on later saves, so verify policy after any downgrade. Older backends omit the bootstrap fields and updated Android intentionally defaults to existing enabled behavior after a successful response. Preserve the existing Freemium operational setting independently. Do not use its emergency switch when graceful admission disable is intended.
