# SPD announcement rollout and rollback

Use the exact running production API and Compose configuration as the baseline. The
November 10 preflight identified `spdvpn/backend:phase28-api-only-20261107`,
image ID `sha256:c100a9be2ba1530e8f65be71383294f395264ef6b8e5f880fb93c6fc691df5eb`.
Recheck the running image at the maintenance window.

## Before cutover

1. Obtain explicit approval after the release evidence is reviewed. Stage and
   verify the Linux/amd64 candidate digest. Render the real Compose stack before
   and after changing only the API image. Compare all environment values and
   mounts privately. Preserve the existing Firebase secret mount, push mode,
   storage key, operations database, network, volume and Caddy configuration.
   The Phase 2.7 push-paused overlay does not match the active production stack.
2. Back up `premium.sqlite`, `push/operations.sqlite` and `panel-content.json`
   to protected storage. Use SQLite's backup API for both databases. Confirm
   backup integrity and rehearse startup against separate copies with outbound
   network blocked and a synthetic FCM provider or delivery paused in staging.
3. In the approved window, replace only the API container with the verified
   image. The startup migration adds announcement tables to `premium.sqlite`.
   It does not run an operations schema upgrade or rewrite existing push jobs.
4. Verify active announcement count, admin history and deletion, Premium
   authentication and Free catalog. Check registration and job counts against
   the baseline and use an approved, consented device for registration,
   revocation and one targeted FCM delivery. Confirm accepted jobs have not
   been replayed.

## Roll back to the original image

The original API uses the same JSON `enabled` flag for both bootstrap visibility
and linked push eligibility. It cannot represent an announcement that is
superseded for bootstrap but still eligible for an unfinished push. An
image-only rollback can also show stale or deleted JSON messages.

1. Freeze new announcement changes, push enqueue and operator retries. For
   a planned rollback, let queued work finish. If it cannot finish safely, use a
   forward fix or a tested fallback that understands the two announcement
   states. Keep the durable push queue intact.
2. In the approved rollback window, stop only the API and take fresh protected
   snapshots of both SQLite databases and the current panel JSON. Use **copies**
   as inputs to the export helper.

   ```sh
   python3 tools/phase27/export_announcement_rollback.py \
     /protected/snapshot/premium.sqlite \
     /protected/snapshot/operations.sqlite \
     /protected/snapshot/panel-content.json \
     /protected/rollback/panel-content.json
   ```

   The helper refuses an existing output path or a queue with unpublished bulk
   jobs or unfinished targets. It preserves the latest unrelated panel settings,
   exports nondeleted announcement history and sets `enabled` from the SQL
   slot. It does not write to the snapshots. Preserve the pre-export files.
3. Validate the export against an isolated instance of the pinned original
   image, with push delivery paused in that rehearsal. Verify bootstrap serves
   the same announcement ID or empty array as the candidate. At rollback, put
   the verified JSON in the original panel path atomically, with appropriate
   ownership and permissions. Restart only the API on the pinned original image
   and its original runtime settings.
4. Keep the current SQLite databases and volume. Never restore an older
   operations snapshot over the live queue as part of image rollback. Its job
   states, registrations and installation records include writes since backup.
   Keep push retries for superseded messages on hold while running the legacy
   build. A new publication on the legacy image follows its original
   multi-announcement behavior. Reconcile any legacy changes with SQLite
   before rolling forward because the import runs once.

## Final preflight commands

These commands are for an approved cutover or rollback. The preflight ran only
read-only production checks and isolated rehearsals. Keep a shell open on the
VPS during the approved window. Use Bash and a protected release directory
owned by the deployment operator.

### Stage the exact candidate

Run the following from the backend checkout on the workstation after approval.

```bash
set -euo pipefail
umask 077
id=sha256:11a4b6beed8605ef1cda99e507e6e1840cf8c65122bfbff057c6c25301a38e89
tag=spdvpn/backend:announcement-decouple-approved
stage=$(mktemp -d)
test "$(docker --context desktop-linux image inspect -f '{{.Id}}' "$id")" = "$id"
docker --context desktop-linux image tag "$id" "$tag"
docker --context desktop-linux image save -o "$stage/api.tar" "$tag"
cp tools/phase27/{sqlite_backup,export_announcement_rollback}.py "$stage/"
(cd "$stage" && shasum -a 256 api.tar sqlite_backup.py export_announcement_rollback.py > SHA256SUMS)
ssh -o StrictHostKeyChecking=yes spdvpn \
  'umask 077; mkdir -m 0700 /home/deploy/spdvpn-announcement-release'
scp -o StrictHostKeyChecking=yes "$stage/"{api.tar,sqlite_backup.py,export_announcement_rollback.py,SHA256SUMS} \
  spdvpn:/home/deploy/spdvpn-announcement-release/
```

On the VPS, verify the checksums against the approved workstation manifest,
then verify the loaded image ID and the existing rollback image.

```bash
set -euo pipefail
umask 077
release=/home/deploy/spdvpn-announcement-release
old_tag=spdvpn/backend:phase28-api-only-20261107
old_id=sha256:c100a9be2ba1530e8f65be71383294f395264ef6b8e5f880fb93c6fc691df5eb
new_tag=spdvpn/backend:announcement-decouple-approved
new_id=sha256:11a4b6beed8605ef1cda99e507e6e1840cf8c65122bfbff057c6c25301a38e89
(cd "$release" && sha256sum -c SHA256SUMS)
test "$(docker inspect -f '{{.Image}}' spdvpn-api-1)" = "$old_id"
test "$(docker image inspect -f '{{.Id}}' "$old_tag")" = "$old_id"
docker load -i "$release/api.tar"
test "$(docker image inspect -f '{{.Id}}' "$new_tag")" = "$new_id"
test "$(docker image inspect -f '{{.Os}}/{{.Architecture}}' "$new_tag")" = linux/amd64

project_dir=$(docker inspect -f '{{index .Config.Labels "com.docker.compose.project.working_dir"}}' spdvpn-api-1)
project=$(docker inspect -f '{{index .Config.Labels "com.docker.compose.project"}}' spdvpn-api-1)
IFS=, read -r -a files <<< "$(docker inspect -f '{{index .Config.Labels "com.docker.compose.project.config_files"}}' spdvpn-api-1)"
test "$project" = spdvpn
test "$project_dir" = /opt/spdvpn/releases/premium-tun-20261022
test "${#files[@]}" -eq 8
cd "$project_dir"
base=(docker compose --project-directory "$project_dir" -p "$project")
for f in "${files[@]}"; do base+=(-f "$f"); done
overlay="$release/compose.announcement-image.yaml"
( set -o noclobber; printf 'services:\n  api:\n    image: %s\n' "$new_tag" > "$overlay" )
next=("${base[@]}" -f "$overlay")

# Compare rendered config and the live environment in memory. Print only a result.
python3 - "$old_tag" "$new_tag" "$overlay" "${base[@]}" <<'PY'
import json, subprocess, sys
old, new, overlay, *compose = sys.argv[1:]
def read(*args):
    return json.loads(subprocess.check_output(args, stderr=subprocess.PIPE))
running = read("docker", "inspect", "spdvpn-api-1")[0]
old_image, new_image = read("docker", "image", "inspect", old, new)
assert old_image["Config"] == new_image["Config"]
assert new_image["RootFS"]["Layers"][:-1] == old_image["RootFS"]["Layers"]
original = read(*compose, "config", "--format", "json")
proposed = read(*compose, "-f", overlay, "config", "--format", "json")
api = original["services"]["api"]
assert api["image"] == old and proposed["services"]["api"]["image"] == new
proposed["services"]["api"]["image"] = old
assert proposed == original
actual = dict(e.split("=", 1) for e in running["Config"]["Env"])
defaults = dict(e.split("=", 1) for e in old_image["Config"]["Env"])
assert (defaults | {k: str(v) for k, v in api["environment"].items() if v is not None}) == actual
assert (actual["PUSH_ENABLED"], actual["PUSH_DELIVERY_MODE"]) == ("true", "ALL")
assert any(m["Destination"] == actual["GOOGLE_APPLICATION_CREDENTIALS"] and not m["RW"]
           for m in running["Mounts"] if m["Type"] == "bind")
assert any(m.get("Name") == "spdvpn_spdvpn-data" and m["Destination"] == "/app/data"
           for m in running["Mounts"])
print("PASS: runtime and live environment match; the Compose model changes only the API image")
PY
sudo -v
data=$(docker volume inspect -f '{{.Mountpoint}}' spdvpn_spdvpn-data)
test "$(docker inspect -f '{{range .Mounts}}{{if eq .Destination "/app/data"}}{{.Source}}{{end}}{{end}}' spdvpn-api-1)" = "$data"
test "$(sha256sum /etc/caddy/Caddyfile | cut -d' ' -f1)" = d2cc56ab73ef9ea52eadc8e57a8581dd1f4ba79dafa50042e4c269152cd7858d

snapshot() {
  sudo install -d -m 0700 "$1"
  sudo python3 "$release/sqlite_backup.py" "$data/premium.sqlite" "$1/premium.sqlite"
  sudo python3 "$release/sqlite_backup.py" "$data/push/operations.sqlite" "$1/operations.sqlite"
  sudo install -m 0600 "$data/panel-content.json" "$1/panel-content.json"
}
pre_cutover="$release/pre-cutover-$(date -u +%Y%m%dT%H%M%SZ)"
snapshot "$pre_cutover"
```

### Cut over and check health

Keep the original project directory and shell variables. After the backup
gate passes and approval is recorded, run only the API replacement.

```bash
"${next[@]}" up -d --no-build --pull never --no-deps --wait --wait-timeout 90 api
test "$(docker inspect -f '{{.Image}}' spdvpn-api-1)" = "$new_id"
test "$(docker inspect -f '{{range .Mounts}}{{if eq .Destination "/app/data"}}{{.Name}}{{end}}{{end}}' spdvpn-api-1)" = spdvpn_spdvpn-data
test "$(docker inspect -f '{{range .Config.Env}}{{if eq . "PUSH_ENABLED=true"}}{{println .}}{{end}}{{if eq . "PUSH_DELIVERY_MODE=ALL"}}{{println .}}{{end}}{{end}}' spdvpn-api-1 | grep -cE '^PUSH_(ENABLED=true|DELIVERY_MODE=ALL)$')" -eq 2
test "$(docker inspect -f '{{.State.Running}}' spdvpn-prober-1)" = true
test "$(sha256sum /etc/caddy/Caddyfile | cut -d' ' -f1)" = d2cc56ab73ef9ea52eadc8e57a8581dd1f4ba79dafa50042e4c269152cd7858d

health() {
  for url in http://127.0.0.1:8080 https://api.spdapp.shop; do
    for path in /health/live /v1/health /v1/product '/v1/servers?protocol=UDP&limit=1'; do
      curl -fsS --retry 4 --retry-connrefused --max-time 10 -o /dev/null "$url$path"
    done
    curl -fsS --max-time 10 "$url/v1/app/bootstrap?platform=ANDROID_DIRECT&versionCode=1" |
      python3 -c 'import json,sys; d=json.load(sys.stdin); assert d["success"] and len(d["data"]["announcements"])<=1'
    test "$(curl -sS --max-time 10 -o /dev/null -w '%{http_code}' "$url/admin/api/announcements?limit=1")" = 401
  done
}
health
```

Use an authorized account to check Premium sign-in and admin message history.
Check registration and queue aggregates against the pre-cutover baseline.
A live FCM check requires a consented test installation in the approved test
environment. Confirm provider acceptance and device receipt separately, and
verify registration and revocation using only that installation.

### Guarded rollback commands

Freeze admin announcement writes, push enqueue, and operator retries first.
Take an online snapshot and use the exporter as a preliminary gate before
stopping the candidate. The worker can drain queued jobs while the candidate is
healthy. Recheck on a fresh snapshot after stopping it to close the race.

```bash
prepare_legacy_panel() {
  sudo python3 "$release/export_announcement_rollback.py" \
    "$1/premium.sqlite" "$1/operations.sqlite" "$1/panel-content.json" "$1/panel-content.legacy.json"
}

precheck="$release/rollback-precheck-$(date -u +%Y%m%dT%H%M%SZ)"
snapshot "$precheck"
prepare_legacy_panel "$precheck"
# Proceed only after the precheck passes and rollback is authorized.
"${next[@]}" stop api
rollback="$release/rollback-final-$(date -u +%Y%m%dT%H%M%SZ)"
snapshot "$rollback"
prepare_legacy_panel "$rollback"
# Proceed only after the final export passes.
test "$(docker image inspect -f '{{.Id}}' "$old_tag")" = "$old_id"
sudo test ! -e "$data/.panel-content.rollback"
sudo test ! -L "$data/.panel-content.rollback"
sudo cp -- "$rollback/panel-content.legacy.json" "$data/.panel-content.rollback"
sudo chown --reference="$data/panel-content.json" "$data/.panel-content.rollback"
sudo chmod --reference="$data/panel-content.json" "$data/.panel-content.rollback"
sudo mv -T -- "$data/.panel-content.rollback" "$data/panel-content.json"
"${base[@]}" up -d --no-build --pull never --no-deps --wait --wait-timeout 90 api
test "$(docker inspect -f '{{.Image}}' spdvpn-api-1)" = "$old_id"
health
```

If either export reports `ROLLBACK_BLOCKED_UNFINISHED_PUSH_WORK`, leave the
panel file and both SQLite databases in place. If the candidate was stopped and
can safely resume, bring it back with
`"${next[@]}" up -d --no-build --pull never --no-deps --wait --wait-timeout 90 api`.
If it cannot resume, keep the queue on disk and bring up only a tested fix that
retains the split between announcement visibility and push eligibility. The
legacy image is unsafe in that situation. Delivery can be delayed, and the
worker's existing seven-day job expiry still applies. Never mark jobs complete,
clear targets, or restore an older operations database to get past the guard.


If startup failed before the announcement migration committed, stop the
candidate and take the final snapshot before deciding. An image-only rollback
is safe in this specific case if the snapshot contains neither announcement
table and the panel JSON still matches the pre-cutover snapshot. The candidate
starts the push worker only after that migration commits. With the same
`rollback`, `pre_cutover`, and `base` variables, the verification and rollback
commands follow.

```bash
sudo python3 - "$rollback/premium.sqlite" <<'PYCODE'
import sqlite3, sys
from pathlib import Path
with sqlite3.connect(Path(sys.argv[1]).as_uri() + "?mode=ro", uri=True) as db:
    assert db.execute("SELECT count(*) FROM sqlite_master WHERE name IN "
                      "('panel_announcements','panel_announcement_state')").fetchone() == (0,)
PYCODE
sudo cmp -s "$rollback/panel-content.json" "$pre_cutover/panel-content.json"
test "$(docker image inspect -f '{{.Id}}' "$old_tag")" = "$old_id"
"${base[@]}" up -d --no-build --pull never --no-deps --wait --wait-timeout 90 api
test "$(docker inspect -f '{{.Image}}' spdvpn-api-1)" = "$old_id"
# This legacy path retains the pre-cutover announcement behavior.
for url in http://127.0.0.1:8080 https://api.spdapp.shop; do
  for path in /health/live /v1/health /v1/product '/v1/servers?protocol=UDP&limit=1' '/v1/app/bootstrap?platform=ANDROID_DIRECT&versionCode=1'; do
    curl -fsS --retry 4 --retry-connrefused --max-time 10 -o /dev/null "$url$path"
  done
done
```
