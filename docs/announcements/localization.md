# Announcement localization investigation

## Confirmed lifecycle and failures

1. Admin `content()` posts an `AnnouncementDraft`; `notifications()` posts a
   `NotificationDraft`. Before this fix, both contracts had only an untagged
   `title`/`message`. There were no announcement translations or language-based
   audience registration fields. The existing audience is ALL/FREE/PREMIUM;
   content language must not become an additional implicit eligibility gate.
2. `PanelService` validates the draft and `AnnouncementStore` persists its JSON
   document in SQLite. The current active announcement is returned by
   `/v1/app/bootstrap`, with existing audience, marketing, platform, version,
   enabled-state and lifetime checks. ID/version also identify dismissals and
   sheet navigation. Those rules are unchanged.
3. `OperationsService` snapshots an authorized push into the persistent outbox.
   It publishes its corresponding in-app notice and sends a data-only FCM
   message using `HttpV1Messaging`. Existing target entitlement checks, marketing
   opt-in, retry/idempotency, revocation checks and test/bulk gates are unchanged.
   The old payload already contained actual title/summary; Firebase was not
   dropping or translating that content in this implementation.
4. Android `SpdFirebaseMessagingService` hands data to `PanelPushCoordinator`,
   which validates, deduplicates publications, refreshes the panel and notifies.
   The old notifier ignored the parsed title/summary and always displayed the
   local generic "SPD notice" / "Tap to view" resources. Notification language
   refresh independently replaced content with those same generic strings.
5. The Home adapter displayed the legacy text directly. In contrast,
   `PanelAnnouncementSheet` and history cards called `legacyDisplayText`, which
   returned null for Persian script in English mode and Latin text in Persian
   mode. Their generic-title / missing-translation resources then appeared.
   This was a rendering policy mismatch, not a missing notice or auth failure.
6. Empty summaries could mask an available body because the old `summary ?: body`
   logic did not treat blank text as missing. Translations now use the same
   nonblank rule across all announcement surfaces.

## Implemented contract

- Optional `localizedTitles` and `localizedMessages` maps support `en` and `fa`.
  Blank/whitespace-only values are omitted; nonblank values retain existing
  length and push safety validation. A title and body must each exist in at
  least one field/language. Unsupported translation keys are rejected by the
  backend and ignored by the bounded Android decoder.
- Display order per field: selected app language (including locale variants),
  legacy/default text, then available English or Persian translation. No script
  detection or machine translation is involved. If nothing exists, Android uses
  its localized generic fallback. A blank summary falls back to the body.
- Explicit legacy/default fields are retained. If absent, the backend fills them
  from an available translation, so old clients still receive strings. Existing
  database JSON documents deserialize with empty maps; no SQL migration or
  rewriting of historical records is needed.
- FCM retains the original reference/legacy keys and adds `title_en`, `title_fa`,
  `summary_en`, `summary_fa`. Summaries are bounded by code points, preserve
  surrogate pairs, and worst-case bilingual data is tested below 4096 bytes.
  New Android clients sanitize the text, select content locally and save the
  bounded alternatives in notification extras for language changes.
- Admin has explicit Persian/English fields, correctly directed inputs, both
  previews for push, and translation display in announcement details. Linking
  an existing announcement copies its translations. Content comparison includes
  the maps so a changed translation cannot silently bypass the snapshot check.
- Compose announcement paragraphs resolve direction from content. Notification
  text uses BidiFormatter with the selected app locale. Navigation and controls
  retain the interface language/direction.

## Backward compatibility and release requirement

A backend-only change cannot fix the current installed renderer: it ignores
FCM text and explicitly suppresses a mismatched script in the sheet. Additional
translation payload keys are ignored by that client. Adding a real translation
into legacy fields may help one interface language but is not a complete fix.
Do not invent translations, prepend Latin characters, or change FCM from data
messages to auto-displayed notification messages as a workaround: those would
change presentation, targeting/deduplication or background behavior.

An Android update is required for consistent rendering and locale changes.
New Android works with the old backend (legacy-only text); new backend preserves
legacy fields for old Android. New bilingual authoring requires the backend/admin
changes. No production deployment, version bump or live push is part of this work.

## Local verification

- Backend `./gradlew test`: 242 tests, zero failures/errors, four skips.
- Android Direct and Play debug unit suites: 355 tests each, zero failures/errors,
  three skips each; both production Release Kotlin variants compile.
- `node --test scripts/admin-api-test.mjs`: 10 passed.
- Existing `scripts/admin-messages-browser-test.mjs`: publish/history, safe full
  text, deletion/cancel, empty bootstrap and pagination passed.
- New `scripts/admin-announcement-localization-browser-test.mjs`: Persian-only,
  English-only, bilingual, missing content, directed fields, previews and linked
  draft persistence passed against `runPhase26Fixture` on loopback. Delivery is
  paused and Firebase/Premium providers are synthetic. No real device delivery
  or physical-device visual check is claimed.

Reproduce the browser checks with `./gradlew runPhase26Fixture` and, in another
terminal, `npm ci --ignore-scripts` then `npm run test:announcements-ui`.
If no Playwright-managed browser exists, set `SPD_BROWSER_EXECUTABLE` to a local
supported Chrome executable. Stop the disposable fixture afterward.
