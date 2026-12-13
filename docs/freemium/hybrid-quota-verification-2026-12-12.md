# Hybrid quota enforcement and native revocation — 2026-12-12

Local implementation; no deployment. The existing Premium provider, administrator
and authorized groups are reused. No existing Premium user was changed.

## Backend changes

Session responses expose the cumulative authorized `grantedBytes` target alongside
observed usage, expiry and the existing monotonically increasing reward count. There
is no client API for authorizing grants, overriding expiry or setting native usage.
Signed SSV, transaction/nonce replay protection, daily budgets and native absolute
limit updates are retained.

Reconciliation now includes expired sessions even after a long backend outage rather
than dropping them after a two-minute window. A confirmed disable marks the session
terminal, preventing exhausted rows from starving later work. Newly observed native
exhaustion triggers a disable in that same reconciliation round. Unconfirmed updates
remain durable and retryable. All native mutations retain exact Freemium ID/name/marker
checks; Premium users cannot be adopted or revoked through this path.

The Android counterpart implements a service-owned local meter and private durable
journal; see the client repository `docs/freemium/hybrid-quota.md`. Local cutoff is
independent of the success/latency of the subsequent backend revocation request.

## Live native revocation

Two bounded runs each used one new uniquely marked temporary Freemium identity on
the existing provider and a pinned Linux Xray core with TCP/REALITY. Each baseline
completed a real HTTPS request through its supplied profile. Only that identity was
explicitly disabled, then deleted and deletion confirmed. No other user was modified.
Temporary core processes/profile files were removed. This was not an Android test.

First run: a new HTTPS request still succeeded 0.3 seconds after disable; subsequent
requests failed from 2.5 seconds onward. Native readback consistently said disabled.
The sustained download process remained running, but the first harness did not record
payload progress, so process liveness alone was not treated as proof of traffic.

Second run recorded actual output-file progress. The baseline was HTTP 200, 4,096
bytes in 0.271 seconds. New connections failed from the first post-disable sample
at 0.3 seconds through the last sample at 23.1 seconds. However, the already open
transfer's delivered payload grew from 2,871,296 bytes at disable to 14,991,360 bytes
at the last sample: another 12,120,064 bytes delivered after disable. It was terminated
by the bounded harness; its eventual natural lifetime was not measured. This finding
does not distinguish already buffered bytes from continuing relay reads, but it does
show that disabling credentials did not immediately cut off the existing stream.

## Result and remaining verification

Native explicit revocation blocks new authentication after propagation, but it does
not demonstrate immediate termination of established traffic. Together with the prior
native expiry/byte-limit failures, this remains a release blocker for a strong
server-side ceiling or protection against modified clients. The Android local cutoff
closes its own TUN/core; it is not represented as a fix to native node enforcement.
No panel job interval, node configuration, existing Premium user or container was
changed to hide this limitation.

Automated coverage includes granted-target exposure, same-user rewards without usage
reset, expired-session revocation after a ten-minute outage, same-round exhaustion,
provider failures/retry, ownership rejection, signed SSV and replay protection.
Physical Android service quota cutoff and a live Google-signed reward renewal remain
unverified; no APK was installed, ad requested, or application deployed in this task.
Sanitized detailed reports are retained outside Git in
`~/Downloads/spd-fm-provider-reuse-20261212/revocation*-report.json`.

Final automated results: backend 234 tests (zero failures/errors, four skipped),
Prober 36 (zero failures/errors/skips); Android Direct and Play each 320 tests
(zero failures/errors, three skipped per variant). Both debug variants compiled.
Production API/Prober images remained `vpngate-restore-f73558c`, with the API healthy.


Dated follow-up: [2026-12-13 physical QA](device-qa-2026-12-13.md). Earlier failed native-enforcement results remain valid; actual Google SSV and Android cutoff are now separately evidenced.
