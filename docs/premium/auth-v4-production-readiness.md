# SPD VPN authentication v4 production readiness

**Decision · NO-GO for production cutover.** Read-only production preflight and a local compatibility and restore rehearsal passed. The Linux/amd64 candidate and separate v4 runtime-parity fallback have local image IDs and passed the synthetic restore drill. Before authorization, stage and verify those exact artifacts under the live-shaped stack, then run physical-device and production-baseline smoke tests with consented QA accounts. First Login Wins stays off during the backend and Android rollout.

## Live read-only evidence

Audit date is November 21, 2026 in Tehran. The target was the existing `spdvpn` SSH alias with strict host key checking. Only Docker metadata, selected flags, SQLite schema pages and unauthenticated GET status codes were collected.

| Check | Result |
| --- | --- |
| API | `spdvpn/backend:announcement-decouple-approved`, image ID `sha256:11a4b6beed8605ef1cda99e507e6e1840cf8c65122bfbff057c6c25301a38e89`. Healthy and running with zero restarts. Embedded JAR SHA-256 `1fc6a12409deb4c6fd65c7eed38480068dc1beb8abab618de0f017488c5eea4e`. |
| Prober | Running independently, zero restarts, image ID `sha256:6cbeb354f13e0efc46a8d311ecf1d4c94fba29b6ba638d9574826d3f3d0be893`. |
| Premium database | `/app/data/premium.sqlite` on `spdvpn_spdvpn-data`, mode 0600, UID/GID 999. Schema v1 with announcement tables. Baseline account and session columns support the additive v1–v4 path. No replay table present. |
| Push operations | `/app/data/push/operations.sqlite` exists, mode 0600, UID/GID 999. Read-only operations migration markers are 1 and 2. The push database's SQLite `user_version` is independently 0. |
| Running configuration | The nine currently layered Compose inputs render the running API image and environment values. Device-limit flag absent. The v4 code defaults to off, and the initial-rollout overlay pins it explicitly to `false`. Push is **enabled** in `ALL` mode, with a read-only Firebase mount. Preserve those live settings during the authentication cutover. The older push-paused overlay alone represents an outdated baseline. |
| Public and loopback checks | Liveness, Premium product and Android bootstrap returned HTTP 200. Account status and admin users returned HTTP 401 without credentials. Loopback versioned health returned 200. Authenticated production requests and VPN connections were outside the read-only check. |
| Host snapshot | Linux x86-64. About 2,876 MiB free disk, 1,142 MiB available memory, and no swap use. One sample showed about 381 MiB API RAM and 147 MiB prober RAM. Recheck the free-space budget after including the image archive, unpacked candidate, retained fallback, and backup copies. One sample does not establish capacity under sustained load. |

The live Premium v1 and operations v2 table columns and primary keys matched the local baseline definitions. The production and rebuilt JARs contain byte-identical copies of all four shared migration resources. All 105 production operations classes and 94 production panel classes matched the rebuilt JAR byte for byte. These comparisons do not replace end-to-end push and announcement checks.

Repeat the metadata probes immediately before any approved cutover. Use the Compose paths and working directory from the running API labels.

```bash
ssh -o BatchMode=yes -o StrictHostKeyChecking=yes spdvpn \
  'docker inspect --format "{{.Config.Image}} {{.Image}} {{.State.Health.Status}} {{.RestartCount}}" spdvpn-api-1'
ssh -o BatchMode=yes -o StrictHostKeyChecking=yes spdvpn \
  python3 - < tools/phase27/production_readonly.py
ssh -o BatchMode=yes -o StrictHostKeyChecking=yes spdvpn \
  python3 - < tools/phase27/schema_readonly.py
```

The older metadata collector expects host-volume access and can report a permission error. The separate schema-page probe reads through the running container and was used to verify the Premium schema. Check for an active WAL sidecar before treating base-file schema pages as current. Use an authorized consistent snapshot for any WAL-inclusive confirmation. Keep raw Compose output, environment values, database files and credentials private.

## Local evidence and remaining gates

```bash
./gradlew test buildFatJar --offline
python3 tools/auth-rollout/rehearse.py
docker build --platform linux/amd64 --tag spdvpn/backend:v4-readiness-local .
python3 tools/auth-rollout/build-runtime-parity.py
SPD_QA_V1_IMAGE=spdvpn/backend:announcement-decouple-approved \
SPD_QA_V4_IMAGE=spdvpn/backend:v4-readiness-local \
SPD_QA_V4_FALLBACK_IMAGE=spdvpn/backend:v4-runtime-parity-local \
python3 tools/auth-rollout/rehearse.py
```

The local Linux/amd64 candidate image ID is `sha256:1202de7186fd91e379cabdd5df7a7978bdb7c51dc1a420dbd6e721ef4d3eb63f`. The separate runtime-parity fallback image ID is `sha256:ef60a4a5b3d8173a4ea3a6b2a7c3ebe7d3d02fc0463cb3a3501aeefc3246bede`. The fallback uses the audited production runtime image with the verified v4 JAR and its native libraries. Both use the v4 authentication code, so switching images preserves sessions but cannot fix a defect shared by that code. Preserve a forward-fix path. Confirm immutable registry digests or archive checksums at staging.

The rehearsal seeded a synthetic v1 database with committed WAL content. It also started the exact production image locally, issued a legacy token from it, and carried that token into the v4 candidate. It verified a protected consistent backup, startup migration to v4, preservation of account expiry and quota, rotation of the carried-over legacy token, and legacy sign-ins with a configured cap while the flag was false. It replayed an outstanding operation after switching to the v4 fallback on the current database. It then backed up and restored the v4 database separately, replayed the same credentials after restart, and confirmed logout remained effective after another restart. The synthetic operations v2 database also survived its own backup and restore. Local push delivery was paused and no production database was copied.

The legacy JSON login and refresh requests work against v4, including refresh of a pre-migration token. Older clients retain single-use refresh. Confirm exact supported released Android builds against the pinned staging image before approving production. The recoverable endpoint is needed before new Android clients first attempt recovery. A recoverable refresh attempt must never fall back to the single-use endpoint while its outcome is unknown.

Before production approval, verify:

- The immutable Linux/amd64 image and a separate known-good v4-compatible fallback or forward-fix artifact are reviewed and staged. Both must open v4 and replay an outstanding operation from the same live database. The local cross-image replay drill establishes recovery compatibility. Repeat the smoke tests in the production-shaped staging stack before approval.
- The exact candidate preserves announcement behavior, existing push registrations and jobs, Free catalogue and prober integration, Caddy routing, admin CSRF, and Premium entitlements in isolated staging. Stage with production-shaped configuration and a paused or synthetic push provider. Production credentials and actual users' databases stay in their protected environment.
- The operator has verified protected backup and restore access for both volumes and companion files, with approved maintenance and QA windows. Health alone is inadequate because the API can start with push configuration unavailable.
- Approved synthetic or consented QA accounts exercise a currently deployed Android build against the pinned candidate. Capture existing sign-in, refresh, active account status, subscription data, and VPN connect/reconnect as comparison evidence. Device identifiers, tokens and configs stay out of reports.

## Approved rollout procedure

1. Build and record the immutable image digest off-host. Sign or checksum the archive and transfer it only after explicit authorization. Record absolute live Compose paths, project name, effective settings and image IDs. Preserve the prober, current Caddy and secret mount. Render the candidate by adding `deploy/compose.auth-v4.example.yaml` after the full live stack. Privately compare normalized Compose JSON and allow only the API image and `SPD_ENFORCE_LOGIN_DEVICE_LIMITS=false` to change. Record only comparison booleans. Recheck disk and memory headroom.
2. In the approved window, stop only API writes and freeze notification launches. Take a common protected snapshot of both SQLite databases, panel content, and current configuration. Copy catalog and health snapshots if present. Record hashes, ownership and permissions. Verify both SQLite restores in a clean staging directory and run the candidate there with outbound push paused. Retain a separate post-migration v4 recovery point. Database snapshots must never be restored blindly over newer tokens, revocations, or push delivery state.
3. Start only the verified API replacement. Confirm the running image ID, v4 migration, operations schema, effective false enforcement flag, and current push settings. Check HTTPS and loopback health, protected routes, Free and Premium catalogue, existing-device refresh, older-client sign-in, announcement visibility, and approved push/prober smoke checks. On a disposable QA account check rejected unauthorized requests and repeated recoverable refresh after a dropped response. Watch structured rejection and error counts, API restarts, push queue and database errors without logging secrets.
4. Release the compatible Android client only after the v4 backend has passed the approved observation window. Keep the enforcement flag false through the Android migration and physical-device validation.

Future operator commands, for use only after authorization. `BASE` is the Bash array of the verified production Compose command and all current inputs. `NEXT` appends the auth overlay. `RELEASE` is the approved release directory, `DATA` is the verified volume path, and `BACKUP` is a newly created private directory. Preserve the authorized stack working directory and interpolation context.

```bash
export SPD_AUTH_V4_IMAGE='verified-immutable-image-reference'
NEXT=("${BASE[@]}" -f "$RELEASE/compose.auth-v4.example.yaml")
"${NEXT[@]}" config --quiet
"${NEXT[@]}" config --images
python3 - "${#BASE[@]}" "${BASE[@]}" "${NEXT[@]}" <<'PY_COMPARE'
import json, os, subprocess, sys
size = int(sys.argv[1])
def render(argv):
    return json.loads(subprocess.run(argv + ["config", "--format", "json"],
                                     check=True, capture_output=True, text=True).stdout)
base = render(sys.argv[2:2+size])
candidate = render(sys.argv[2+size:])
base["services"]["api"]["image"] = os.environ["SPD_AUTH_V4_IMAGE"]
base["services"]["api"].setdefault("environment", {})["SPD_ENFORCE_LOGIN_DEVICE_LIMITS"] = "false"
if base != candidate:
    raise SystemExit("Unexpected Compose differences")
print("Only the verified image and explicit false flag differ")
PY_COMPARE

# Run only in the authorized window after operator checks and backup access verification.
"${BASE[@]}" stop api
sudo python3 "$RELEASE/sqlite_backup.py" "$DATA/premium.sqlite" "$BACKUP/premium.sqlite"
sudo python3 "$RELEASE/sqlite_backup.py" "$DATA/push/operations.sqlite" "$BACKUP/operations.sqlite"
for name in panel-content.json vpngate-cache.json server-health.json; do
  if sudo test -f "$DATA/$name"; then
    sudo cp -p -- "$DATA/$name" "$BACKUP/$name"
  fi
done
# Verify checksums, isolated restores and staged image before starting.
"${NEXT[@]}" up -d --no-build --pull never --no-deps api
docker inspect --format '{{.Image}} {{.State.Status}}' spdvpn-api-1
docker inspect --format '{{range .Config.Env}}{{if eq (index (split . "=") 0) "SPD_ENFORCE_LOGIN_DEVICE_LIMITS"}}{{println .}}{{end}}{{end}}' spdvpn-api-1
```

## Rollback and stop triggers

Stop before replacement if backup integrity, restore tests, artifact identity, Compose parity, capacity or migration checks fail. After cutover, halt advancement if legacy login or refresh regresses, replay issues a different token pair or admits an invalid or revoked request, a device-limit error appears while the flag is off, API health or error rates materially degrade, push configuration disappears, or queued jobs appear duplicated or lost.

- Once v4 is on the live database, use only a tested v4-compatible fallback with the recovery endpoint and the **current** databases. Take fresh protected snapshots and compare the fallback's configuration before replacing only the API. Verify a pre-existing pending operation and revocation state again. Never repoint to the current v1 production image, lower `user_version`, drop the replay table, or overwrite live data with the pre-cutover snapshot to perform routine rollback.
- If no tested compatible fallback is available after migration, stop advancement and use a forward fix while protecting live data. Reverting the Android rollout independently requires preserving backend v4 support and accounting for bound sessions older clients cannot refresh. Snapshot restoration is incident recovery with explicit approval and reconciliation for lost writes, revoked tokens, and push delivery outcomes.
- After a later enforcement activation, rollback by setting the flag to false on every serving instance and keeping the v4 backend and current authorization records.

## Physical Android acceptance scenarios

Use the oldest supported and current Android releases, one legacy app build and the candidate, two devices and a third installation for capped admission. Run destructive and fault-injection scenarios only in staging. Use a staging proxy that can drop a refresh response after the server commits, or return temporary 5xx without reaching the backend. Capture timestamps, status/error codes, device count and pass/fail, excluding profile bodies and credential material.

| Scenario | Pass condition |
| --- | --- |
| Airplane mode at refresh time | Account stays locally present. After connectivity returns, pending refresh completes without password prompt. Repeat for requests interrupted both before and after commit. |
| Wi-Fi to mobile and back | Force a refresh during each switch. The same installation keeps one slot, avoids a sign-in prompt and resolves account status on the new network. |
| VPN disconnect and reconnect | A failed reconnect does not clear the SPD session. After recovery the authorized user can fetch a current profile, subject to entitlement. |
| Process death after send | Drop the response after upstream commit and force-stop the app. On cold start the same pending operation recovers and succeeds against `/me`. Also cover restart after the returned access token has expired but while replay is still valid. |
| Backend timeout or 5xx | Stored authorization remains, attempts are bounded, and refresh succeeds after service returns. Confirm app behavior with short-term and repeated failures. |
| Revocation before replay | Revoke the staged installation before network recovery. Pending replay and private SPD endpoints reject it. Another authorized installation remains signed in. |
| Upgrade from deployed Android | An existing encrypted legacy session restores and rotates normally. A deliberate sign-in enrolls the installation. Same-device re-login and restart use one token slot. |
| Capped admission, staging only | At cap two, the third installation receives the localized device-limit error. The first two refresh and remain authorized. Logout frees a slot. Lowering a cap preserves existing installations. |

## Separate approval gate for enabling limits

- [ ] Exact supported Android builds have passed the physical scenarios and release telemetry confirms acceptable adoption for accounts to be capped.
- [ ] Legacy sessions are accounted for, with a support process for upgrades, stranded slots and disputed revocations. Admins explicitly select capped accounts and understand that existing authorizations are preserved.
- [ ] Concurrent admission, two-instance replay, logout, admin revocation, and rollback by resetting the flag have passed on the exact staging image.
- [ ] Diagnostics and alerts distinguish admission errors from outages and never contain tokens, installation secrets or Xray credentials.
- [ ] Product and support have communicated the remaining VPN limitation. SPD revocation prevents access to private SPD endpoints and new profile issuance after validation. Previously issued Xray credentials can authenticate directly against PasarGuard/Xray until that layer rejects or rotates them. The approval decision must explicitly accept this limitation or wait for separate data-plane revocation.
- [ ] An authorized operator approves activation as a separate change and verifies a consistent setting across serving instances.

No production API requests that mutate state, file writes, backups, cutover, app publication, or enforcement activation were performed during this audit.
