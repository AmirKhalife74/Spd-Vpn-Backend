# Phase 7 — privacy, failure isolation and rollback

## Data and access controls

Only closed-schema operational metadata is accepted. Unknown fields (including any
visited domain) are rejected, not ignored. There are no DNS/destination/IP/content,
subscription, advertising token, reward nonce or Firebase-token fields. Opaque IDs
and a server-held random HMAC key pseudonymize installation/account/session joins.
HMAC is pseudonymization, not a claim of irreversible anonymization. Account linkage
uses verified existing authentication, never a client-supplied account identifier.

Admin reports, settings and export require existing admin authentication; mutating
controls also require CSRF/Origin validation. Exports and settings use existing audit
logging. Aggregate CSV contains no account or installation identifiers, blanks unknown
traffic/cost values and explicitly labels observed coverage. UI uses DOM text nodes.

Public ingestion uses independent installation possession credentials, closed schemas,
32 KiB bodies, a three-second body-read timeout, 64-event batches, eight batches/minute
per installation, event clock/range/counter bounds, and configured raw capacity. New
analytics credentials reuse the existing bounded installation enrollment service. They
are not notification or Freemium credentials. No secret is embedded in Android.

Android requires both existing analytics consent and the separate new operational
opt-in. Private bounded disk queues, ownership changes, opt-out deletion, stable event
IDs, process-restoration behavior and disclosure requirements are described in the
client's docs/analytics/privacy.md. Do not enable public collection until the operator
has reviewed the public policy and store Data Safety disclosures. No WordPress changes
were made. Old clients remain valid and do not send these new opt-in events.

## Isolation and limits

Separate analytics.sqlite (and WAL/SHM), restrictive file permissions before WAL setup,
independent synchronized connection/transactions; no Redis/PostgreSQL. Analytics startup
failure leaves core services running with analytics unavailable. Source workers use
SupervisorJob and isolated bounded channels. Counters never control quota or health.
No additional PasarGuard polling. Local cached account observations refresh every five
minutes, at most 1,000 new account observations per sweep. Retained Freemium rows are
scanned locally, capped at 100,000 sessions/rewards; exceeding that bound flags source
failure rather than silently reporting a truncated complete dataset. Snapshot freshness
and callback-drop diagnostics are exposed. Import/retention/counter keys survive restarts.

Raw default: 30 days / 1,000,000 events; aggregates/cohorts: 730 days; configurable
bounds in Admin. Audit: 365 days. Retention does not imply exact live session truth;
client TTL is 150 seconds and client observations remain untrusted/sampled. Daily
retention maintenance runs independently of dashboard reads. Financial entries are
explicit administrator records and are not automatically expired with telemetry.

## Safe local migration and future deployment rollback

No deployment is part of this task. Before a future rollout:

1. Take the usual consistent backups of account, Freemium and operations stores.
   Use SQLite online backup or stop only the intended service before copying; copying
   a live main file without its WAL is not a valid backup.
2. Back up analytics.sqlite with SQLite backup, preserving its private HMAC key.
   Store backups outside Git with mode 0600; do not log the key or credentials.
3. Schema v0 creates an isolated store; v1→v2 is transactional and additive. Source
   account/Freemium changes are only optional indexes; no existing columns/records
   are removed and source user_version is not changed.
4. On failure, disable analytics ingestion in Admin and restore the previous application
   revision. Old versions ignore analytics.sqlite and additive indexes. Core user and
   quota stores must not be replaced with the analytics backup.
5. To undo an analytics migration specifically, stop its owner and restore its consistent
   backup, including appropriate WAL handling. Keep the newer file quarantined for
   inspection rather than deleting records. The migration test verifies backup restore
   yields the original v1 schema and rows, not a destructive reverse migration.

Never use analytics failure or missing consent to deny VPN/authentication/rewards.
