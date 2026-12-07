# Free Xray Phase 2

Phase 2 reuses the OpenVPN Prober module's process starter, clock and sleep abstractions. Its separate sweep runs in the backend's service scope. VPN Gate's worker and the Premium and v1 APIs keep their existing behavior. The Free Xray catalog stays empty unless the local probe worker is configured and records a qualifying result for a current, authorized profile revision.

## Configuration

In addition to the Phase 1 SQLite and source settings, set the following backend environment variables for an authorized environment.

| Variable | Purpose |
| --- | --- |
| `FREE_XRAY_PROBE_EXECUTABLE` | Absolute path to a trusted Xray CLI. Use the Android core commit `701af60772cda123492f86e383e1fdba066614a9` and keep the executable in a location the backend cannot modify. |
| `FREE_XRAY_PROBE_CORE_SHA256` | Reviewed SHA-256 of that executable. |
| `FREE_XRAY_PROBE_HTTPS_URL` | Operator-authorized HTTPS URL returning 204. |
| `FREE_XRAY_PROBE_DOWNLOAD_URL` | Operator-authorized HTTPS URL returning at least 256 KiB of uncompressed content. |
| `FREE_XRAY_PROBE_DNS_URL` | Authorized DNS-over-HTTPS JSON endpoint with a fixed `name=…&type=A` query and a direct A record. |
| `FREE_XRAY_PROBE_DNS_EXPECTED_A` | Expected public IPv4 address for that DNS name. |
| `FREE_XRAY_PROBE_CONCURRENCY` | One through four, default two. |

A probe verifies a DNS answer and three fresh, spaced HTTPS connections, measures median HTTPS latency, and times the bounded download. Qualification requires all three samples, median latency at most 5 seconds and at least 32 KiB/s. The worker retries a transient endpoint failure once, rechecks healthy endpoints after five minutes, and removes failed results from publication after the retry. Ten-minute health expiry also removes entries if a result cannot be refreshed. A worker failure does not renew existing health. Profile expiry, revision changes, withdrawal, or conflicting credentials take effect at the next catalog read.

The runner pins a vetted public endpoint address while retaining REALITY SNI, uses a per-run authenticated loopback proxy, and limits CONNECT destinations to configured benchmark hosts on port 443. Public profiles use the IP that passed the probe. Temporary profiles are private and removed after the process exits. The HTTPS requests validate certificates and disallow redirects.

## Accepted VLESS profiles

The collector accepts RAW/TCP, gRPC and XHTTP with REALITY or certificate-verified TLS. WebSocket and HTTPUpgrade require TLS. Vision is limited to RAW. Missing transport and VLESS encryption default to RAW and `none` for the VLESS layer; the transport still requires TLS or REALITY. The collector rejects unknown options, unsafe TLS overrides, and private relay addresses. XHTTP JSON overrides and custom headers are outside this profile format. Rejection diagnostics contain reason codes and counts without copying the rejected links.

## Validation

Run the automated suite with `./gradlew test`. Set `FREE_XRAY_TEST_CORE` to the Android-pinned CLI and run `./gradlew :test --rerun-tasks --tests "*VlessTransportTest"` to exercise the offline transport matrix. With a trusted Xray CLI, run the loopback integration benchmark with `python3 scripts/test-free-xray-loopback.py /absolute/path/to/xray`. It starts temporary REALITY and TLS servers on loopback, trusts a temporary certificate only within the test invocation, and does not probe any external relay.

For a staging benchmark, set the benchmark variables above and `FREE_XRAY_AUTHORIZED_PROFILE_FILE` to a protected local file holding one operator-authorized VLESS link. Run `./gradlew :test --tests '*FreeXrayPhaseTwoTest.authorizedLiveBenchmark'`. The test prints metrics and a sanitized failure code only.

## Collection and probe budgets

The Admin Panel's free-server page stores Free Xray settings in the catalog SQLite database. The deployment environment's probe concurrency supplies the initial default; the saved setting takes precedence on subsequent sweeps.

- Collection defaults to 4 MiB and 20,000 non-empty rows per source every 15 minutes. Administrators can set up to 8 MiB and 30,000 rows. Choose a source TTL longer than its collection interval. Plain and wrapped Base64 feeds are streamed into encrypted staging in bounded batches. A failed, incomplete, or over-limit refresh keeps the prior snapshot until its original expiry. HTTPS host approval, redirect denial, and public-address checks still apply.
- Probes default to two concurrent jobs and eight candidates per sweep, with a separate budget of two previously unseen candidates. Hard limits are four concurrent jobs, 16 candidates, and four newcomers. Previously healthy candidates are rechecked first. Leases and due times survive restart, and an expired lease can be reclaimed. Transient checks can make one retry per candidate.
- The latency ceiling and minimum download throughput can be tightened from their original defaults of 5,000 ms and 32,768 bytes/s. Stricter settings take effect on the next catalog read. DNS, certificate verification, all three HTTPS samples, and the existing ten-minute health expiry remain mandatory.
