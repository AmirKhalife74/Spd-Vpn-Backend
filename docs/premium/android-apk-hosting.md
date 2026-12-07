# Android direct APK distribution

The APK controls are in the existing admin panel under **Release and content**. Upload a signed APK, verify the displayed version code, version name, size and SHA-256, and publish explicitly. The current release displays its publication time and allows editing mandatory/optional and download-enabled settings. An upload or rejected publication does not replace the published APK.

The permanent address is **https://api.spdapp.shop/download/android/latest**. It serves the enabled published file with Android's APK MIME type, a download filename, a SHA-256-based ETag and no-store headers. HEAD and byte ranges are supported, including suffix ranges and If-Range for resumed downloads. Disabled, absent or unavailable files return 404. The route does not resolve user-supplied paths.

The existing Android Direct bootstrap version check and mandatory behavior use the hosted release metadata and permanent URL when the hosted release is selected. The manual HTTPS release workflow remains available for external links such as Telegram, and Google Play retains its independent channel. When hosted download is off, eligible existing Android Direct metadata can still advertise its external URL. Existing announcement rows and update records are untouched by deployment. Telegram remains an external HTTPS distribution link under the existing Android Direct client channel.

The workspace APK `androidApp/release/SpdVpn-1.1.0.apk` reports version 1.1.0, code 6 and size 34,699,791 bytes. Its file SHA-256 is `4189e85bd0a46ed3b2e15672f2d273ae49cd3f0b35ace6ac17feaddf9d0a9009`. Its signature verifies structurally. This local file was neither established as the official trust source nor uploaded or published.

## Storage and verification

The API uses `/app/data/android-apk/` when Premium SQLite is at `/app/data/premium.sqlite`. The existing panel content JSON carries the draft and published pointers. Premium SQLite records upload, verification failure, publication, settings and deletion audit events. Its schema stays at v4. Only the published APK and at most one verified draft are retained. The API streams into a private temporary file with a 128 MiB bound and a five-minute receive limit. After inspection, it atomically moves an immutable file into place and replaces the panel metadata pointer. A previously opened download can finish against its existing file handle after the old filename is removed. Startup removes only leftover files matching the feature's private naming conventions. Operate one release-writing API instance per volume.

The verifier requires the trusted official **public certificate SHA-256 fingerprint**, independent of the uploaded candidate. Obtain it from an owner-approved signing certificate or independently authenticated official release. Keep private signing material offline. Do not treat the uploaded file's own certificate or a QA keystore as an authority. A missing or malformed fingerprint blocks publication. Validate a supported Linux/amd64 Android SDK Build Tools installation with its exact release checksum through the approved artifact channel. Mount it read-only and validate both `aapt` and `apksigner` inside the target container. APK verification uses the official signature verifier and requires an official signer, modern APK signature, the SPD production package ID, arm64 support, and compatibility with API 26. Debuggable, split, QA, malformed, untrusted and downgraded packages are rejected. Tool output is bounded and redacted and the verifier subprocess does not inherit application credentials. [Android APK signature verification documentation](https://developer.android.com/tools/apksigner)

## Tests and rollout gates

Run the local verification with a verified SDK installation:

```bash
ANDROID_SDK_ROOT=/path/to/android-sdk bash tools/apk/test-signed-fixtures.sh
bash tools/apk/build-images.sh
```

The first command builds synthetic signed fixtures and runs the backend suite and a certificate-verified loopback HTTPS smoke. It uses disposable test keys. The second packages the same tested fat JAR on the two known v4 base runtimes. The automated backend and prober reports show 165 and 35 passing tests. The HTTPS smoke verifies HEAD, range, replacement, download digest and process restart. Run with `SPD_APK_BROWSER=/path/to/chrome` to add the browser upload, validation and explicit publication smoke.

Local Linux/amd64 artifacts:

| Role | Digest |
| --- | --- |
| Candidate | `sha256:6045e5a60c9a925ff0eae25339f308b6a03231605002e7c787ce3f4c8dae2120` |
| APK-aware v4 fallback | `sha256:8030cb696cb02a4fb862d29224720d15f5f64f60c77bbf8f8d60e812faceffd7` |

Release-stage tests with the actual Linux inspectors and official fingerprint are separate from the macOS SDK tests. Verify the edge accepts an upload of the expected size and duration without body buffering or timeouts that exceed policy, routes the download path, and never caches the stable URL. Smoke test the public path, range behavior, release permissions and Android bootstrap against the pinned staging image using a synthetic signing key. No production APK should be published as part of code cutover.

Before production changes:

1. Verify the protected current WAL-consistent backups, including both SQLite databases, panel JSON and the APK directory if already present. Confirm isolated restore and sufficient disk space. Keep backup outside the deployment directory. [Privileged backup and restore procedure](auth-v4-release-blockers.md)
2. Confirm the official fingerprint, test the read-only Linux SDK mount and pin the APK-capable candidate and fallback digests. Render the updated production Compose privately. Apart from image, the inspector paths, fingerprint and read-only tool mount, preserve the live stack. The overlay does not alter push configuration, networks, data volumes or the enforcement flag. [Compose overlay](../../deploy/compose.apk-hosting.example.yaml)
3. Rehearse startup, v4 refresh and rollback using the live-shaped staging stack. Once approved, deploy only the API. Verify health, v4 schema and recoverable refresh, protected admin routes, push mode, announcement behavior and flag parity. A 404 for the unpublished stable endpoint is expected immediately after deployment. The admin must separately publish the verified official APK.
4. For rollback after publication use an APK-capable fallback that preserves the same persistent volume, the panel metadata and current v4 databases. Both locally packaged images contain the same APK code, so a shared application defect may require a forward fix. The existing authentication-v4 image can serve as a pre-publication emergency baseline, but it does not serve the APK route and should not be used once the permanent URL is in use. Never roll back to a pre-v4 database reader or restore old auth state over current sessions.

**Production deployment status:** stopped before modifying production. The current production image is the Authentication v4 build at `sha256:1202de7186fd91e379cabdd5df7a7978bdb7c51dc1a420dbd6e721ef4d3eb63f`. The unauthenticated health route returned 200 and the proposed APK path returned 404. The deploy account cannot read the protected databases and sudo needs the operator's password. No verified current backup or trusted official APK signer configuration was available. No APK was published and no production notification, announcement, VPN account, or enforcement setting was changed.
