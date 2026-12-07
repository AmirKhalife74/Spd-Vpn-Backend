"""Run a real Xray REALITY benchmark against a temporary loopback fixture."""
import hashlib
import json
import os
import pathlib
import socket
import select
import subprocess
import sys
import tempfile
import time

if len(sys.argv) != 2:
    sys.exit("Usage: python3 scripts/test-free-xray-loopback.py /path/to/spd-compatible-xray")
binary = pathlib.Path(sys.argv[1]).resolve(strict=True)
backend = pathlib.Path(__file__).resolve().parents[1]
with tempfile.TemporaryDirectory(prefix="spd-xray-fixture-") as work:
    root=pathlib.Path(work)
    cert=root/"cert.pem"
    key=root/"key.pem"
    cfg=root/"openssl.cnf"
    cfg.write_text("[req]\ndistinguished_name=dn\nx509_extensions=v3\nprompt=no\n[dn]\nCN=bench.example.org\n[v3]\nsubjectAltName=DNS:bench.example.org\nbasicConstraints=critical,CA:TRUE\n")
    subprocess.run(["openssl","req","-new","-x509","-newkey","rsa:2048","-nodes","-days","1","-config",str(cfg),"-out",str(cert),"-keyout",str(key)],check=True,capture_output=True)
    trust=root/"trust.p12"
    subprocess.run(["keytool","-importcert","-noprompt","-alias","spd-fixture","-file",str(cert),"-storetype","PKCS12","-keystore",str(trust),"-storepass","fixture-only"],check=True,capture_output=True)
    origin = root / "origin.cjs"
    origin.write_text("""
const tls = require('node:http2');
const fs = require('node:fs');
const server = tls.createSecureServer({
  allowHTTP1: true,
  minVersion: 'TLSv1.3',
  key: fs.readFileSync(process.argv[2]),
  cert: fs.readFileSync(process.argv[3])
});
server.on('request', (request, response) => {
  const dns = '/dns?name=fixture.example.org&type=A';
  switch (request.url) {
  case '/health':
    response.writeHead(204).end();
    break;
  case '/download':
    response.writeHead(200).end(Buffer.alloc(262144, 120));
    break;
  case dns:
    response.writeHead(200, {'content-type': 'application/dns-json'}).end(JSON.stringify({
      Status: 0, Answer: [{type: 1, name: 'fixture.example.org.', data: '1.1.1.1'}]
    }));
    break;
  default:
    response.writeHead(404).end();
  }
});
server.listen(0, '127.0.0.1', () => console.log(server.address().port));
""")
    reality_keys=dict(line.split(": ",1) for line in subprocess.check_output([binary,"x25519"],text=True).splitlines() if ": " in line)
    private=reality_keys.get("PrivateKey") or reality_keys.get("Private key")
    public=reality_keys.get("Password (PublicKey)") or reality_keys.get("Public key")
    assert private and public, list(reality_keys)
    with socket.socket() as reservation:
        reservation.bind(("127.0.0.1",0))
        port=reservation.getsockname()[1]
    tls = subprocess.Popen(["node", origin, key, cert], stdout=subprocess.PIPE, text=True)
    server = None
    try:
        if not select.select([tls.stdout], [], [], 5)[0]:
            raise RuntimeError("TLS fixture did not start")
        address = f"127.0.0.1:{int(tls.stdout.readline())}"
        server_cfg=root/"reality-server.json"
        server_cfg.write_text(json.dumps({
            "log":{"loglevel":"none"},
            "inbounds":[{"listen":"127.0.0.1","port":port,"protocol":"vless",
                         "settings":{"clients":[{"id":"b1668f83-e366-4a05-83c0-02811fba63fc","flow":"xtls-rprx-vision"}],"decryption":"none"},
                         "streamSettings":{"network":"raw","security":"reality","realitySettings":{
                             "target":address,"serverNames":["bench.example.org"],"privateKey":private,"shortIds":["1234"]}}}],
            "outbounds":[{"protocol":"freedom","settings":{
                "redirect":address,
                "finalRules":[{"action":"allow","ip":["127.0.0.1/32"],"port":address.split(":")[1]}]
            }}]
        }))
        server=subprocess.Popen([binary,"run","-c",server_cfg],stdout=subprocess.DEVNULL)
        time.sleep(0.4)
        if server.poll() is not None: raise RuntimeError("REALITY fixture process could not start")
        env=dict(os.environ,FREE_XRAY_LOOPBACK_FIXTURE_PORT=str(port),FREE_XRAY_LOOPBACK_FIXTURE_KEY=public,
                 FREE_XRAY_PROBE_EXECUTABLE=str(binary),FREE_XRAY_PROBE_CORE_SHA256=hashlib.sha256(binary.read_bytes()).hexdigest(),
                 FREE_XRAY_PROBE_HTTPS_URL="https://bench.example.org/health",
                 FREE_XRAY_PROBE_DOWNLOAD_URL="https://bench.example.org/download",
                 FREE_XRAY_PROBE_DNS_URL="https://bench.example.org/dns?name=fixture.example.org&type=A",
                 FREE_XRAY_PROBE_DNS_EXPECTED_A="1.1.1.1",
                 JAVA_TOOL_OPTIONS=f"-Djavax.net.ssl.trustStore={trust} -Djavax.net.ssl.trustStorePassword=fixture-only")
        subprocess.run(["./gradlew","--offline",":test","--tests","*FreeXrayPhaseTwoTest.authorizedLoopbackBenchmark"],cwd=backend,env=env,check=True)
    finally:
        for process in (server, tls):
            if process is None:
                continue
            process.terminate()
            try:
                process.wait(3)
            except subprocess.TimeoutExpired:
                process.kill()
                process.wait()
