"""Run on the approved VPS via stdin. Metadata only; no writes or full environment output."""
import hashlib, json, platform, sqlite3, subprocess, urllib.request
from pathlib import Path

def command(args, cwd=None):
    value = subprocess.run(args, capture_output=True, text=True, timeout=20, cwd=cwd)
    if value.returncode: raise RuntimeError("READ_ONLY_COMMAND_UNAVAILABLE")
    return value.stdout.strip()

result = {"scope": "read_only", "architecture": platform.machine(), "errors": {}}
container = "spdvpn-api-1"
labels = json.loads(command(["docker", "inspect", "--format", "{{json .Config.Labels}}", container]))
mounts = json.loads(command(["docker", "inspect", "--format", "{{json .Mounts}}", container]))
try:
    fields = ["SPD_DATABASE_PATH", "PANEL_CONTENT_PATH", "VPN_GATE_CACHE_PATH", "HEALTH_SNAPSHOT_PATH", "SPD_ADMIN_ORIGIN", "PUSH_ENABLED", "PUSH_DELIVERY_MODE", "PUSH_DATABASE_PATH"]
    conditions = " ".join('(eq (index $p 0) "'+key+'")' for key in fields)
    template = '{{range .Config.Env}}{{$p := split . "="}}{{if or '+conditions+'}}{{println .}}{{end}}{{end}}'
    safe = command(["docker", "inspect", "--format", template, container])
    env = dict(line.split("=", 1) for line in safe.splitlines() if "=" in line)
    result["safePathsAndFlags"] = env
except Exception as error:
    result["errors"]["paths"] = type(error).__name__; env = {}
result["sqlite"] = []
for kind, path in [("account", env.get("SPD_DATABASE_PATH", "/app/data/premium.sqlite")), ("operations", env.get("PUSH_DATABASE_PATH", "/app/data/push/operations.sqlite"))]:
    entry = {"kind": kind, "containerPath": path}
    try:
        host = next(str(Path(m["Source"]) / path[len(m["Destination"]):].lstrip("/")) for m in mounts if path.startswith(m["Destination"].rstrip("/") + "/"))
        p = Path(host); entry.update(hostPath=host, exists=p.is_file())
        if p.is_file():
            wal = Path(host + "-wal").exists()
            entry.update(bytes=p.stat().st_size, permissions=oct(p.stat().st_mode & 0o777), walPresent=wal)
            uri = p.as_uri() + ("?mode=ro&immutable=1" if wal else "?mode=ro")
            with sqlite3.connect(uri, uri=True, timeout=1) as db:
                db.execute("PRAGMA query_only=ON")
                entry["userVersion"] = db.execute("PRAGMA user_version").fetchone()[0]
                if db.execute("SELECT count(*) FROM sqlite_master WHERE name='schema_migrations'").fetchone()[0]:
                    entry["operationsMigrationVersion"] = db.execute("SELECT max(version) FROM schema_migrations").fetchone()[0]
            entry["inspection"] = "READ_ONLY_METADATA" if not wal else "IMMUTABLE_BASE_METADATA_WAL_CAVEAT"
    except Exception as error: entry["error"] = type(error).__name__
    result["sqlite"].append(entry)
try:
    files = labels["com.docker.compose.project.config_files"].split(",")
    args = ["docker", "compose"]
    for path in files: args += ["-f", path]
    cfg = json.loads(command(args + ["config", "--format", "json"], labels["com.docker.compose.project.working_dir"]))
    api = cfg["services"]["api"]
    result["compose"] = {"files": files, "services": list(cfg["services"]), "apiImage": api.get("image"), "apiEnvironmentVariableNames": sorted(api.get("environment", {})), "apiVolumes": api.get("volumes"), "apiMemLimit": api.get("mem_limit"), "apiCpus": api.get("cpus")}
except Exception as error: result["errors"]["compose"] = type(error).__name__
try: result["limits"] = command(["docker", "inspect", "--format", "{{.HostConfig.Memory}} {{.HostConfig.NanoCpus}} {{.HostConfig.PidsLimit}}", container])
except Exception as error: result["errors"]["limits"] = type(error).__name__
try: result["deployedJarSha256"] = command(["docker", "exec", container, "sha256sum", "/app/app.jar"]).split()[0]
except Exception as error: result["errors"]["jar"] = type(error).__name__
try: result["adminAssetSha256"] = hashlib.sha256(urllib.request.urlopen("http://127.0.0.1:8080/admin/app.js", timeout=5).read()).hexdigest()
except Exception as error: result["errors"]["asset"] = type(error).__name__
try:
    text = Path("/etc/caddy/Caddyfile").read_text()
    result["caddy"] = {"configPath": "/etc/caddy/Caddyfile", "configSha256": hashlib.sha256(text.encode()).hexdigest(), "androidHostPresent": "api.spdapp.shop" in text, "internalDenyPresent": "/internal" in text and "404" in text, "dedicatedClientHeaderPresent": "X-SPD-Client-IP" in text}
except Exception as error: result["errors"]["caddy"] = type(error).__name__
print(json.dumps(result))
