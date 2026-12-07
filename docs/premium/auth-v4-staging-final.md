# Authentication v4 staging and final readiness

**NO-GO for production cutover.** The remaining gates are privileged backup access, approved staging of the digest references on the VPS, and physical-device verification using the supported released Android builds. The initial feature flag stays explicitly false. This is a local staging result and a read-only production comparison.

## Pinned Linux/amd64 artifacts

| Role | Image digest |
| --- | --- |
| Current production baseline used locally to issue a legacy token | `spdvpn/backend@sha256:11a4b6beed8605ef1cda99e507e6e1840cf8c65122bfbff057c6c25301a38e89` |
| v4 candidate | `spdvpn/backend@sha256:1202de7186fd91e379cabdd5df7a7978bdb7c51dc1a420dbd6e721ef4d3eb63f` |
| v4 runtime-parity fallback | `spdvpn/backend@sha256:ef60a4a5b3d8173a4ea3a6b2a7c3ebe7d3d02fc0463cb3a3501aeefc3246bede` |

The runner checks image ID, architecture and actual container image after each Compose transition. Both v4 images carry the same authentication behavior. The fallback covers a runtime or packaging regression and preserves database compatibility. A code defect shared by both images requires a forward fix.

## Isolated staging checks

Run from the backend directory with the verified local images already available and the fat JAR built.

```bash
./gradlew test buildFatJar --offline
python3 tools/auth-rollout/stage.py
```

The runner creates a fresh Compose project and disposable volume, forces image pulls off, publishes no ports, and runs all HTTP tests from within the isolated network namespace. No production accounts, databases, secret values or provider credentials are used. Synthetic account and operations databases reproduce the verified Premium v1 and operations v2 schemas. The Premium fixture is seeded in WAL mode and snapshotted before staging. A second local backup is taken after stopping the baseline API, and another after v4 commits a recoverable refresh. A fresh read-only production schema comparison during this pass matched every recorded table, column, declared type and primary key. Neither production SQLite file had a WAL sidecar at inspection. The synthetic fixture explicitly exercised committed WAL content anyway.

| Check | Verified in staging |
| --- | --- |
| Migration | v1 account and legacy token survive the candidate startup; Premium snapshot reports v4, both databases pass integrity checks, and operations migration markers remain v2. |
| Legacy Android wire contract | A legacy token issued by the exact previous image refreshes on v4. Reuse of its consumed refresh token fails. Legacy logout invalidates access. This exercises the HTTP payload, not a physical APK. |
| Bound authentication | A credential-bearing login yields Premium entitlement from the synthetic PasarGuard service, and private profile access works. The refresh token cannot be used without its installation credential. |
| Lost response | The staging proxy forwards the recoverable refresh, observes upstream success and closes the downstream connection with no response. Retrying the same operation recovers the pair; a different operation ID fails. |
| Restart and fallback | Restart the candidate and switch to the digest-pinned fallback on the same named volume. The pending operation replays the exact tokens and expiry times, and Premium profile access still works. |
| Admin and entitlement | Create a synthetic account, synchronize it against the local PasarGuard fixture, change its cap, verify CSRF, and disable its subscription. The disabled account remains authenticated and its Premium catalogue is denied. |
| Enforcement, logout and revocation | Multiple logins succeed with a cap configured because the flag stays false. Bound logout invalidates access. Admin revocation invalidates access and pending refresh while the unaffected legacy session still works. Revocation and disabled entitlement both survived another fallback restart. |
| Push and operational isolation | Push operations endpoints load against v2 with delivery paused. The network has no outbound routes or Firebase credentials. SQLite snapshots confirmed zero queued jobs and zero send attempts before and after the drill. |

## Staging versus production

On November 21, 2026 Tehran time, read-only rendering through the live nine Compose layers again matched the running image and environment. Separate in-memory renders of the candidate and fallback overlays differed from production only in the API image reference and explicit `SPD_ENFORCE_LOGIN_DEVICE_LIMITS=false`. In both renders push stayed enabled in `ALL` mode and the Firebase mount and operations volume were preserved. Those renders did not start containers on the VPS.

| Setting | Intentional staging difference or confirmed parity |
| --- | --- |
| Project, API image and data | Disposable local project, pinned Linux/amd64 images and a new named volume. Production uses its live API image and protected named volume. Both put Premium, operations, panel, catalogue and health files at the same container paths. |
| Ingress and admin | Production Caddy HTTPS routes to published host loopback port 8080 and uses secure admin cookies. Staging publishes no ports and exercises the loopback HTTP fixture proxy on 8081 with local-only cookies. Production TLS, Caddy routing and real-device ingress need a separate smoke check. |
| Network and dependencies | Production API uses its existing Compose network and external PasarGuard and VPN Gate. Staging uses `network_mode: none`; the disposable fixture shares only its loopback namespace. Synthetic HTTP URLs, credentials and group IDs replace real upstream endpoints. No live Xray connection is opened. |
| Push | Both keep `PUSH_ENABLED=true` and the same operations DB path. Staging uses `PAUSED`, a random synthetic storage key, and omits `FIREBASE_PROJECT_ID`, `GOOGLE_APPLICATION_CREDENTIALS` and the real service-account mount. No production push registration, OAuth, FCM delivery, or acknowledgment path is exercised. |
| Prober and services | The staging fixture is an additional service. The independent deployed prober stays outside this Compose stack. The staging API uses a synthetic shared secret; its positive and unauthorized probe-result requests were exercised against the synthetic Free catalogue. Production prober process health and real VPN probe traffic are separate smoke checks. |
| Tunables | Port 8080, wildcard CORS, rate limit 120 per 60 seconds, VPN Gate 300/30/86400-second refresh/timeout/staleness and PasarGuard 10000-ms timeout match live values. Production local HTTP bypass flags are false; staging allows local HTTP only. |
| Container policy | API root filesystem is read-only, Linux/amd64 and uses the image's default service user. Staging `/tmp` uses the same size and mount restrictions with `noexec` added; production has `exec`. Staging has no automatic restart policy because transitions are explicit. Production uses `unless-stopped`. No extra production CPU, memory or PID limits were inferred. |

## Production backup access and authorizations

Read-only probes confirmed that the SSH deploy user cannot directly read either live database or the companion files in the protected volume. `sudo -n -l` reported that a password is required, and noninteractive sudo checks could not establish read access to either database. The release and backup parent directories exist and are writable to the deploy user, but are mode 0775. A privileged operator must pre-create a 0700 backup directory and verify read access, protected destination, ownership and available space. The Linux Docker-volume snapshot path was rehearsed locally. Using Docker to access the live data volume for backups would still require an operator-approved backup command and window. No production database or production credentials were exported, and no live backup was attempted.

Read-only permission recheck:

```bash
ssh -o BatchMode=yes -o StrictHostKeyChecking=yes spdvpn '
  sudo -n -l
  docker inspect --format "{{range .Mounts}}{{if eq .Destination \"/app/data\"}}{{.Name}}{{end}}{{end}}" spdvpn-api-1
  stat -c "%n %a %U:%G" /opt/spdvpn/backups /opt/spdvpn/releases
  df -Pm /
'
```

## Deployment sequence after separate authorization

1. Transfer or pull the exact candidate and fallback from an approved artifact channel and verify their digest and Linux/amd64 platform on the VPS. Reconfirm the nine-layer Compose baseline, resource headroom, and running production image before any stop. Stage approval does not authorize a cutover.
2. In the approved window, quiesce API writes and notification launches. Take a common protected snapshot of Premium SQLite, operations SQLite and panel content, and retain configuration, catalogue and health snapshots as applicable. Run backup integrity checks and isolated restores. Keep the prober and Caddy in place.
3. Render the current live stack with the authentication overlay. Compare privately against baseline. Only the image digest and `SPD_ENFORCE_LOGIN_DEVICE_LIMITS=false` may differ. Start only the API using the verified digest, without rebuilding. Check both live health endpoints, legacy login/refresh against a consented QA account, Premium entitlement and profile retrieval, admin and announcement routing, push operations availability, and prober result freshness. Verify push remains `true` / `ALL` through runtime metadata. Require normal error and restart rates before releasing Android.
4. Release Android separately after v4 is healthy. Keep limits off through migration and physical validation. Review the separate activation checklist in [the readiness runbook](auth-v4-production-readiness.md).

Use the baseline array, backup commands and normalized Compose comparator in the [operator runbook](auth-v4-production-readiness.md). The authorized image substitutions are:

```bash
export SPD_AUTH_V4_IMAGE=spdvpn/backend@sha256:1202de7186fd91e379cabdd5df7a7978bdb7c51dc1a420dbd6e721ef4d3eb63f
FALLBACK=spdvpn/backend@sha256:ef60a4a5b3d8173a4ea3a6b2a7c3ebe7d3d02fc0463cb3a3501aeefc3246bede
# After authorized artifact transfer, verify both digest references are present.
for image in "$SPD_AUTH_V4_IMAGE" "$FALLBACK"; do
  test "$(docker image inspect --format '{{.Id}} {{.Os}}/{{.Architecture}}' "$image")" = "${image#*@} linux/amd64"
done
NEXT=("${BASE[@]}" -f "$RELEASE/compose.auth-v4.example.yaml")
"${NEXT[@]}" config --quiet
# Run only after the approved backup, restore and config gates pass.
"${NEXT[@]}" up -d --no-build --pull never --no-deps api
curl --fail --silent --show-error https://api.spdapp.shop/health/live
curl --fail --silent --show-error https://api.spdapp.shop/v1/health

# Approved rollback only; use the current v4 databases and keep recovery available.
export SPD_AUTH_V4_IMAGE="$FALLBACK"
"${NEXT[@]}" config --quiet
"${NEXT[@]}" up -d --no-build --pull never --no-deps api
```

Stop or roll back on migration or backup inconsistency, legacy auth failures, mismatched replay results, access after confirmed revocation, unexpected device-limit rejection, unhealthy or repeatedly restarting API, push queue anomalies or missing push operations. After migration, use only the v4 fallback with the current databases and repeat replay and revocation checks. The old production image cannot be the routine rollback target. Restoring a pre-cutover snapshot over newer tokens, revocations or accepted push jobs requires a separate incident decision.

## Remaining risks and physical sign-off

No physical device was attached. Test the oldest supported and current deployed Android builds and the candidate on real hardware. Required scenarios are airplane mode before and after commit, Wi-Fi/mobile switching, VPN disconnect/reconnect, app process death after refresh submission, backend outage or timeout, lost-response recovery, and admin revocation while recovery is pending. Also test an upgrade with an existing encrypted legacy session. Perform separate confirmation of actual Premium VPN traffic and the FCM/prober operating baseline using approved QA devices and accounts.

A cached Xray credential can continue authenticating directly to PasarGuard/Xray after SPD revokes a login session. The auth rollout only blocks SPD refresh and future private profile retrieval after server validation. Recovery itself remains bounded by the window and availability of the device's encrypted installation credential. Older unbound clients retain single-use refresh.

No production deployment, live database changes, PasarGuard changes, enforcement activation, Android publication, or production notifications were performed.
