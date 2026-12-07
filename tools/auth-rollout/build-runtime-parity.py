"""Build local Linux/amd64 v4 using the audited production runtime image as base."""
from pathlib import Path
import subprocess
import tempfile
import zipfile

root = Path(__file__).resolve().parents[2]
base = "sha256:11a4b6beed8605ef1cda99e507e6e1840cf8c65122bfbff057c6c25301a38e89"
base_tag = "spdvpn/backend:announcement-decouple-approved"
tag = "spdvpn/backend:v4-runtime-parity-local"
jar = root / "build/libs/spd-vpn-backend-all.jar"
actual = subprocess.check_output(["docker", "image", "inspect", "--format", "{{.Id}}", base_tag], text=True).strip()
if actual != base:
    raise SystemExit("Local runtime image does not match the audited production ID")
with tempfile.TemporaryDirectory(prefix="spd-v4-image-") as directory:
    context = Path(directory)
    (context / "app.jar").write_bytes(jar.read_bytes())
    with zipfile.ZipFile(jar) as archive:
        for prefix, name in (("org/sqlite/native/Linux/x86_64", "libsqlitejdbc.so"),
                             ("org/fusesource/jansi/internal/native/Linux/x86_64", "libjansi.so")):
            (context / name).write_bytes(archive.read(f"{prefix}/{name}"))
    (context / "Dockerfile").write_text(
        f"FROM {base_tag}\n"
        "COPY --chown=999:999 app.jar /app/app.jar\n"
        "COPY --chown=0:0 --chmod=0555 libsqlitejdbc.so libjansi.so /app/native/\n"
    )
    subprocess.run(["docker", "build", "--platform", "linux/amd64", "--tag", tag, directory], check=True)
subprocess.run(["docker", "image", "inspect", "--format", "{{.Id}} {{.Os}}/{{.Architecture}} {{.Config.User}}", tag],
               check=True)
