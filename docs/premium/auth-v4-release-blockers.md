# Authentication v4 release blocker sign-off

**NO-GO.** Production backup authorization and verification remain open. ADB detected no device, so physical Android sign-off remains open. The successful digest-pinned staging rehearsal was carried forward. First Login Wins stays disabled.

## Production backup and restore

The deploy SSH account can inspect container metadata. It cannot directly read `premium.sqlite`, `push/operations.sqlite` or `panel-content.json` under the protected volume. On recheck, `sudo -n -l` reported that a password is required. No credentials were requested, collected or stored. The operator must use their own privileged terminal within a separately authorized window.

| Operation | Required authority |
| --- | --- |
| Inspect the API image and mount metadata | Existing read-only deployment access |
| Traverse the live data volume and read both databases, any WAL/SHM sidecars and protected companion files | Operator with the needed filesystem privileges. The documented host-volume path uses sudo. |
| Quiesce all relevant writers for a shared recovery point across the two SQLite files and companion files | Separate production operations authorization. This procedure does not stop or restart services. |
| Create a private backup directory, run the reviewed snapshot helper, copy protected companion files, set ownership and verify the manifest | Operator with write access to protected backup storage. Use sudo for root-owned destinations and files. |
| Restore to an isolated writable verification tree owned by the verifier | Operator approval to handle the snapshot contents, plus only the permissions needed to read the original backup and write the isolated tree. No production mount in verification. |

Local proof on synthetic inputs passed for both databases. A committed row visible only in WAL was present in the restore. An uncommitted row was absent. Both restores passed SQLite integrity checks and used mode 0600. This checks the backup mechanism without copying production rows.

### Operator verification procedure

1. Confirm the host and current API identity through the [production readiness runbook](auth-v4-production-readiness.md). Resolve `DATA` from the verified running API's `/app/data` mount. Confirm both databases, companion files, and any SQLite sidecars belong to the expected volume. Review the helper checksum and install a reviewed copy at a root-owned, non-user-writable path before invoking it under sudo. The existing shared parents are not suitable for executing unreviewed privileged scripts.
2. Confirm protected backup and scratch-root ownership, mode, available space and retention. Keep production data within the approved protected environment. The examples use root-owned `BACKUP_ROOT` and `VERIFY_ROOT`; set those and `HELPER` to approved absolute paths. Obtain explicit production approval for a shared recovery point before quiescing writers. With active writers, SQLite's backup API yields a consistent snapshot of each database independently. It does not establish one common point across the two databases and JSON files.
3. From the operator's terminal, run the following only once authority and a common recovery point are established. Sudo uses the operator's normal prompt. Stop if a required file is missing or any command fails. Preserve failed outputs for protected inspection.

```bash
set -euo pipefail
set +x
umask 077
: "${DATA:?Verified live data mount}" "${BACKUP_ROOT:?Approved root-owned vault}" \
  "${VERIFY_ROOT:?Separate root-owned scratch root}" "${HELPER:?Reviewed root-owned backup helper}"
sudo test -r "$DATA/premium.sqlite"
sudo test -r "$DATA/push/operations.sqlite"
sudo test -r "$DATA/panel-content.json"
BACKUP="$(sudo mktemp -d "$BACKUP_ROOT/auth-v4.XXXXXXXX")"
VERIFY="$(sudo mktemp -d "$VERIFY_ROOT/auth-v4-restore.XXXXXXXX")"
sudo chmod 0700 "$BACKUP" "$VERIFY"
sudo python3 "$HELPER" "$DATA/premium.sqlite" "$BACKUP/premium.sqlite"
sudo python3 "$HELPER" "$DATA/push/operations.sqlite" "$BACKUP/operations.sqlite"
sudo install -m 0600 "$DATA/panel-content.json" "$BACKUP/panel-content.json"
for leaf in vpngate-cache.json server-health.json; do
  if sudo test -f "$DATA/$leaf"; then
    sudo install -m 0600 "$DATA/$leaf" "$BACKUP/$leaf"
  fi
done
sudo sh -c 'umask 077; cd "$1"; sha256sum -- *.sqlite *.json > SHA256SUMS; sha256sum -c SHA256SUMS' verify "$BACKUP"
# Copy into the new isolated tree. Never point the verifier at the live mount.
sudo cp -p "$BACKUP/premium.sqlite" "$BACKUP/operations.sqlite" "$BACKUP/panel-content.json" "$VERIFY/"
sudo python3 - "$VERIFY" <<'PY_VERIFY'
import json, sqlite3, sys
from pathlib import Path
p = Path(sys.argv[1])
for basename in ("premium.sqlite", "operations.sqlite"):
    with sqlite3.connect((p / basename).as_uri() + "?mode=ro", uri=True) as db:
        db.execute("PRAGMA query_only=ON")
        if db.execute("PRAGMA integrity_check").fetchall() != [("ok",)]:
            raise SystemExit(basename + " failed integrity check")
        if db.execute("PRAGMA foreign_key_check").fetchone() is not None:
            raise SystemExit(basename + " failed foreign-key verification")
        if basename == "premium.sqlite":
            assert db.execute("PRAGMA user_version").fetchone() == (1,)
        else:
            assert db.execute("SELECT max(version) FROM schema_migrations").fetchone() == (2,)
    print(basename, "isolated restore verified")
with (p / "panel-content.json").open() as document:
    json.load(document)
print("panel JSON verified")
PY_VERIFY
```

Record only snapshot timestamps, file modes/ownership, checksums, schema versions, integrity results and sign-off. Do not print account rows or secrets. If a rehearsal starts a service against a backup copy, use a fresh isolated verification copy, block outbound access, disable provider credentials and ensure push cannot dispatch. Do not restore a backup over the live volume. Keep a separate post-migration v4 recovery point at cutover. The old v1 production image cannot be a routine rollback target after migration.

**Production backup prerequisite · OPEN.** No production snapshot or restore was performed. Operator authorization, cross-file consistency verification, and isolated restore evidence are still required.

## Physical Android sign-off

ADB reported no devices. No APK was installed and no device data or settings were modified. A dedicated debug-signed QA APK uses package `io.spdvpn.android.authqa`, a separate app label and data sandbox. Its SPD API, account and panel URLs all point to loopback port 18086. Firebase is disabled for this variant. Physical compatibility still requires an authorized arm64 device and the corresponding staging transport.

The default arm64 APK built and its debug signature, package ID, app label and URL configuration were verified. Its SHA-256 is `4f30557f3ccb17cde370d7e633b7e800a9dcd866f64bb565e63c12c8be498079`. The QA build rejects the production domain. To run the loopback test after a device is attached and approved, start the disposable Ktor fixture with `./gradlew runPhase26Fixture --offline` in the backend checkout. In the Android checkout run:

```bash
./gradlew :androidApp:assembleAuthQa --offline -Pspdvpn.firebaseDisabled=true
APK=androidApp/build/outputs/apk/authQa/androidApp-authQa.apk
test "$(apkanalyzer manifest application-id "$APK")" = io.spdvpn.android.authqa
adb devices -l
: "${QA_SERIAL:?Set the specifically approved physical device serial}"
adb -s "$QA_SERIAL" reverse tcp:18086 tcp:18086
adb -s "$QA_SERIAL" install "$APK"
```

If the QA package is already present, verify that it belongs to this test before choosing whether to replace it. Do not uninstall or clear the installed production app. First sign in to a synthetic account. USB reverse supports controlled refresh fault injection but does not prove traffic took the handset's Wi-Fi or cellular route. For physical network switching or live test VPN traffic, build the same QA package with `-Pspdvpn.authQaBaseUrl=https://<approved-staging-host>/`, use the authorized staging service and a synthetic account, and leave the production VPN disconnected during the test with the operator's agreement. Loopback and external staging use distinct encrypted session records.

| Scenario | Evidence required | Status |
| --- | --- | --- |
| Airplane mode with failed refresh | No sign-in prompt or credential clearing. On restoration, the pending operation recovers and account remains authorized. Inject a broken response separately if USB reverse remains reachable in airplane mode. | Not run |
| Wi-Fi/mobile switching | Begin refresh before each switch and verify the actual route, account stays authorized, and one installation remains registered. | Not run |
| Process death and session restoration | Drop response after upstream commit, force-stop only `io.spdvpn.android.authqa`, restart it and verify replay and private account status without password entry. | Not run |
| VPN disconnect/reconnect | Confirm failed reconnect leaves account authorized; with an authorized isolated Xray endpoint, verify actual tunnel recovery. | Not run |
| Legacy Android compatibility | Test supported released clients in an isolated device/profile using a synthetic staging account. Existing production app and data remain untouched. | Physical test not run. HTTP contract passed in staging. |

Collect only QA process logs filtered to approved account HTTP status and VPN lifecycle tags and a manual timestamped result record. Capture each new PID after force-stop and restart:

```bash
QA_PID="$(adb -s "$QA_SERIAL" shell pidof -s io.spdvpn.android.authqa | tr -d '\r')"
test -n "$QA_PID"
adb -s "$QA_SERIAL" logcat --pid="$QA_PID" -v brief -d SpdAccount:D SpdPremium:I '*:S'
```

Exclude log lines containing request bodies, tokens, installation credentials, raw profiles, subscriber information or production endpoints. Do not use a full-device bugreport or export app data to prove persistence. Successful authenticated calls after recovery provide evidence without reading stored credentials.

## Decision checklist

- [ ] Privileged operator verifies the authorized production snapshot and isolated restore.
- [ ] Physical Android test matrix completed on supported builds. QA APK packaging alone is insufficient.
- [x] Candidate verified in staging at `spdvpn/backend@sha256:1202de7186fd91e379cabdd5df7a7978bdb7c51dc1a420dbd6e721ef4d3eb63f`.
- [x] Fallback verified in staging at `spdvpn/backend@sha256:ef60a4a5b3d8173a4ea3a6b2a7c3ebe7d3d02fc0463cb3a3501aeefc3246bede`. Use current v4 databases and verify outstanding replay after rollback.
- [x] Legacy login and refresh wire compatibility and recovery of a committed, lost rotation passed in isolated staging. Physical compatibility remains open.
- [x] First Login Wins stays off. No activation performed.
- [ ] Product and operations explicitly acknowledge the data-plane limitation before rollout. SPD token revocation blocks SPD access. Cached Xray credentials can continue connecting directly until the VPN layer rejects them.

No production service was deployed, stopped, restarted or modified. No production database was backed up, exported or restored.
