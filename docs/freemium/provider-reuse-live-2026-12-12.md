# Existing-provider Freemium verification — 2026-12-12

Local implementation only; no deployment or production configuration changes.

## Automated verification

Regression coverage exercises the real HTTP provider adapter against a controlled
HTTP fixture: existing administrator/groups, unique user creation, native absolute
limits, signed SSV validation/replay handling, same-user reward update with observed
3 MB preserved and a 253 MB cumulative target, strict identity rejection, owned-only
cleanup, HTTP 204 deletion, shared-provider lifetime and schema-1 migration.
Admin tests cover English/Persian controls and mobile/desktop layouts.
These are automated fixtures, not a live Google callback.

## Bounded live native checks

Installed PasarGuard reported 5.6.0. Three temporary, uniquely marked Freemium users
were created using existing authorized groups. No existing Premium user was modified.
Real HTTPS traffic traversed the supplied TCP/REALITY profile through an isolated
loopback SOCKS inbound and the existing pinned Linux Xray executable on the VPS.
This was not an Android TUN test. All three native users were deleted and deletion
confirmed; temporary cores and private profile files were removed.

- Baseline: HTTP 200, 4,096 bytes, 3.71 seconds.
- Controlled upgrade: same user and proxy credentials retained, core stayed running,
  native expiry extended and target became 250,000,000 bytes. Observed usage was zero
  at update; therefore this live sample does not prove preservation of nonzero usage.
  The intended sustained transfer returned HTTP 403 after 1.45 seconds and one byte.
  It did not span the old expiry. Seamless live upgrade is **not verified**.
- Traffic limit: a temporary 20,000,000-byte user downloaded 67,108,864 payload bytes
  in 63.89 seconds. Native usage subsequently reported 67,206,959 bytes, but status
  remained active through 86.4 seconds. A new HTTPS connection still returned 200.
  Actual native data-plane quota cutoff **failed this check**.
- Expiry: a temporary 120-second user remained active and completed new HTTPS
  requests through 163.7 seconds after creation. One request near expiry timed out,
  followed by successful requests. Native expiry cutoff **failed this check**.

The evidence confirms accounting occurs, not reliable enforcement. The exact cause
of the installed provider's review/cutoff behavior is not established by these API
observations. Inspect the panel's native review jobs, configured intervals and node
status propagation with its operator before enabling Freemium. Upstream default job
intervals are not evidence of installed settings. No job settings were changed.
SPD reconciliation also revokes its own exhausted sessions, but that is not proof
that native limits work when SPD is unavailable and is not a replacement accounting
system.

## Remaining release gates

1. Correct and reverify native expiry and byte-limit enforcement on the installed
   provider, including sustained connections and bounded overshoot.
2. Repeat a successful sustained transfer across the original expiry during a
   same-user reward upgrade, including nonzero native usage readback.
3. Configure the separate rewarded unit and verify a real Google-signed SSV callback
   and reward activation through the Android tunnel. No production rewarded unit
   or signing secrets were invented; the existing Free interstitial is unchanged.

The detailed sanitized local report is retained outside Git at
`~/Downloads/spd-fm-provider-reuse-20261212/live-report.json`.
Production API/Prober remained on `vpngate-restore-f73558c` and healthy after cleanup.
