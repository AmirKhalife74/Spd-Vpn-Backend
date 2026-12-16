# Phase 4 — finance and AdMob integration assessment

All amounts are integer micro-units in a configurable ISO currency. Changing currency
never converts old ledger entries: reports select only entries in the selected currency.
Ledger IDs are idempotent; conflicting reuses fail. Admin CSRF, authentication and audit
apply. Manual receipts are not verified payments; subscription prices are not receipts.

Costs are a current-rate model: observed owned-provider deltas plus separately observed
Free client traffic, decimal GB (1,000,000,000 bytes), prorated monthly fixed expenses and
manual expenses. Client Premium/Freemium copies are excluded to prevent double billing.
No exchange rates, historical invoice prices or external VPN Gate total traffic are inferred.
Missing configured costs remain unavailable; intentionally configured zero is supported.
Net is manual receipts minus estimated cost, not actual profit. Cost per reward is partial
observed Freemium bandwidth expense per verified grant, excluding fixed overhead.

## Official AdMob reporting evaluation

The existing GA4 ADC integration does not establish AdMob publisher reporting access.
There is no AdMob authorized-user OAuth configuration in this implementation; earnings
remain explicitly unavailable. No browser account, OAuth tokens or production secrets
were inspected or changed. Before adding reporting, the operator must grant publisher
report access with `admob.report` or `admob.readonly`, store refresh tokens only on the
server, and identify the publisher account. A server-side bounded scheduled cache should
request daily totals in publisher timezone/currency, backfill report adjustments and expose
freshness. Never join report rows to individual installation or reward credentials.

AdMob's ESTIMATED_EARNINGS is a Google-reported estimate, not finalized bank receipts.
Do not present SDK paid callbacks, impressions times invented eCPM, or plan prices as
actual settled earnings. Current UI accurately shows unavailable rather than fake revenue.

References:
- https://developers.google.com/admob/api/v1/how-tos/authorizing
- https://developers.google.com/admob/api/v1/report-metrics-dimensions

Finance forms live in admin/finance.js, isolated from the existing CRUD and VPN logic.
