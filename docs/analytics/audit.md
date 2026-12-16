# Phase 1 audit — sources, definitions, boundaries

Baseline client d88e5fc + preserved localization/update work 8cc55ce; backend
e842464 + preserved work 8b4c5ae. New work is isolated on codex/admin-analytics-v1.
No production files, databases, providers, permissions or credentials were read or
changed. Existing client/backend changes are committed before analytics work.

Sources inspected: premium accounts/user_sessions/audit tables and cached provider
RemoteUser, Freemium sessions/offers/rewards/daily_bytes (seven-day raw retention),
operational registrations/presence/send outbox/GA4 cache, PanelPresence, Firebase
consent and ConnectionAnalytics, rewarded callbacks and signed SSV routes.

Available: total registered SPD accounts and creation dates; requested Premium
expiration/disabled policy; last observed provider used_traffic (combined only,
not a daily history); Freemium grants, current used traffic, offer tokens and
verified reward transactions within retained source history; current client
heartbeat estimates (not provider-confirmed connected users); app version/channel
from registrations; consented aggregate GA4 activity when configured.

Not historically available: total VPN Gate traffic, per-destination or external
relay traffic, upload/download split from PasarGuard, historical session duration,
complete rewarded funnel, verified payments, AdMob reporting credentials, stable
cross-mode identity conversion, or acquisition retention. Plan prices are not
payment receipts. AdMob ESTIMATED_EARNINGS is publisher-reported estimated earnings,
not settled payments. OAuth reporting access must remain server-side.

Implementations must label account users vs anonymous installations vs sessions;
client-observed and provider-observed traffic stay separate. New collection has an
explicit coverage start; missing history is never synthesized. D1/D7/D30 are exact
UTC day returns of first-observed installation cohorts, not acquisition cohorts.
No fingerprinting or joining Freemium anonymous identities to Premium accounts.
Cross-mode conversion remains unavailable unless independently verifiable.

Analytics uses a separate, disposable SQLite database and fail-open integration;
no additional infrastructure. Source snapshots are refreshed off request paths,
not by polling PasarGuard. Dashboard queries use indexed aggregates and bounded
caches. Auth, rewards and VPN decisions cannot depend on analytics availability.
Telemetry is opt-in, closed-schema, batched, installation-authenticated and
idempotent. Destinations, DNS, contents, subscription configurations and credentials
are excluded. Reports export aggregate rows only, under existing admin auth/audit.

AdMob references: https://developers.google.com/admob/api/v1/how-tos/authorizing
and https://developers.google.com/admob/api/v1/report-metrics-dimensions.
