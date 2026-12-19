# Admin users hotfix — 2026-12-19

## Root cause and scope

The analytics redesign commit 2d01664 replaced the dashboard implementation through
the next async users() declaration. Three synchronous helpers between those blocks
were unintentionally removed: deviceLimitField, deviceLimitValue, and deviceLimit.
Their create/list/detail callers remained. The users view failed during rendering;
its creation and device-limit submit paths would also fail without all three helpers.
This was a frontend deletion, not a missing backend import or an enforcement failure.
The earlier analytics-focused browser suite did not exercise users or device controls.

Restore the original nullable/integer maxActiveDevices protocol, input min/max/step,
and list formatting with the existing translation helper. Do not change backend user,
subscription, First Login Wins, session revocation, provider, or analytics logic.
An explicit shared spdUi binding makes the existing classic-script global contract
statically checkable. Rename the Overview link to Dashboard so the section and link
labels are distinct in both languages.

## Required release gates

`npm test` now checks all classic scripts imported by index.html together with ESLint
no-undef, no-redeclare, no-unreachable and valid-typeof, then runs the API/helper tests.
This audits actual script imports and shared declarations, rather than only syntax.
ESLint/globals are development dependencies; neither is included in the server runtime.
The immutable baseline can be inspected with `node scripts/admin-reference-check.mjs
944ca77` (expected failure). Current code must pass `npm test`.

The new authenticated browser suite visits all 12 navigation sections in both Persian
and English, desktop and 390px mobile. It checks caught render errors as well as browser
runtime errors, HTTP failures, duplicate navigation labels, RTL/LTR, and horizontal page
overflow. User detail actions are exercised separately in each language:

- Create with a one-device limit; validate numeric input boundaries and posted payload.
- Paginate and search real temporary account records.
- Reject a second login without evicting the first (First Login Wins).
- Revoke the first device through the UI; reject its token and admit the next device.
- Change limits to three and unlimited, preserving nullable JSON compatibility.
- Renew, change plans, change the application password and log in with the new password.

Use a FRESH fixture before every write-suite run (the fixture clock is deliberately
fixed and native login throttles must not be weakened):

```
# JDK17, disposable temp databases, loopback only, fake PasarGuard; no live feeds/SSV/FCM
SPD_ADMIN_FULL_FIXTURE=true ./gradlew runPhase26Fixture
# Separate terminal, after npm ci:
SPD_BROWSER_EXECUTABLE='/path/to/chrome' npm run test:admin-all-pages
npm test
./gradlew test buildFatJar
```

The full fixture uses a test-only fake-provider worker to resolve durable operations.
No test-control endpoint is introduced into production. Browser write tests require
loopback and the validation-only header; they cannot target the production origin.

## Cache and deployment

Every CSS/script URL uses the new `admin-hotfix-20261219-1` token. Existing centralized
asset responses retain Cache-Control: no-store. Browser tests check all five imports
and cache headers. Verify public HTTPS asset hashes after deployment; an already-open
old tab must be reloaded once. No authentication or app data needs clearing.

Use the existing image-only production runbook: verify current immutable image,
consistent online SQLite backups (including analytics.sqlite) and their integrity,
private configuration copies/checksums, previous-image recovery tag, Compose-model and
runtime/environment/mount parity, then replace only api with --no-deps/--no-build.
Keep the VPN Gate Prober and all provider settings unchanged. Roll back the API image
if health/preservation checks fail; do not restore historical user/analytics databases
for a routine image rollback. Verify public assets, authenticated routing via isolated
fixtures, production auth rejection, source snapshot/integrity and resource health.
No production user-record mutation or Android publication is part of these checks.

## Verified locally

- Authenticated fresh-fixture browser suite: all 12 sections in each language, desktop
  and mobile (48 navigation renders), plus account-detail actions in both languages.
  No uncaught/caught render errors, failed Admin requests, duplicate nav labels or page
  overflow. Device-cap request values and First Login Wins/revocation verified.
- Static imported-script audit passes; 12 API/helper tests pass.
- Backend 255 tests (four existing environment/opt-in skips), Prober 36 tests; no failures.
- Existing message history/delete, localization fallback, update-management and analytics
  theme/browser suites pass. Release JAR builds successfully.
- No production Kotlin/database/enforcement changes and no Android changes.
