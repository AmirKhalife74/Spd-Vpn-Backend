# Freemium with the existing PasarGuard provider

## Current integration

The installed panel reported **5.6.0** in a read-only API inspection. SPD's existing
administrator already has user create/read/update/delete permissions for its own
users. Freemium reuses the same `PremiumRuntime.provider`, authenticated transport,
configured `PASARGUARD_*` credentials and authorized `PASARGUARD_GROUP_IDS`.
No new administrator, role, group or template is required. Previous optional disabled
configuration drafts/tools are reference artifacts only and were never applied.

Freemium sessions remain separate from Premium accounts and authentication. A new
session gets a random UUID, canonical `fm_<uuid-derived>` username and an exact
`SPD_FREEMIUM:<session UUID>` marker. The separate SQLite catalog records the mapping.
Before update or deletion, SPD verifies the recorded native numeric ID, canonical
username and full marker. A client cannot supply a PasarGuard account ID to mutate.
Existing Premium rows are never imported, relinked, updated or cleaned up.

## Native quotas and signed rewards

Temporary users are created through the working `POST /api/user` adapter with the
existing authorized groups, `data_limit=20000000`, an absolute 120-second expiry,
active status and `data_limit_reset_strategy=no_reset`. PasarGuard generates their
unique proxy credentials. Profiles are withheld until native limit readback succeeds.

The existing AdMob SSV verifier and durable replay/outbox ledger remain unchanged.
After a verified reward, SPD updates **the same native user** through
`PUT /api/user/by-id/{id}`: absolute expiry is now + 1,800 seconds, and cumulative
`data_limit` is observed native `used_traffic` + 250,000,000 bytes. It never resets
traffic, changes credentials/groups, revokes subscriptions or restarts the core.
Absolute persisted targets make lost-response retries idempotent.

SPD Admin owns policy, daily grant budgets, session caps, eligible logical server
IDs and cleanup delay. Quota changes no longer depend on synchronizing a PG template
or owner-managed role. PasarGuard remains the authority for actual byte accounting
and expiration; SPD records aggregate observations and reward/session metadata.

Native 5.6.0 upstream skips node fan-out if a user modification leaves credentials,
effective inbounds and active status unchanged. That supports continuous upgrades.
Actual data-plane cutoff precision still depends on the running native jobs/node.
The upstream default usage/review intervals are 10/30 seconds, not per-byte limits.
These defaults are not a measurement of the installed scheduling configuration.

## Cleanup and recovery

The separate catalog upgrades additively from schema 1 to 2 with `cleaned_at`.
`cleanupAfterMinutes` defaults to 60 and is configurable from 5 to 10,080 minutes.
The periodic worker and authenticated, CSRF-protected Admin cleanup action select
at most 20 fully expired, confirmed catalog sessions per round. Each native user is
re-read and its exact identity checked; only disabled/expired/limited owned users
are deleted. Deletion is confirmed before marking the record cleaned. Missing native
users are treated idempotently; mismatches and failures remain for safe retry.
Session/reward evidence retains the existing seven-day policy, and unconfirmed
cleanup/operations are not discarded prematurely. No global or Premium deletion
policy is touched. Shared provider shutdown is owned only by PremiumRuntime.

## Configuration

Reuse the existing provider configuration unchanged. Additional feature inputs:

- `FREEMIUM_DATABASE_PATH`: separate catalog; unset keeps the runtime absent.
- `FREEMIUM_REWARDED_SSV_AD_UNIT`: separate rewarded numeric unit suffix, reward item
  `freemium`, amount `1`, Google-signed SSV callback.

The feature remains disabled by default until Admin enables it and chooses eligible
logical servers. No new PasarGuard credentials or provisioning objects are needed.
The release Android Rewarded Ad Unit still needs owner-supplied configuration; the
existing Free interstitial unit must not be reused.

## Official implementation reference

Reviewed upstream tag 5.6.0, commit `2b75db15cb0019a00252c59f9d1c34e6082a121f`:

- https://docs.pasarguard.org/en/panel/groups/
- https://docs.pasarguard.org/en/panel/user_template/
- https://github.com/PasarGuard/panel/blob/2b75db15cb0019a00252c59f9d1c34e6082a121f/app/operation/user.py
- https://github.com/PasarGuard/panel/blob/2b75db15cb0019a00252c59f9d1c34e6082a121f/app/node/user.py
- https://github.com/PasarGuard/panel/blob/2b75db15cb0019a00252c59f9d1c34e6082a121f/app/jobs/review_users.py

Live verification evidence is recorded separately in `provider-reuse-live-2026-12-12.md`.


Dated follow-up: [2026-12-13 physical QA](device-qa-2026-12-13.md). Earlier failed native-enforcement results remain valid; actual Google SSV and Android cutoff are now separately evidenced.
