#!/usr/bin/env bash
# Build the disposable fixture against the exact candidate image. Does not start it.
set -euo pipefail
cd "$(dirname "$0")/../.."
work="$(mktemp -d)"
container=""
cleanup() {
    if [[ -n "$container" ]]; then docker --context desktop-linux rm "$container" >/dev/null; fi
    rm -rf "$work"
}
trap cleanup EXIT
container="$(docker --context desktop-linux create --platform linux/amd64 --network none "${SPD_QA_HELPER_IMAGE:-spdvpn/phase27:backend}")"
docker --context desktop-linux cp "$container:/app/app.jar" "$work/app.jar"
mkdir "$work/classes"
javac --release 17 -cp "$work/app.jar" -d "$work/classes" \
    tools/phase27/QaFixture.java tools/phase27/SQLiteSnapshot.java
cat > "$work/classes/catalog.csv" <<'CSV'
*vpn_servers
#HostName,IP,Score,Ping,Speed,CountryLong,CountryShort,NumVpnSessions,Uptime,TotalUsers,TotalTraffic,LogType,Operator,Message,OpenVPN_ConfigData_Base64
qa-udp,198.51.100.10,1000,20,1000000,Japan,JP,10,500000,100,999999,2weeks,QA,Test,Y2xpZW50CmRldiB0dW4KcHJvdG8gdWRwCnJlbW90ZSAxOTguNTEuMTAwLjEwIDExOTQKPGNhPgp0ZXN0LWNhCjwvY2E+
*
CSV
cp src/test/resources/fixtures/vpngate-softether.html "$work/classes/catalog.html"
jar --create --file "$work/qa-tools.jar" -C "$work/classes" .
install -m 0644 "$work/qa-tools.jar" "${SPD_QA_HELPER_OUTPUT:-/tmp/spdvpn-phase27-qa-tools.jar}"
