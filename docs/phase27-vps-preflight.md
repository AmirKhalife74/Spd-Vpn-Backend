# Phase 2.7 VPS rollout and rollback runbook

The candidate passed local container validation with push disabled. The API-only replacement is eligible for a controlled maintenance cutover after the gates below. Production is still running the October 25 backend. Full push operation requires a separate staging validation and approval.

## 1. Candidate and operator prerequisites

- Use the candidate from this backend checkout. Baseline Git HEAD is `6b53ba8cd2dbe5f7ac2feb4a47fea622e2313abb` with the reviewed Phase 2.6 working-tree changes and the Phase 2.7 Dockerfile fix. The tested artifact is Linux/amd64, image ID `sha256:c100a9be2ba1530e8f65be71383294f395264ef6b8e5f880fb93c6fc691df5eb`. Preserve its exact image archive and checksum together with the overlay and backup helper. Verify any rebuild as a new candidate.
- Schedule a short API maintenance window. An operator needs existing Docker access, host privileges for the volume backup, protected backup storage and one authorized Free/Premium test device or account. Verify existing Admin Users/Plans, Free catalog, Premium sign-in/refresh and plan, announcements and VPN connect/reconnect before the window.
- Confirm the six Compose inputs below and their existing interpolation context still match the running API. If anything drifted, repeat the read-only merge comparison before proceeding. Keep the prober running under its separate Compose file. Keep Caddy and VPN services in place. Retain the old image locally until the rollback window closes.
- Require at least 512 MiB `MemAvailable` at steady state, with no sustained swap growth, and at least 2 GiB free after counting the new archive, unpacked image, backups and the retained old image. These are operator cutover thresholds, not measured capacity limits. The November 5 snapshot had 1.04 GiB available RAM, 4.31 GiB disk free and about 44 MiB swap in use. The old API used about 398 MiB and the prober about 110 MiB. The local candidate peaked at about 306 MiB under the fixture workload, with a 768 MiB cap and 384 MiB JVM heap. Production sustained load remains unmeasured. Keep existing production limits for the first cutover. Build the image off-host and avoid running two API instances against the same database.

## 2. Package and stage after operator approval

Run on the build Mac. This stages a local archive only.

```bash
set -euo pipefail
umask 077
BACKEND=<backend-checkout>
RELEASE=phase27-20261105-c100a9be2ba1
IMAGE=spdvpn/backend:$RELEASE
EXPECTED=sha256:c100a9be2ba1530e8f65be71383294f395264ef6b8e5f880fb93c6fc691df5eb
STAGE="$(mktemp -d)"
test "$(docker --context desktop-linux image inspect --format '{{.Id}}' spdvpn/phase27:backend)" = "$EXPECTED"
docker --context desktop-linux image tag "$EXPECTED" "$IMAGE"
docker --context desktop-linux image save -o "$STAGE/backend.tar" "$IMAGE"
install -m 0600 "$BACKEND/deploy/compose.phase27-api-only.example.yaml" "$STAGE/compose.phase27-api-only.yaml"
install -m 0600 "$BACKEND/tools/phase27/sqlite_backup.py" "$STAGE/sqlite_backup.py"
(cd "$STAGE" && shasum -a 256 backend.tar compose.phase27-api-only.yaml sqlite_backup.py > SHA256SUMS)
printf '%s\n' "$STAGE"
```

Transfer the four files using the operator's existing authorized SSH alias and an operator-created private incoming directory. Set `VPS_SSH` and `VPS_INCOMING` privately. Verify the expected checksum manifest through the approved artifact channel before trusting transferred files.

```bash
scp -o StrictHostKeyChecking=yes "$STAGE"/{backend.tar,compose.phase27-api-only.yaml,sqlite_backup.py,SHA256SUMS} "$VPS_SSH:$VPS_INCOMING/"
```

On the VPS, set `VPS_INCOMING` to the same private incoming directory. Use the same operator and original project directory used for the live stack. Keep shell tracing disabled. Run the following in Bash and retain this shell for later sections. The directory-creation step refuses an existing release directory.

```bash
set -euo pipefail
set +x
umask 077
RELEASE=phase27-20261105-c100a9be2ba1
NEW_RELEASE="/opt/spdvpn/releases/$RELEASE"
export SPD_BACKEND_IMAGE="spdvpn/backend:$RELEASE"
EXPECTED=sha256:c100a9be2ba1530e8f65be71383294f395264ef6b8e5f880fb93c6fc691df5eb
OLD_IMAGE=spdvpn/backend:consolidated-20261025T073200Z
OLD_ID=sha256:7f4bf843b15107efcf7646858666fc6213ba686765fca19ab24be2106122498e
DATA=/var/lib/docker/volumes/spdvpn_spdvpn-data/_data
test -d "$VPS_INCOMING"
test ! -e "$NEW_RELEASE"
sudo install -d -m 0700 -o "$(id -u)" -g "$(id -g)" "$NEW_RELEASE"
install -m 0600 "$VPS_INCOMING"/{backend.tar,compose.phase27-api-only.yaml,sqlite_backup.py,SHA256SUMS} "$NEW_RELEASE/"
cd /opt/spdvpn/releases/premium-tun-20261022
BASE=(docker compose -p spdvpn
  -f /opt/spdvpn/releases/premium-tun-20261022/compose.yaml
  -f /opt/spdvpn/releases/premium-tun-20261022/compose.premium.yaml
  -f /opt/spdvpn/releases/premium-identity-20261024T083322Z/compose.identity.yaml
  -f /opt/spdvpn/releases/plans-purchase-20261024T125132Z/compose.purchase.yaml
  -f /opt/spdvpn/releases/admin-put-cors-20261025T055445Z/compose.admin-put.yaml
  -f /opt/spdvpn/releases/consolidated-20261025T073200Z/compose.consolidated.yaml)
NEXT=("${BASE[@]}" -f "$NEW_RELEASE/compose.phase27-api-only.yaml")

free -m
df -h / "$NEW_RELEASE"
docker stats --no-stream spdvpn-api-1 spdvpn-prober-1
test "$(docker inspect --format '{{.Image}}' spdvpn-api-1)" = "$OLD_ID"
test "$(docker image inspect --format '{{.Id}}' "$OLD_IMAGE")" = "$OLD_ID"
test "$(docker inspect --format '{{range .Mounts}}{{if eq .Destination "/app/data"}}{{.Name}}{{end}}{{end}}' spdvpn-api-1)" = spdvpn_spdvpn-data
(cd "$NEW_RELEASE" && sha256sum -c SHA256SUMS)
docker image load -i "$NEW_RELEASE/backend.tar"
test "$(docker image inspect --format '{{.Id}}' "$SPD_BACKEND_IMAGE")" = "$EXPECTED"
"${BASE[@]}" config --quiet
"${NEXT[@]}" config --quiet
"${NEXT[@]}" config --images
df -h / "$NEW_RELEASE"
```

Run the final configuration comparison privately before cutover. Its output contains booleans only. Abort if any condition is false. Do not print full Compose output.

```bash
python3 - "${NEXT[@]}" <<'PY'
import json, os, subprocess, sys
args = sys.argv[1:]
def config(command):
    result = subprocess.run(command + ["config", "--format", "json"], capture_output=True)
    if result.returncode:
        raise SystemExit("CONFIG_RENDER_FAILED")
    return json.loads(result.stdout)
base, candidate = config(args[:-2]), config(args)
api = candidate["services"]["api"]
checks = {
    "candidate_image": api.get("image") == os.environ["SPD_BACKEND_IMAGE"],
    "push_disabled": api.get("environment", {}).get("PUSH_ENABLED") == "false",
    "delivery_paused": api.get("environment", {}).get("PUSH_DELIVERY_MODE") == "PAUSED",
}
previous = base["services"]["api"]
api["image"] = previous["image"]
for key in ("PUSH_ENABLED", "PUSH_DELIVERY_MODE"):
    if key in previous["environment"]:
        api["environment"][key] = previous["environment"][key]
    else:
        api["environment"].pop(key, None)
checks["all_other_configuration_equal"] = base == candidate
print(json.dumps(checks))
if not all(checks.values()):
    raise SystemExit(1)
PY
```

## 3. Back up and verify restoration

The SQLite online backup API creates a consistent snapshot, including committed WAL data. For a common recovery point across account SQLite and announcement JSON, quiesce API writes in the approved window. Stop only the API. Keep the prober online. A short API stop can interrupt new sessions, catalog refreshes and heartbeat requests. If the backup fails, bring the original API back with `"${BASE[@]}" up --no-build --pull never --no-deps -d api`.

```bash
BACKUP="/opt/spdvpn/backups/$RELEASE-$(date -u +%Y%m%dT%H%M%SZ)"
sudo install -d -m 0700 "$BACKUP"
sudo test ! -e "$DATA/push/operations.sqlite"
"${BASE[@]}" stop api
sudo python3 "$NEW_RELEASE/sqlite_backup.py" "$DATA/premium.sqlite" "$BACKUP/premium.sqlite"
for file in panel-content.json vpngate-cache.json server-health.json; do
  if sudo test -f "$DATA/$file"; then
    sudo cp --preserve=mode,ownership,timestamps -- "$DATA/$file" "$BACKUP/$file"
  fi
done
# Restore to a different protected file and verify its integrity and schema.
sudo python3 "$NEW_RELEASE/sqlite_backup.py" "$BACKUP/premium.sqlite" "$BACKUP/premium.rehearsal.sqlite"
sudo python3 - "$BACKUP" <<'PY'
import hashlib, pathlib, sqlite3, sys
root = pathlib.Path(sys.argv[1])
def metadata(name):
    path = root / name
    with sqlite3.connect(path.as_uri() + "?mode=ro&immutable=1", uri=True) as db:
        assert db.execute("PRAGMA integrity_check").fetchone() == ("ok",)
        version = db.execute("PRAGMA user_version").fetchone()[0]
        schema = db.execute("SELECT name, sql FROM sqlite_master ORDER BY name").fetchall()
        tables = [row[0] for row in db.execute("SELECT name FROM sqlite_master WHERE type='table'")]
        counts = [db.execute('SELECT count(*) FROM "' + name.replace('"', '""') + '"').fetchone()[0] for name in tables]
    return version, schema, counts
base, restored = metadata("premium.sqlite"), metadata("premium.rehearsal.sqlite")
if base[0] != 1 or base != restored:
    raise SystemExit("RESTORE_METADATA_MISMATCH")
print("Account restore integrity, schema v1 and row counts match")
print("Account backup sha256", hashlib.sha256((root / "premium.sqlite").read_bytes()).hexdigest())
PY
```

Preserve the original six inputs, their private interpolation inputs and current Caddy configuration in protected operator custody. Do not export production account data to the build machine or attach backup files to a report. The Python helper and actual Docker restore were rehearsed with synthetic data. The production backup and restore rehearsal are operator gates.

The API-only cutover opens the existing account DB at schema **v1**. The production table/column metadata matched the candidate v1 migration, and a disposable v1 database remained v1 with account, plan, session and legacy API behavior preserved. Push disabled bypasses operations initialization, so the separate operations DB stays absent. A future enabled rollout creates or migrates the operations DB through **v2**. Back it up separately before any future operations migration. Backing up the SQLite files alone does not back up the operations encryption key.

## 4. Replace and verify the API

Run only after backup, resource, configuration and release gates pass. Keep the prober and existing Caddy routes. Use `api` only and omit `--remove-orphans`.

```bash
"${NEXT[@]}" up --no-build --pull never --no-deps -d api
test "$(docker inspect --format '{{.Image}}' spdvpn-api-1)" = "$EXPECTED"
test "$(docker inspect --format '{{range .Mounts}}{{if eq .Destination "/app/data"}}{{.Name}}{{end}}{{end}}' spdvpn-api-1)" = spdvpn_spdvpn-data
test "$(docker inspect --format '{{.State.Running}}' spdvpn-prober-1)" = true
ready=false
for attempt in {1..15}; do
  if curl -fsS --max-time 2 -o /dev/null http://127.0.0.1:8080/health/live; then ready=true; break; fi
  sleep 3
done
test "$ready" = true
for base in http://127.0.0.1:8080 https://api.spdapp.shop; do
  for path in /health/live /v1/health '/v1/app/bootstrap?platform=ANDROID_DIRECT&versionCode=1' /v1/product '/v1/servers?protocol=UDP&limit=1'; do
    code="$(curl -sS --max-time 10 -o /dev/null -w '%{http_code}' "$base$path")"
    printf '%s %s %s\n' "$base" "$path" "$code"
    test "$code" = 200
  done
done
for action in register delete; do
  url="https://api.spdapp.shop/v1/app/push-tokens/$action"
  code="$(curl -sS --max-time 10 -o /dev/null -w '%{http_code}' -H 'Content-Type: application/json' -d '{}' "$url")"
  test "$code" = 400
  code="$(curl -sS --max-time 10 -o /dev/null -w '%{http_code}' -H 'Content-Type: application/json' \
    -d '{"token":"synthetic_preflight_placeholder_only","installationId":"00000000-0000-4000-8000-000000000026","platform":"ANDROID_DIRECT","appVersionCode":1,"appVersionName":"1.0","notificationsAllowed":true}' "$url")"
  test "$code" = 503
done
sudo test ! -e "$DATA/push/operations.sqlite"
docker inspect --format 'status={{.State.Status}} oom={{.State.OOMKilled}} restarts={{.RestartCount}}' spdvpn-api-1
docker stats --no-stream spdvpn-api-1 spdvpn-prober-1
```

From the existing app and admin panel, repeat the baseline Free catalog and VPN connect/reconnect, Premium login, session refresh, displayed subscription and VPN connection, announcements and heartbeat/disconnect, and Admin Users/Plans. Keep results to status, latency and operational outcomes. Watch health, cgroup memory, restarts, disk and swap for at least 15 minutes and again during a representative traffic period. Route 400/503 results verify disabled route behavior. Production FCM delivery is a separate test.

## 5. Abort and roll back

Abort for wrong image/volume, config drift, backup or schema failure, liveness outside the bounded startup window, unexpected operations DB activity, unexpected restart/OOM, resource thresholds breached, sustained swap growth, or broken catalog, auth, subscriptions, announcements, admin or VPN smoke. Preserve protected diagnostics and suppress raw application payloads. Restore the old API with its original six inputs.

```bash
test "$(docker image inspect --format '{{.Id}}' "$OLD_IMAGE")" = "$OLD_ID"
"${BASE[@]}" config --quiet
"${BASE[@]}" up --no-build --pull never --no-deps -d api
test "$(docker inspect --format '{{.Image}}' spdvpn-api-1)" = "$OLD_ID"
test "$(docker inspect --format '{{range .Mounts}}{{if eq .Destination "/app/data"}}{{.Name}}{{end}}{{end}}' spdvpn-api-1)" = spdvpn_spdvpn-data
curl -fsS --retry 5 --retry-connrefused --retry-delay 2 --max-time 5 -o /dev/null https://api.spdapp.shop/health/live
```

Repeat the legacy API and app health checks. Keep the volume and its post-backup writes during image rollback. If data recovery is necessary, stop the API, retain the failed DB with its sidecars for controlled recovery, verify the protected backup in an isolated location and obtain operator approval for the recovery point. Restore into a fresh location or volume, verify ownership, mode, integrity and schema before switching the mount. A data restore can discard writes since the backup, so treat it as a separate incident decision. Keep Caddy, the prober and VPN services running throughout API rollback.

## 6. Separate single-device FCM validation

Only after separate approval and successful staging validation, use a matching Firebase-enabled Android build and a consented test installation. The server configuration names are `PUSH_ENABLED`, `PUSH_DELIVERY_MODE`, `PUSH_DATABASE_PATH`, `PUSH_STORAGE_KEY`, `FIREBASE_PROJECT_ID`, `GOOGLE_APPLICATION_CREDENTIALS` and `PUSH_TRUSTED_PROXY_PEERS`. The Compose secret-mount example also uses `GOOGLE_APPLICATION_CREDENTIALS_FILE` as a host input. Optional GA4 reporting uses `GA4_PROPERTY_ID`, `GA4_STREAM_ID` and `GA4_TIME_ZONE`. Keep all credential values in operator custody. Use the integrated account records for targeting.

Before enabling push, verify actual proxy peers and configure Caddy to overwrite the dedicated client-address header for those peers. Review legacy CF/XFF handling, restrict internal routes at the proxy as appropriate, verify request limits at the real edge and protect the operations DB/key. Anonymous credentials prove possession of a server-issued installation identity. They do not attest app integrity, device uniqueness or ownership of a submitted FCM token. Review automated enrollment and first-claim abuse separately.

Use `TEST_ONLY`, one protected test alias and an operational draft. Enroll with consent and confirm registration persists. After separate send authorization, use the dashboard Test send action and capture sanitized provider acceptance and actual device receipt independently in foreground and background. Revoke consent, verify the alias loses eligibility and inspect queued-job handling. Disable the test configuration afterward. No Firebase configuration or sends were executed during Phase 2.7.

## Local reproduction

From the backend checkout with Docker Desktop and Java 17, build and start the isolated fixture. Use Bash. Its network and test data are disposable. If this project already exists from a prior run, remove its disposable volumes with the cleanup command below before starting.

```bash
docker --context desktop-linux build --pull=false --platform linux/amd64 -t spdvpn/phase27:backend .
bash tools/phase27/build_qa_helper.sh
qa=(docker --context desktop-linux compose -p spdvpn-phase27-qa -f tools/phase27/compose.local.yaml)
"${qa[@]}" config --quiet
"${qa[@]}" up -d --no-build api fixture ingress
for attempt in {1..30}; do
  if curl -fsS --max-time 2 -o /dev/null http://127.0.0.1:18087/health/live; then break; fi
  sleep 2
done
curl -fsS --max-time 2 -o /dev/null http://127.0.0.1:18087/health/live
# Fixed synthetic fixture password only. Never use this command with a real password.
printf '%s\n' 'local-only-validation-password' | "${qa[@]}" exec -T api \
  java -cp /app/app.jar app.spdvpn.backend.premium.BootstrapAdminKt local-qa --password-stdin
python3 tools/phase27/validate_local.py
# After recording local results, remove only this disposable project and its volumes.
"${qa[@]}" down --volumes --remove-orphans
```

The validation driver recreates its own API with the TEST_ONLY and restore overlays. Its evidence target is the backend checkout's `build/phase27-evidence` directory. See the main workspace report for test evidence and production audit observations.
