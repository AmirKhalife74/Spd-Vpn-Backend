"""Local synthetic v1-to-v4, WAL backup and v4 recovery drill. Uses no live inputs."""
import contextlib
import hashlib
import json
import os
from pathlib import Path
import secrets
import socket
import sqlite3
import subprocess
import tempfile
import time
import urllib.error
import urllib.request

ROOT = Path(__file__).resolve().parents[2]
JAR = ROOT / "build/libs/spd-vpn-backend-all.jar"
MIGRATIONS = ROOT / "src/main/resources/db/migrations"
BACKUP = ROOT / "tools/phase27/sqlite_backup.py"


def sha(value):
    return hashlib.sha256(value.encode()).hexdigest()


def snapshot(source, destination, version):
    result = subprocess.run(["python3", str(BACKUP), str(source), str(destination)],
                            capture_output=True, text=True)
    if result.returncode:
        raise RuntimeError(f"Local snapshot failed for {source.name}: {result.stderr.strip() or result.stdout.strip()}")
    record = json.loads(result.stdout)
    assert record["integrityOk"] and record["userVersion"] == version
    assert destination.stat().st_mode & 0o777 == 0o600


def port():
    with socket.socket() as listener:
        listener.bind(("127.0.0.1", 0))
        return listener.getsockname()[1]


def request(base, path, body=None, access=None, expected=200):
    data = None if body is None else json.dumps(body).encode()
    headers = {"Content-Type": "application/json"} if body is not None else {}
    if access:
        headers["Authorization"] = "Bearer " + access
    try:
        response = urllib.request.urlopen(urllib.request.Request(base + path, data, headers), timeout=3)
    except urllib.error.HTTPError as error:
        response = error
    with response:
        assert response.status == expected, (path, response.status, expected)
        if expected == 200 and path != "/health/live":
            return json.load(response)["data"]


@contextlib.contextmanager
def server(env, account, operations, work, image=None):
    http_port = port()
    settings = dict(env, SPD_DATABASE_PATH=str(account), PUSH_DATABASE_PATH=str(operations),
                    PORT=str(http_port), SPD_ADMIN_ORIGIN=f"http://127.0.0.1:{http_port}")
    name = f"spd-v4-rehearsal-{secrets.token_hex(6)}"
    launch = ["java", "-jar", str(JAR), "-host=127.0.0.1"]
    child_env = settings
    if image:
        volume = name
        subprocess.run(["docker", "volume", "create", volume], check=True, capture_output=True)
        volume_mount = f"type=volume,src={volume},dst=/qa-data"
        helper = ["docker", "run", "--rm", "--platform", "linux/amd64", "--pull=never",
                  "--user", "0", "--mount", volume_mount, "--entrypoint", "sh", image]
        settings = {key: value.replace(str(work), "/qa-data") for key, value in settings.items()
                    if key not in ("PATH", "JAVA_HOME", "LANG")}
        settings["PORT"] = "8080"
        for source in (account, operations):
            subprocess.run(helper[:2] + ["-i"] + helper[2:] +
                           ["-ec", 'umask 077; cat > "$1"; chown 999:999 "$1"', "seed", f"/qa-data/{source.name}"],
                           input=source.read_bytes(), check=True, capture_output=True)
        subprocess.run(helper + ["-ec", "chown 999:999 /qa-data"], check=True, capture_output=True)
        launch = ["docker", "run", "--rm", "--name", name, "--platform", "linux/amd64",
                  "--pull=never", "--read-only", "--tmpfs", "/tmp:rw,noexec",
                  "--memory", "768m", "--cpus", "1", "--mount", volume_mount,
                  "-p", f"127.0.0.1:{http_port}:8080"]
        for key, value in settings.items():
            launch.extend(("-e", f"{key}={value}"))
        launch.append(image)
        child_env = None
    with (work / "server.log").open("wb") as log:
        process = subprocess.Popen(launch, cwd=work, env=child_env, stdout=log, stderr=subprocess.STDOUT)
        base = f"http://127.0.0.1:{http_port}"
        try:
            for _ in range(300):
                if process.poll() is not None:
                    raise RuntimeError("Local backend exited during startup")
                try:
                    request(base, "/health/live")
                    break
                except OSError:
                    time.sleep(0.1)
            else:
                raise RuntimeError("Local backend did not start")
            yield base
        finally:
            if image:
                subprocess.run(["docker", "stop", "--time", "4", name], capture_output=True, timeout=8)
                try:
                    for target in (account, operations):
                        exported = subprocess.run(helper + ["-ec",
                            'test ! -e "$1-wal" && test ! -e "$1-journal" && cat "$1"',
                            "export", f"/qa-data/{target.name}"], check=True, capture_output=True)
                        target.write_bytes(exported.stdout)
                finally:
                    subprocess.run(["docker", "volume", "rm", volume], check=True, capture_output=True)
            else:
                process.terminate()
            try:
                process.wait(timeout=8)
            except subprocess.TimeoutExpired:
                process.kill()
                process.wait()


def main():
    with tempfile.TemporaryDirectory(prefix="spd-v4-rehearsal-") as directory:
        work = Path(directory)
        # The fixture doesn't inherit production URLs, credentials or push mode.
        env = {key: os.environ[key] for key in ("PATH", "JAVA_HOME", "LANG") if key in os.environ}
        env.update(SPD_ADMIN_ORIGIN="http://127.0.0.1:18090", SPD_ADMIN_INSECURE_LOCAL="true",
                   SPD_ENFORCE_LOGIN_DEVICE_LIMITS="false", PUSH_ENABLED="false", PUSH_DELIVERY_MODE="PAUSED",
                   PUSH_STORAGE_KEY=secrets.token_urlsafe(32),
                   VPN_GATE_SOURCE_URL="http://127.0.0.1:1/csv", VPN_GATE_HTML_URL="http://127.0.0.1:1/html",
                   VPN_GATE_CACHE_PATH=str(work / "catalog.json"), HEALTH_SNAPSHOT_PATH=str(work / "health.json"),
                   PANEL_CONTENT_PATH=str(work / "panel-content.json"))
        password = secrets.token_urlsafe(24)
        seed = work / "hash-seed.sqlite"
        subprocess.run(["java", "-cp", str(JAR), "app.spdvpn.backend.premium.BootstrapAdminKt",
                        "qa-bootstrap", "--password-stdin"], input=password + "\n", text=True,
                       env=dict(env, SPD_DATABASE_PATH=str(seed)), cwd=work, check=True, capture_output=True)
        with sqlite3.connect(seed) as db:
            password_hash = db.execute("SELECT password_hash FROM administrators").fetchone()[0]
        source = work / "v1-source.sqlite"
        v1_backup = work / "v1-backup.sqlite"
        carried = secrets.token_urlsafe(32)
        with contextlib.closing(sqlite3.connect(source)) as db:
            db.execute("PRAGMA journal_mode=WAL")
            db.execute("PRAGMA wal_autocheckpoint=0")
            for name in ("001_premium.sql", "002_panel_announcements.sql"):
                db.executescript((MIGRATIONS / name).read_text())
            future = int(time.time() * 1000) + 86_400_000
            db.execute("INSERT INTO plans VALUES (?,?)",
                       ("MONTH_1", json.dumps({"id": "MONTH_1", "title": "QA plan", "durationDays": 30})))
            db.execute("INSERT INTO installation VALUES ('qa-instance')")
            db.execute("""INSERT INTO accounts(id,username,password_hash,plan_id,created_at,expires_at,quota_bytes,
                       pg_username,marker,sync_state) VALUES ('qa-account','qa-user',?,'MONTH_1',0,?,123456,'qa-pg','qa-marker','SYNCED')""",
                       (password_hash, future))
            db.execute("INSERT INTO user_sessions VALUES ('legacy-session','qa-account',?,?,?,?)",
                       (sha(secrets.token_urlsafe(32)), sha(carried), future, future))
            db.execute("PRAGMA user_version=1")
            db.commit()
            assert Path(str(source) + "-wal").stat().st_size > 0
            snapshot(source, v1_backup, 1)
        active = work / "active.sqlite"
        snapshot(v1_backup, active, 1)
        ops = work / "operations.sqlite"
        with sqlite3.connect(ops) as db:
            db.executescript("CREATE TABLE schema_migrations(version INTEGER PRIMARY KEY, applied_at INTEGER NOT NULL);")
            for version, name in enumerate(("001_push_operations.sql", "002_server_installations.sql"), 1):
                db.executescript((MIGRATIONS / name).read_text())
                db.execute("INSERT INTO schema_migrations VALUES (?,0)", (version,))
        ops_copy = work / "operations-restored.sqlite"
        snapshot(ops, ops_copy, 0)
        credential, operation = secrets.token_urlsafe(32), secrets.token_urlsafe(32)
        def login(base, **fields):
            return request(base, "/v1/account/login", {"username": "qa-user", "password": password, **fields})

        previous = os.environ.get("SPD_QA_V1_IMAGE")
        if previous:
            with server(env, active, ops_copy, work, previous) as base:
                original = login(base)
                request(base, "/v1/account/me", access=original["accessToken"])
                carried = original["refreshToken"]
            snapshot(active, work / "v1-from-previous-image.sqlite", 1)

        image = os.environ.get("SPD_QA_V4_IMAGE")
        fallback = os.environ.get("SPD_QA_V4_FALLBACK_IMAGE", image)
        with server(env, active, ops_copy, work, image) as base:
            if not image:
                with sqlite3.connect(active) as db:
                    assert db.execute("PRAGMA user_version").fetchone() == (4,)
                    assert db.execute("SELECT expires_at,quota_bytes,max_active_devices FROM accounts WHERE id='qa-account'").fetchone() == (future, 123456, None)
                    db.execute("UPDATE accounts SET max_active_devices=1 WHERE id='qa-account'")
            legacy = request(base, "/v1/account/refresh", {"refreshToken": carried})
            request(base, "/v1/account/me", access=legacy["accessToken"])
            request(base, "/v1/account/refresh", {"refreshToken": carried}, expected=401)
            for _ in range(2):
                current = login(base)
                request(base, "/v1/account/me", access=current["accessToken"])
            modern = login(base, installationCredential=credential)
            pending = {"refreshToken": modern["refreshToken"], "refreshOperationId": operation,
                       "installationCredential": credential}
            rotated = request(base, "/v1/account/refresh/recoverable", pending)

        if fallback and fallback != image:
            with server(env, active, ops_copy, work, fallback) as base:
                replay = request(base, "/v1/account/refresh/recoverable", pending)
                assert replay["refreshToken"] == rotated["refreshToken"]
                assert replay["accessToken"] == rotated["accessToken"]

        preserved = work / "v4-snapshot.sqlite"
        restored = work / "v4-restored.sqlite"
        snapshot(active, preserved, 4)
        with sqlite3.connect(preserved) as db:
            assert db.execute("SELECT expires_at,quota_bytes FROM accounts WHERE id='qa-account'").fetchone() == (future, 123456)
        snapshot(preserved, restored, 4)
        with server(env, restored, ops_copy, work, fallback) as base:
            replay = request(base, "/v1/account/refresh/recoverable", pending)
            for key in ("refreshToken", "accessToken", "refreshExpiresAtEpochMillis", "accessExpiresAtEpochMillis"):
                assert replay[key] == rotated[key]
            request(base, "/v1/account/logout", pending)
            request(base, "/v1/account/refresh/recoverable", pending, expected=401)
            request(base, "/v1/account/me", access=replay["accessToken"], expected=401)
        with server(env, restored, ops_copy, work, fallback) as base:
            request(base, "/v1/account/refresh/recoverable", pending, expected=401)
        with sqlite3.connect(ops_copy) as db:
            assert db.execute("SELECT max(version) FROM schema_migrations").fetchone() == (2,)
        print("PASS: WAL backup, v1 to v4, existing legacy refresh, enforcement off, v4 replay after restore, logout survives restart, operations v2 retained")


if __name__ == "__main__":
    main()
