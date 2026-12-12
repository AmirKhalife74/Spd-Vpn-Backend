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
