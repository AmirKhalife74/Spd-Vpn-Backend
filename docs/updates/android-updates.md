# Update metadata and Admin Panel

This extends the existing `/admin/api/releases`, `/v1/app/bootstrap` and verified
`/admin/api/releases/android-apk` upload/publication workflow. No second release
store, worker or database migration is introduced. JSON snapshots carry additive
fields and old persisted releases deserialize with their existing semantics.

## Policy

Generic release metadata adds `published`, `notificationsEnabled`,
`reminderIntervalSeconds` (60–2592000; default 86400), `localizedChangelogs` (`en`,
`fa`) and optional `telegramUrl`. Existing `enabled`, `mandatory`,
`minimumSupportedVersionCode`, versionName/code, SHA-256, channel and download URL
remain authoritative. Legacy CRUD requests default `published=true` to preserve
compatibility; the new Admin form explicitly defaults to a draft. Drafts persist
`enabled=false` so even a legacy reader cannot accidentally advertise them. Admin
publication explicitly enables the release. Publishing a saved draft records its
publication time. Disabled/unpublished/notification-paused releases are excluded
from bootstrap independently per platform.

Hosted APK metadata adds the same reminder, notes, minimum-version, Telegram and
notification controls. Publication and settings reuse the existing API and
signer/SHA-256/version validators. `enabled` controls the actual download;
`notificationsEnabled` separately controls update visibility. Pausing update
notices leaves the verified download available. Older settings requests omit the
new fields and preserve the saved policy.

Play metadata must link to the official `io.spdvpn.android` Play listing. Direct
can use its verified HTTPS APK endpoint or a public HTTPS Telegram channel/post.
Play bootstrap omits Telegram actions. Public bootstrap keeps legacy update
fields and adds release ID, reminder interval, translated notes and distribution
(`PLAY`, `APK`, `TELEGRAM`). Required policy is still computed from mandatory or
minimum version, but new Android verifies actual device availability before
showing a required dialog. A staged Play release cannot be enforced merely
because an administrator entered a larger version code.

Localized notes follow the announcement policy: selected app language, default
notes, then available translation. Blank translations are omitted. Default notes
are populated from an available translation when omitted for legacy clients.
Content localization never affects audience, authentication or distribution
eligibility. Older Android continues to receive its existing flat update fields;
the new dialog, Play adapter and reminder timing require an Android release.

## Admin

Existing release and hosted-APK forms now manage notes in both languages,
minimum code, mandatory policy, reminder hours, notification enablement and
Telegram distribution. Release rows support draft/publish/unpublish,
notification pause/enable and editing. Existing APK upload/signing verification,
stable-link handling and announcement controls are retained.

## Local checks

- Full backend/prober test suite, including existing authenticated APK upload,
  wrong-signer/package/debug/downgrade rejection and download/range tests.
- New release tests cover current/outdated, optional/mandatory, channel isolation,
  drafts, disabled notifications, defaults, localized notes and invalid policy.
- HTTP regression verifies pausing hosted-APK notices does not disable download.
- Admin unit tests verify policy serialization and note normalization.
- `scripts/admin-updates-browser-test.mjs` exercises draft/publication,
  pause/enable, editing, minimum code, reminder interval and localized notes
  against the disposable loopback `runPhase26Fixture`; no real uploads or pushes.
- Existing announcement browser tests are retained and rerun.

Run `./gradlew test` and `node --test scripts/admin-api-test.mjs`. For browser tests,
start `./gradlew runPhase26Fixture`, then `npm run test:updates-ui`; set
`SPD_BROWSER_EXECUTABLE` to a local Chrome executable if needed. Stop the fixture
afterward. Android implementation/test limitations are documented in the client
repository at `docs/updates/android-updates.md`.

No production settings, deployed metadata, application version or release track
is changed. Live Play eligibility/installation requires a later authorized test
track or internal-sharing run with a higher signed version.

Final local results: backend 245 tests (zero failures/errors, four skips), Prober
36 tests (zero failures/errors/skips), Admin unit tests 11 passed. Update-management
and announcement publish/history/delete/pagination browser suites passed against
the paused loopback fixture. No production host or provider was exercised.
