"""Run the disposable, local-only authentication staging acceptance drill."""
import base64
from contextlib import closing
import json
import os
from pathlib import Path
import secrets
import sqlite3
import subprocess
import tempfile
import time

from rehearse import JAR, MIGRATIONS, ROOT, snapshot

REPO = "spdvpn/backend@sha256:"
PREVIOUS = REPO + "11a4b6beed8605ef1cda99e507e6e1840cf8c65122bfbff057c6c25301a38e89"
CANDIDATE = REPO + "1202de7186fd91e379cabdd5df7a7978bdb7c51dc1a420dbd6e721ef4d3eb63f"
FALLBACK = REPO + "ef60a4a5b3d8173a4ea3a6b2a7c3ebe7d3d02fc0463cb3a3501aeefc3246bede"
ORIGIN = "http://127.0.0.1:8081"
QA_PASSWORD = "synthetic-staging-account-only"


def run(args, env=None, data=None, timeout=60):
    result = subprocess.run(args, env=env, input=data, capture_output=True, timeout=timeout)
    if result.returncode:
        raise RuntimeError(f"Local command failed ({result.returncode}): {args[0:2]}: {result.stderr.decode().strip()}")
    return result.stdout


class Stage:
    def __init__(self, work):
        self.work = work
        self.name = "spd-auth-stage-" + secrets.token_hex(5)
        self.volume = self.name + "_stage-data"
        self.helper = work / "qa.jar"
        self.env = {key: os.environ[key] for key in ("PATH", "HOME", "JAVA_HOME") if key in os.environ}
        self.env.update(SPD_STAGE_IMAGE=CANDIDATE, SPD_STAGE_FIXTURE_IMAGE=CANDIDATE,
                        SPD_STAGE_HELPER=str(self.helper),
                        SPD_STAGE_PUSH_KEY=base64.b64encode(secrets.token_bytes(32)).decode(),
                        SPD_STAGE_PROBER_KEY=secrets.token_urlsafe(32))
        self.cmd = ["docker", "--context", "desktop-linux", "compose", "--env-file", "/dev/null",
                    "-p", self.name, "-f", str(ROOT / "tools/auth-rollout/compose.staging.yaml")]

    def compose(self, *args):
        return run(self.cmd + list(args), self.env, timeout=90)

    def initialize(self):
        for ref in [PREVIOUS, CANDIDATE, FALLBACK]:
            found = run(["docker", "--context", "desktop-linux", "image", "inspect", "--format",
                         "{{.Id}} {{.Os}}/{{.Architecture}}", ref]).decode().strip()
            assert found == ref.split("@")[1] + " linux/amd64", found
        run(["bash", str(ROOT / "tools/phase27/build_qa_helper.sh")],
            dict(self.env, SPD_QA_HELPER_IMAGE=CANDIDATE, SPD_QA_HELPER_OUTPUT=str(self.helper)))
        # Generate a synthetic admin using the compiled v4 CLI, then create a real v1-shaped DB.
        seed = self.work / "admin-seed.sqlite"
        run(["java", "-cp", str(JAR), "app.spdvpn.backend.premium.BootstrapAdminKt", "stage-admin", "--password-stdin"],
            dict(self.env, SPD_DATABASE_PATH=str(seed)), (QA_PASSWORD + "\n").encode())
        with closing(sqlite3.connect(seed)) as db:
            admin = db.execute("SELECT * FROM administrators").fetchone()
        initial = self.work / "premium.sqlite"
        with closing(sqlite3.connect(initial)) as db:
            db.execute("PRAGMA journal_mode=WAL")
            db.execute("PRAGMA wal_autocheckpoint=0")
            for name in ("001_premium.sql", "002_panel_announcements.sql"):
                db.executescript((MIGRATIONS / name).read_text())
            db.execute("INSERT INTO administrators VALUES (?,?,?,?)", admin)
            db.execute("INSERT INTO installation VALUES ('synthetic-stage-installation')")
            db.execute("INSERT INTO plans VALUES (?,?)",
                       ("MONTH_1", '{"id":"MONTH_1","title":"Monthly","durationDays":30,"quotaBytes":10485760}'))
            db.execute("""INSERT INTO accounts(id,username,password_hash,plan_id,created_at,pg_username,marker)
                        VALUES ('synthetic-legacy','stage-legacy',?,'MONTH_1',0,'stage_legacy','stage_legacy')""", (admin[2],))
            db.execute("PRAGMA user_version=1")
            db.commit()
            assert Path(str(initial) + "-wal").stat().st_size > 0
            snapshot(initial, self.work / "v1.sqlite", 1)
        operations = self.work / "operations.sqlite"
        with closing(sqlite3.connect(operations)) as db:
            db.execute("CREATE TABLE schema_migrations(version INTEGER PRIMARY KEY, applied_at INTEGER NOT NULL)")
            for version, name in enumerate(("001_push_operations.sql", "002_server_installations.sql"), 1):
                db.executescript((MIGRATIONS / name).read_text())
                db.execute("INSERT INTO schema_migrations VALUES (?,0)", (version,))
            db.commit()
        snapshot(operations, self.work / "v2.sqlite", 0)
        # Assert the rendered contract before any container is started.
        config = json.loads(self.compose("config", "--format", "json"))
        api = config["services"]["api"]
        assert api["image"] == CANDIDATE and api["network_mode"] == "none"
        assert api["environment"]["PUSH_ENABLED"] == "true" and api["environment"]["PUSH_DELIVERY_MODE"] == "PAUSED"
        assert api["environment"]["SPD_ENFORCE_LOGIN_DEVICE_LIMITS"] == "false"
        assert not any(api.get(key) for key in ("ports", "secrets"))
        assert not any(key in api["environment"] for key in ("FIREBASE_PROJECT_ID", "GOOGLE_APPLICATION_CREDENTIALS"))
        assert config["services"]["fixture"]["network_mode"] == "service:api"
        self.compose("create", "api")
        for local, destination in (("v1.sqlite", "/app/data/premium.sqlite"), ("v2.sqlite", "/app/data/push/operations.sqlite")):
            self.volume_task(["sh", "-ec", 'umask 077; mkdir -p /app/data/push; cat > "$1"; chown -R 999:999 /app/data',
                              "seed", destination], (self.work / local).read_bytes())

    def volume_task(self, args, data=None, uid="0"):
        return run(["docker", "--context", "desktop-linux", "run", "--rm", "-i", "--platform", "linux/amd64",
                    "--pull", "never", "--network", "none", "--user", uid,
                    "--mount", f"type=volume,src={self.volume},dst=/app/data",
                    "--mount", f"type=bind,src={self.helper},dst=/qa.jar,readonly",
                    "--entrypoint", args[0], CANDIDATE, *args[1:]], data=data)

    def backup(self, name, account_version):
        for file, expected in (("premium.sqlite", account_version), ("push/operations.sqlite", 0)):
            dest = "/app/data/" + name + "-" + Path(file).name
            result = self.volume_task(["java", "-cp", "/app/app.jar:/qa.jar", "spd.qa.SQLiteSnapshot",
                                       "/app/data/" + file, dest], uid="999:999")
            metadata = json.loads(result)
            assert metadata["integrityOk"] and metadata["userVersion"] == expected, (file, metadata)
            if file.startswith("push/"):
                assert metadata["operationsSchema"] == 2 and metadata["aggregateCounts"]["jobs"] == 0
            exported = self.volume_task(["cat", dest])
            local = self.work / Path(dest).name
            local.write_bytes(exported)
            local.chmod(0o600)
            assert exported.startswith(b"SQLite format 3\x00") and len(exported) == metadata["bytes"]
            # Open the standalone scratch copy writable to reconstruct WAL bookkeeping if needed.
            with closing(sqlite3.connect(local)) as restored:
                assert restored.execute("PRAGMA integrity_check").fetchone() == ("ok",)
                assert restored.execute("PRAGMA user_version").fetchone() == (expected,)
                if file.startswith("push/"):
                    assert restored.execute("SELECT max(version) FROM schema_migrations").fetchone() == (2,)
                    assert restored.execute("SELECT COUNT(*) FROM send_attempts").fetchone() == (0,)

    def up(self, image):
        self.env["SPD_STAGE_IMAGE"] = image
        self.compose("up", "-d", "--pull", "never", "--force-recreate", "api", "fixture")
        ids = [self.compose("ps", "-q", service).decode().strip() for service in ("api", "fixture")]
        inspect = json.loads(run(["docker", "--context", "desktop-linux", "inspect", *ids]))
        assert inspect[0]["Image"] == image.split("@")[1]
        assert inspect[0]["HostConfig"]["NetworkMode"] == "none"
        assert inspect[1]["HostConfig"]["NetworkMode"] == "container:" + inspect[0]["Id"]
        for _ in range(35):
            try:
                self.http("/health/live")
                return
            except (RuntimeError, AssertionError):
                time.sleep(1)
        raise RuntimeError("Isolated API and proxy did not become ready")

    def http(self, path, body=None, *, status=200, method=None, access=None, admin=None, csrf=True, key=None, drop=False, headers=None):
        args = ["exec", "-T", "api", "curl", "-sS", "--max-time", "8", "-i",
                "-X", method or ("GET" if body is None else "POST"), ORIGIN + path]
        pending = {} if headers is None else headers.copy()
        if access:
            pending["Authorization"] = "Bearer " + access
        if admin:
            pending.update(Origin=ORIGIN, Cookie=admin[0])
            if csrf:
                pending["X-CSRF-Token"] = admin[1]
        if key:
            pending["Idempotency-Key"] = key
        if body is not None:
            pending["Content-Type"] = "application/json"
            args.extend(["--data-binary", "@-"])
        for name, value in pending.items():
            args.extend(["-H", f"{name}: {value}"])
        result = subprocess.run(self.cmd + args, env=self.env, input=None if body is None else json.dumps(body).encode(),
                                capture_output=True, timeout=15)
        if drop:
            assert result.returncode == 52 and not result.stdout, ("expected TCP close without response", result.returncode)
            return
        if result.returncode or b"\r\n\r\n" not in result.stdout:
            raise RuntimeError(f"Isolated request unavailable: {path}")
        raw_headers, payload = result.stdout.split(b"\r\n\r\n", 1)
        actual = int(raw_headers.splitlines()[0].split()[1])
        assert status is None or actual == status, (path, actual, status)
        response_headers = dict(line.decode().split(": ", 1) for line in raw_headers.splitlines()[1:] if b": " in line)
        return json.loads(payload) if payload.startswith(b"{") else {}, {k.lower(): v for k, v in response_headers.items()}

    def login(self, username, **fields):
        return self.http("/v1/account/login", dict(username=username, password=QA_PASSWORD, **fields))[0]["data"]

    def admin(self):
        payload = json.dumps({"username": "stage-admin", "password": QA_PASSWORD}).encode()
        response = run(self.cmd + ["exec", "-T", "api", "curl", "-fsS", "-i", "-H", "Origin: " + ORIGIN,
                                "-H", "Content-Type: application/json", "--data-binary", "@-",
                                ORIGIN + "/admin/api/login"], self.env, payload)
        raw_headers, body = response.split(b"\r\n\r\n", 1)
        cookie = next(line.decode().split(": ", 1)[1].split(";")[0]
                      for line in raw_headers.splitlines() if line.lower().startswith(b"set-cookie:"))
        return cookie, json.loads(body)["data"]["csrfToken"]

    def check(self):
        self.up(PREVIOUS)
        prior = self.login("stage-legacy")
        self.compose("stop", "fixture", "api")
        self.backup("before", 1)
        self.up(CANDIDATE)
        rotated = self.http("/v1/account/refresh", {"refreshToken": prior["refreshToken"]})[0]["data"]
        self.http("/v1/account/me", access=rotated["accessToken"])
        self.http("/v1/account/refresh", {"refreshToken": prior["refreshToken"]}, status=401)
        self.http("/v1/account/logout", {"refreshToken": rotated["refreshToken"]})
        self.http("/v1/account/me", access=rotated["accessToken"], status=401)
        self.http("/v1/product")
        self.http("/v1/health")
        self.http("/v1/app/bootstrap?platform=ANDROID_DIRECT&versionCode=1")
        self.http("/internal/v1/probe-results", {}, status=401)
        for _ in range(20):
            catalog, _ = self.http("/v1/servers", status=None)
            if catalog.get("data", {}).get("servers"):
                break
            time.sleep(1)
        else:
            raise AssertionError("Synthetic Free catalog did not load")
        server_id = catalog["data"]["servers"][0]["id"]
        self.http("/internal/v1/probe-results", {"serverId": server_id, "success": True,
                  "stage": "CONNECTED", "durationMs": 250, "checkedAtEpochMillis": int(time.time() * 1000)},
                  headers={"X-SpdVpn-Prober-Token": self.env["SPD_STAGE_PROBER_KEY"]})
        self.http("/admin/api/users", status=401)
        admin = self.admin()
        self.http("/admin/api/notifications", admin=admin)
        self.http("/admin/api/operations", admin=admin)
        created = self.http("/admin/api/users", {"username": "stage-premium", "password": QA_PASSWORD,
                            "planId": "MONTH_1", "maxActiveDevices": 1}, status=202, admin=admin, key="stage-create-01")[0]["data"]
        root = "/admin/api/users/" + created["id"]
        self.http(root + "/login-device-limit", {"maxActiveDevices": 2}, method="PUT", admin=admin, csrf=False, status=403)
        edited = self.http(root + "/login-device-limit", {"maxActiveDevices": 2}, method="PUT", admin=admin)[0]["data"]
        assert edited["maxActiveDevices"] == 2
        for _ in range(25):
            if self.http(root, admin=admin)[0]["data"]["syncState"] == "SYNCED":
                break
            time.sleep(1)
        else:
            raise AssertionError("Synthetic PasarGuard provisioning did not synchronize")
        legacy = self.login("stage-premium")
        credential = secrets.token_urlsafe(32)
        first = self.login("stage-premium", installationCredential=credential)
        other = self.login("stage-premium", installationCredential=secrets.token_urlsafe(32))
        for token in (first, other, legacy):
            assert self.http("/v1/account/me", access=token["accessToken"])[0]["data"]["premiumVpnConfigured"]
        devices = self.http(root + "/login-devices", admin=admin)[0]["data"]
        assert not devices["enforcementEnabled"] and len(devices["devices"]) == 3
        self.http(root + "/login-device-limit", {"maxActiveDevices": 1}, method="PUT", admin=admin)
        fourth_credential = secrets.token_urlsafe(32)
        fourth = self.login("stage-premium", installationCredential=fourth_credential)
        self.http("/v1/account/logout", {"refreshToken": fourth["refreshToken"], "installationCredential": fourth_credential})
        self.http("/v1/account/me", access=fourth["accessToken"], status=401)
        catalog = self.http("/v1/premium/servers", access=first["accessToken"])[0]["data"]["servers"]
        profile = "/v1/premium/servers/" + catalog[0]["id"] + "/profile"
        self.http(profile, access=first["accessToken"])
        self.http("/v1/account/refresh", {"refreshToken": first["refreshToken"]}, status=401)
        pending = {"refreshToken": first["refreshToken"], "installationCredential": credential,
                   "refreshOperationId": secrets.token_urlsafe(32)}
        self.http("/__qa/drop-refresh", pending, drop=True)
        replay = self.http("/v1/account/refresh/recoverable", pending)[0]["data"]
        self.http("/v1/account/refresh/recoverable", dict(pending, refreshOperationId=secrets.token_urlsafe(32)), status=401)
        self.http("/v1/account/me", access=first["accessToken"], status=401)
        self.compose("stop", "fixture", "api")
        self.backup("after", 4)
        for image in (CANDIDATE, FALLBACK):
            self.up(image)
            recovered = self.http("/v1/account/refresh/recoverable", pending)[0]["data"]
            for name in ("accessToken", "refreshToken", "accessExpiresAtEpochMillis", "refreshExpiresAtEpochMillis"):
                assert recovered[name] == replay[name]
            self.http(profile, access=recovered["accessToken"])
        devices = self.http(root + "/login-devices", admin=admin)[0]["data"]["devices"]
        # Leave the legacy row and prove each modern device loses only its own authorization.
        for device in [item for item in devices if not item["legacy"]]:
            self.http(root + "/login-devices/" + device["id"], method="DELETE", admin=admin)
        self.http("/v1/account/refresh/recoverable", pending, status=401)
        self.http(profile, access=replay["accessToken"], status=401)
        self.http("/v1/account/me", access=other["accessToken"], status=401)
        self.http("/v1/account/me", access=legacy["accessToken"])
        self.http(root + "/subscription", {"action": "SET_DISABLED", "disabled": True},
                  admin=admin, key="stage-disable-01", status=202)
        for _ in range(25):
            account = self.http(root, admin=admin)[0]["data"]
            if account["syncState"] == "SYNCED" and account["requested"]["disabled"]:
                break
            time.sleep(1)
        else:
            raise AssertionError("Synthetic PasarGuard disable did not synchronize")
        self.http("/v1/premium/servers", access=legacy["accessToken"], status=403)
        assert self.http("/v1/account/me", access=legacy["accessToken"])[0]["data"]["status"] == "DISABLED"
        self.up(FALLBACK)
        self.http("/v1/account/refresh/recoverable", pending, status=401)
        assert self.http("/v1/account/me", access=legacy["accessToken"])[0]["data"]["status"] == "DISABLED"
        self.compose("stop", "fixture", "api")
        self.backup("final", 4)


def main():
    with tempfile.TemporaryDirectory(prefix="spd-auth-stage-") as directory:
        stage = Stage(Path(directory))
        try:
            stage.initialize()
            stage.check()
            print("PASS: pinned production-to-v4 migration; legacy and bound auth; response-loss replay; restart and fallback; admin; entitlement; push operations paused")
        finally:
            stage.compose("down", "--volumes", "--remove-orphans")


if __name__ == "__main__":
    main()
