# Premium login-device limits

Premium accounts store a nullable `maxActiveDevices`. An absent or null value means unlimited. Admins can set it at account creation or edit it through `PUT /admin/api/users/{id}/login-device-limit`. The detail page lists authorized installations and legacy sessions separately, shows their last login or token refresh, and supports individual revocation. Admin changes and revocations are audited. Lowering the cap preserves existing authorizations and blocks new ones until capacity becomes available.

SQLite schema v3 adds the device cap, installation credential digest, last activity and revocation timestamps, and a unique account/installation index. The earlier finite VPN concurrency preferences remain in their original column and are displayed separately. Converting one into a device cap requires an explicit admin edit. Existing login tokens and password, quota, expiry and subscription data carry forward.

## Client protocol

Existing Android sends only username and password on login and only the refresh token on refresh and logout. The installation ID used for presence and the credential used for push enrollment are outside the account protocol. The current release can continue using its existing requests while `SPD_ENFORCE_LOGIN_DEVICE_LIMITS` is false or the account is unlimited.

The next client release needs to:

1. Generate 32 bytes with a secure random generator per installation, encode them as unpadded base64url, and persist the resulting 43-character `installationCredential` in encrypted, backup-excluded storage. Keep it through app restart, token expiry and logout. Treat it as a secret. A copied secret represents the same installation to the server.
2. Send `installationCredential` in the JSON body of `/v1/account/login`, `/v1/account/refresh` and `/v1/account/logout`. Use HTTPS and redact request bodies. Keep the existing bearer access token flow for `/me` and other authenticated requests.
3. Serialize login and refresh per installation, persist the newly rotated token pair together, and keep existing authorization through transient failures. After a lost rotation response, re-login using the same installation credential and account password to reuse the slot. Handle `ACCOUNT_DEVICE_LIMIT_REACHED` and `ACCOUNT_DEVICE_CLIENT_UPGRADE_REQUIRED` as 409 responses. A revoked installation cannot use its previous tokens or reauthorize with its revoked credential. An explicitly approved fresh enrollment needs a new credential, valid account credentials and an available slot.
4. For a legacy session during upgrade, explicitly log out that session with its legacy refresh token before signing in with an installation credential. Preserve the credentials required for an explicit logout retry until the server operation completes. If app data is lost or the final refresh token is unrecoverable, an administrator can revoke the stranded authorization.

The server serializes admission before reading the cap or counting slots. Access and refresh tokens must belong to a nonrevoked row. Modern slots survive refresh-token expiry and have no inactivity timeout. Explicit logout releases the slot with the current refresh token and matching installation credential, including after token expiry. A legacy session has no durable installation identity. After activation, an unexpired legacy session still counts against admission conservatively and can refresh, expire by its existing token policy, or be explicitly logged out or revoked. A legacy client cannot start a new login on a capped account after activation.

## VPN behavior

Saved Xray profiles can continue authenticating directly to PasarGuard/Xray after SPD logout or device revocation. Device-specific VPN credentials and enforcement and revocation at the VPN server would be required to invalidate only that device's cached access. Account-wide PasarGuard changes can affect other devices and are outside this implementation. See [the data-plane analysis](concurrent-connections.md).

## Deployment and rollback

1. Before a separately authorized rollout, back up and verify restoration of the Premium SQLite database, including the latest WAL contents, and retain the previous backend artifact. Rehearse migration from v2 with test credentials. Deploy v3 with the flag off. Verify old clients, new enrollment, the admin panel, and existing account entitlements in staging.
2. Release compatible clients and give legacy installations a migration window. Enable the flag only once capped accounts can use compatible clients. Use the same flag value on all backend replicas. Validate on selected capped accounts before configuring caps more broadly. The flag defaults off.
3. Disable the flag first to roll back admission without dropping authorizations or migrating storage. Keep the v3-compatible backend to preserve active tokens, audit data and revocations. The previous binary rejects v3. A binary downgrade requires a coordinated database recovery that accounts for all post-backup writes and potentially renewed or revoked credentials.
