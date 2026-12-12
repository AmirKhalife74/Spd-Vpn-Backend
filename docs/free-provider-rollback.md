# Reversible Free provider selection

The Free page in Admin has persisted independent controls for default provider,
VPN Gate collection/probing, and Free Xray collection/probing/publication.
Existing source approval, per-source switches and permission records remain in force.
Additional flags use the existing settings record, without a schema migration.

For VPN Gate select `VPN_GATE`, enable both VPN Gate controls and disable all three
Xray controls. Keep the Xray database, encryption key, Healthy Pool and client-health
tables mounted. No sources or historical results are deleted. Deployment safety
switches `VPN_GATE_COLLECTION_ENABLED` (API) and `VPN_GATE_PROBER_ENABLED` (worker)
must be true. Admin can then pause/resume without restarting services. Worker polling
fails closed if provider control is unavailable.

`GET /v2/free/provider` is additive and no-store, returning only provider identity
and the VPN Gate probe switch. Existing v1 APIs are unchanged. Updated Android clients
read it at initial loading and manual refresh; provider/catalog changes never switch
a healthy active tunnel. Existing Xray-only clients require the updated APK for VPN Gate.

Retain exact images, merged Compose configurations, protected runtime configuration
and quiescent snapshots of all API-mounted data before cutover. Extract snapshots
into isolated directories and integrity-check SQLite files before recreating API.
Keep Premium/operations data in place during image rollback to preserve later writes.
An old binary ignores the additional settings JSON fields. Data recovery is a separate
explicit incident decision; never overwrite newer Premium writes for image rollback.

To restore Xray later: approve authorized sources normally, enable collection/probing,
wait for fresh successful server-side qualification, enable publication and select
`XRAY`. Expired results remain ineligible. Pause VPN Gate via Admin as desired.
Provider changes never grant source authorization.

## Production restoration — 12 December 2026

Deployed runtime revision `f73558c` to the existing API and VPN Gate worker. The API
retains its exact mounts/environment apart from the two VPN Gate enable flags.
Worker concurrency is 1 on the existing VPS, with the existing 25-server sweep budget
and scheduling/request limits. Both containers use `unless-stopped` restart policies.
Staging remains stopped. No reverse proxy, Premium relay, auth or Firebase configuration changed.

Protected recovery directory: `/opt/spdvpn/releases/vpngate-restore-20261212`.
The deployment saved previous images, runtime/Compose configuration and quiescent
Free/Premium/operations data archives. Archives were extracted into isolated paths;
all three SQLite integrity checks passed and archive checksums were reverified.
`python3 /opt/spdvpn/releases/vpngate-restore-20261212/rollback.py` validates recovery
artifacts without changing production; `--execute` restores the previous API image
and environment and stops the VPN Gate worker, preserving current database writes.
Admin provider/worker controls are the normal reversible operational path.

Initial production verification: fresh VPN Gate catalog of 97 records, zero rejected
source rows, 24 already marked healthy during the first sweep. Free v2 publication
returns zero profiles and provider reports `VPN_GATE`. API liveness, v1 health/catalog,
Admin and v2 routes returned 200; Premium's protected server route still rejected
unauthenticated requests with 401. Local API checks measured 26–68 ms; external
HTTPS checks measured roughly 550–700 ms from the development network. These are
samples rather than load-test guarantees.

The switch preserved three source records, 12,624 endpoints, 13,279 source-profile
records and 41 Healthy Pool records. Live worker logs show successful VPN Gate probes
and ordinary per-relay failures. Physical-device internet verification remains pending
because the Note 10 disconnected from ADB during builds; backend probe success is
not a claim of working phone traffic.
