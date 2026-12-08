# Automatic Free Xray

Free v2 returns up to ten currently qualified endpoints. Selection first prefers unseen IP networks, sources and verified countries, then health score; diversity is a soft constraint so a small pool remains usable. Profile retrieval still requires the exact currently healthy revision. No credentials enter list responses.

## Worker configuration

`VPN_GATE_COLLECTION_ENABLED=false` prevents scheduled and administrative VPN Gate downloads. The cache and all v1 routes remain available with their existing staleness policy. Default `true` preserves existing installations. `VPN_GATE_PROBER_ENABLED=false` parks the legacy worker without network requests or a container restart loop. Set both back to `true` to restore workers. Do not start a second Xray collector/prober against the same SQLite catalog.

The existing FreeXrayRuntime owns continuous subscription collection and the Xray worker; no new worker architecture is introduced. Approved sources, candidate leases, known-first probe budgets, health expiry, revalidation, score thresholds and process cleanup remain unchanged. Set Admin Panel concurrency to 2 and sweep budgets to 12 total / 4 new only where host capacity permits; settings are bounded by existing validation. Research-only sources stay in an isolated staging database, never in production or a public production feed.

The Phase 5 environment example opts into Xray-only mode. The normal Compose environment defaults remain compatible. This change does not apply configuration to production.

## Android contract

The new Android Free experience consumes v2 only. It checks at most ten validated public endpoints, with three simultaneous checks, a 1.5-second TCP connect limit and a 35-second overall ranking deadline. TCP latency is measured before connection using the device network; unreachable or invalid profiles are omitted. TCP reachability does not prove a working relay: the existing native TUN must pass a network-bound HTTPS request to SPD and a separate public HTTPS 204 before publishing CONNECTED. Premium keeps its existing readiness behavior.

A sustained Free public HTTPS outage (two consecutive 30-second monitor failures) ends that attempt and advances through remaining candidates. Failed candidates are not recycled until a new manual attempt. Existing ownership fencing, permission handling, profile expiry, full IPv4/IPv6 TUN routes and notifications remain in use. No VPN Gate fallback is part of the new Android Free flow. Older clients retain their original v1 contract.

Advertising code and policy are unchanged: only the manual connection is eligible, with the existing 20-second opportunity and five-minute interval. Automatic retries never create another manual ad opportunity.

## Verification and rollback

Run `./gradlew --offline test :prober:test buildFatJar`. Test the paired Android Play and Direct variants and real HTTPS from a separate Android UID on the physical device. Keep staging credentials, catalog backups, environment files and APKs outside Git.

For staging rollback stop only the isolated candidate, restore its previous environment/image and quiescent catalog/data backup, and restart its previous container. Android rollback uses the prior QA APK. No production service or reverse-proxy production route needs modification.

## Independent publication control

Source collection approval and publication are independent. The Admin Panel creates sources with publication disabled, approves collection separately, and offers a publication toggle. Enabling publication requires an approved source and existing permission evidence; the operator must verify actual redistribution rights before enabling it. Disabling publication immediately removes catalog and profile API eligibility without stopping collection or healthy rechecks. Every change is audited. The API draft field `publicationEnabled` defaults to the previous behavior for backward compatibility; current Admin Panel explicitly sets it false. SQLite catalog schema 6 preserves existing source behavior during upgrade. It does not change Premium or operations databases.

The production permission review on 2026-12-08 did not establish upstream redistribution rights for FreeVPNKeys, Au1rxx, or morpheusadam. Pending entries may record published terms and missing authorization truthfully; they are not permission grants. Keep research endpoints in the separate staging catalog. FreeVPNKeys published terms limit subscription polling to hourly; research collection must use an interval of at least 60 minutes.

Collection and probing also have independent Admin Panel switches. Pausing collection invalidates in-flight collection epochs but retains current profiles; probing may continue until their expiry. Pausing probing stops new claims and ignores late probe results; already qualified publication remains bounded by its original health expiry. Publication can be disabled immediately without stopping either worker. Source approval/withdrawal remains the master permission gate.
