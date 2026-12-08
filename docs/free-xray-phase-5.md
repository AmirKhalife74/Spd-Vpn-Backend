# Free Xray Phase 5 staging and recovery

The collector and Xray probe worker run in the API process. The existing VPN Gate Prober remains a separate service. Keep the current VPN Gate, Premium, authentication, Admin Panel and proxy configurations in the Compose stack.

## Candidate and source checks

1. Build the API candidate off-host for the VPS architecture from the reviewed backend revision. Record the image ID and source revision. Build the Xray CLI from the core commit in [Phase 2](free-xray-phase-2.md) for the same architecture and record its SHA-256. Test the transport matrix and loopback suite with the same core revision.
2. Use a private environment file based on the [example](../deploy/free-xray-phase5.env.example). Provision a separate catalog directory owned by the API user, a read-only mount for the pinned executable, and a stable catalog encryption key in private storage. Render [the overlay](../deploy/compose.free-xray-phase5.example.yaml) last on an isolated staging stack. Verify all existing mounts, limits, and service definitions before enabling the worker.
3. Record source-operator permission for fetching, probing and public credential redistribution. Whitelist exact source hostnames. Start with one approved source, concurrency one and a low newcomer budget. Confirm the Admin Panel shows fetch, acceptance and rejection counts without credentials. A source may be withdrawn to remove its candidates immediately.
4. Provision the [benchmark origin](../deploy/free-xray-benchmark.Caddyfile.example) on an approved HTTPS host. Serve a 204 health path and at least 256 KiB via the download path. Configure a separate approved HTTPS DNS-over-HTTPS JSON resolver for a stable A record and its known public IPv4 answer. The prober validates TLS and requires port 443. Only supply the optional country header if the origin determines the exit country for each request.
5. On staging, verify empty catalog before qualification, successful health checks, revision-matched profile retrieval with no-store, expiry and withdrawal, ETag/304, and failed recheck removal. Exercise legacy VPN Gate, Premium sign-in/refresh and tunnel, and the Admin Panel. Record staging status and resource use. Review the [existing API-only rollback procedure](phase27-vps-preflight.md) against the current Compose stack and production image, including a synthetic rehearsal if application rollback changes database schema.

## Production gates

Verify the online snapshots and restore copies. Take a synchronized recovery point in an approved maintenance window if recovery must align SQLite and JSON state. Save the exact running API image ID and original Compose inputs. An online snapshot of each database is consistent within that database. Check host RAM, disk, image and native core hashes, HTTPS routes, and file ownership. Production remains on its current configuration until the candidate and approval gates pass.

If a rollout is authorized, change only the API service. Keep the prior image, existing VPN Gate Prober, and Caddy active. For catalog-only failures, pause the source or remove the Free Xray overlay and restart only the API with the original Compose inputs. For regressions, restore the original API image through those inputs and verify legacy liveness and authentication. Keep the volumes in place. Restore database snapshots only as a separate recovery decision that accounts for intervening writes.

## Note 10

Build the Play debug flavor from the reviewed client branch after the staging HTTPS origin is confirmed. The placement override uses the existing test ad unit and installs under the separate QA package suffix.

```bash
./gradlew :androidApp:assemblePlayDebug \
  -Pspdvpn.backendBaseUrl=https://staging.example.test/ \
  -Pspdvpn.firebaseDisabled=true \
  -Pspdvpn.debugAdPlacement=AFTER_MANUAL_CONNECT
```

Install it manually alongside the production app. Before recording, verify app version, base URL and VPN consent. Confirm catalog and country selection, an automatic Free connection, healthy traffic, reconnect, failed-endpoint failover, VPN Gate fallback, and Premium ownership. On an eligible user-initiated Free connection, observe the existing 20-second ad window and five-minute cooldown. Check normal AdMob callbacks without generating extra live ad requests.
