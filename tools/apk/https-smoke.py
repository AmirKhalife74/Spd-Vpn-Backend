"""Loopback HTTPS smoke against the fat JAR and disposable signed fixtures."""
from contextlib import contextmanager
from hashlib import sha256
import http.client
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import json
import os
from pathlib import Path
import socket
import ssl
import subprocess
import tempfile
import threading
import time
from urllib.error import HTTPError, URLError
from urllib.request import Request, urlopen

ROOT = Path(__file__).resolve().parents[2]
JAR = ROOT / "build/libs/spd-vpn-backend-all.jar"
DOWNLOAD = "/download/android/latest"
ADMIN = "/admin/api/releases/android-apk"


def main():
    fixtures = Path(os.environ["SPD_TEST_APK_FIXTURES"])
    tools = Path(os.environ["SPD_TEST_BUILD_TOOLS"])
    with tempfile.TemporaryDirectory(prefix="spd-apk-https-") as scratch:
        work = Path(scratch)
        certificate, key = work / "certificate.pem", work / "key.pem"
        subprocess.run(["openssl", "req", "-new", "-newkey", "rsa:2048", "-x509", "-nodes", "-days", "1",
                        "-subj", "/CN=localhost", "-keyout", str(key), "-out", str(certificate)],
                       check=True, capture_output=True)
        context = ssl.create_default_context(cafile=str(certificate))
        with socket.socket() as reserved:
            reserved.bind(("127.0.0.1", 0))
            upstream_port = reserved.getsockname()[1]

        class Proxy(BaseHTTPRequestHandler):
            def do_GET(self):
                self.relay()

            do_HEAD = do_POST = do_PUT = do_GET

            def log_message(self, *args):
                pass

            def relay(self):
                upstream = http.client.HTTPConnection("127.0.0.1", upstream_port, timeout=10)
                try:
                    length = int(self.headers.get("Content-Length", "0"))
                    upstream.request(self.command, self.path, self.rfile.read(length) if length else None,
                                     dict(self.headers.items()))
                    response = upstream.getresponse()
                    payload = response.read()
                    self.send_response(response.status)
                    for name, value in response.getheaders():
                        if name.lower() not in {"transfer-encoding", "connection", "date", "server"}:
                            self.send_header(name, value)
                    self.end_headers()
                    if self.command != "HEAD":
                        self.wfile.write(payload)
                except OSError:
                    self.send_error(503)
                finally:
                    upstream.close()

        proxy = ThreadingHTTPServer(("127.0.0.1", 0), Proxy)
        tls = ssl.SSLContext(ssl.PROTOCOL_TLS_SERVER)
        tls.load_cert_chain(certificate, key)
        proxy.socket = tls.wrap_socket(proxy.socket, server_side=True)
        worker = threading.Thread(target=proxy.serve_forever, daemon=True)
        worker.start()
        origin = f"https://localhost:{proxy.server_port}"
        env = {key: os.environ[key] for key in ("PATH", "JAVA_HOME") if key in os.environ}
        env.update(PORT=str(upstream_port), SPD_DATABASE_PATH=str(work / "premium.sqlite"),
                   SPD_ADMIN_ORIGIN=origin, PUSH_ENABLED="false", SPD_ENFORCE_LOGIN_DEVICE_LIMITS="false",
                   VPN_GATE_SOURCE_URL="http://127.0.0.1:1/csv", VPN_GATE_HTML_URL="http://127.0.0.1:1/html",
                   SPD_ANDROID_APK_AAPT=str(tools / "aapt"), SPD_ANDROID_APK_APKSIGNER=str(tools / "apksigner"),
                   SPD_ANDROID_APK_SIGNER_SHA256=(fixtures / "fingerprint").read_text().strip())

        def request(path, method="GET", body=None, headers=None):
            req = Request(origin + path, method=method, data=body, headers=headers or {})
            try:
                reply = urlopen(req, context=context, timeout=10)
            except HTTPError as error:
                reply = error
            with reply:
                return reply.status, reply.headers, reply.read()

        @contextmanager
        def api():
            with (work / "backend.log").open("ab") as log:
                process = subprocess.Popen(["java", "-jar", str(JAR), "-host=127.0.0.1"],
                                           env=env, cwd=work, stdout=log, stderr=subprocess.STDOUT)
                try:
                    for _ in range(100):
                        if process.poll() is not None:
                            raise RuntimeError("APK smoke backend terminated")
                        try:
                            if request("/health/live")[0] == 200:
                                break
                        except URLError:
                            pass
                        time.sleep(0.15)
                    else:
                        raise RuntimeError("APK smoke backend startup timed out")
                    yield
                finally:
                    process.terminate()
                    process.wait(timeout=10)

        password = "isolated-apk-test-password"
        try:
            subprocess.run(["java", "-cp", str(JAR), "app.spdvpn.backend.premium.BootstrapAdminKt",
                            "apk-qa-admin", "--password-stdin"], input=(password + "\n").encode(),
                           env=env, cwd=work, check=True, capture_output=True)
            first = (fixtures / "first.apk").read_bytes()
            next_apk = (fixtures / "next.apk").read_bytes()
            with api():
                login = request("/admin/api/login", "POST",
                                json.dumps({"username": "apk-qa-admin", "password": password}).encode(),
                                {"Content-Type": "application/json", "Origin": origin})
                assert login[0] == 200 and "Secure" in login[1]["Set-Cookie"]
                admin = {"Origin": origin, "Cookie": login[1]["Set-Cookie"].split(";")[0],
                         "X-CSRF-Token": json.loads(login[2])["data"]["csrfToken"]}
                assert request(DOWNLOAD)[0] == 404
                if os.environ.get("SPD_APK_BROWSER"):
                    subprocess.run(["node", str(ROOT / "tools/apk/admin-browser-test.mjs"), origin,
                                    str(fixtures / "first.apk")], check=True, cwd=ROOT)
                    assert request(DOWNLOAD)[2] == first
                    to_publish = (next_apk,)
                else:
                    to_publish = (first, next_apk)
                for binary in to_publish:
                    uploaded = request(ADMIN, "POST", binary, dict(admin, **{
                        "Content-Type": "application/vnd.android.package-archive"}))
                    assert uploaded[0] == 201, uploaded[0]
                    receipt = json.loads(uploaded[2])["data"]
                    assert receipt["sha256"] == sha256(binary).hexdigest()
                    published = request(ADMIN + "/publish", "POST",
                                        json.dumps({"id": receipt["id"], "mandatory": False, "enabled": True}).encode(),
                                        dict(admin, **{"Content-Type": "application/json"}))
                    assert published[0] == 200, published[0]
                    full = request(DOWNLOAD)
                    assert full[0] == 200 and full[2] == binary
                    assert full[1]["Content-Type"] == "application/vnd.android.package-archive"
                head = request(DOWNLOAD, "HEAD")
                assert head[0] == 200 and int(head[1]["Content-Length"]) == len(next_apk) and not head[2]
                partial = request(DOWNLOAD, headers={"Range": "bytes=-8"})
                assert partial[0] == 206 and partial[2] == next_apk[-8:]
            with api():
                assert request(DOWNLOAD)[2] == next_apk
            print("PASS: certificate-verified loopback HTTPS, secure admin cookie, replacement, HEAD/range, restart and SHA-256")
        finally:
            proxy.shutdown()
            proxy.server_close()


if __name__ == "__main__":
    main()
