# Freemium native PasarGuard preparation — 12 December 2026

## Installed system and access inspected

A read-only inspection using the existing SPD integration authenticated successfully
and `GET /api/system` reported **5.6.0**. The previous SPD adapter documentation
references 5.4.1; it is not evidence that the installed panel is still 5.4.1.
The 5.6.0 upstream tag resolves to `2b75db15cb0019a00252c59f9d1c34e6082a121f`.
The deployed panel's exact image/source digest was not available through this account.

The existing SPD administrator is **not an owner**. User read/update permissions
are OWN scope. It cannot create/read full groups, create/update templates, or
administer roles. Eight existing templates were readable, none Freemium-specific.
Full group listing returned 403, so absence of a Freemium group is not asserted.
No existing users, groups, templates, roles, nodes or subscriptions were modified.
Normal authentication and read requests were the only live PasarGuard operations.
No installation, deploy, worker or reverse-proxy change was performed.

## Native authority, not a second traffic meter

`NativeFreemiumPasarGuard.kt` reuses `HttpPasarGuard` and its bounded authenticated
transport, subscription normalization and existing Xray profile validation.

- A different administrator, a new `SPD_Freemium` group and two native templates
  are mandatory. Group IDs cannot overlap the configured Premium groups.
- Native temporary template: 120 seconds, **20,000,000 bytes**, active, `no_reset`.
- Native rewarded template: 1,800 seconds, **250,000,000 bytes**, active, `no_reset`.
- Both templates have `reset_usages=false`, no username rewriting and no protocol
  settings override. Do not copy Premium credentials or change Premium membership.
- Users are created using `POST /api/user/from_template`, owned by the restricted
  Freemium administrator, with an `fm_` username and a session-specific marker.
- Native `data_limit`, `expire`, `status` and `used_traffic` are authoritative.
  SPD stores only observed aggregate usage, session ownership, idempotent target
  state, one-time reward transactions and anti-abuse daily *grant* budgets. It does
  not inspect packets, meter browsing traffic or accept client counters as authority.
- Reward activation uses `PUT /api/user/by-id/{id}` with an absolute expiry and
  cumulative `data_limit = observed used_traffic + reward allowance`. It never resets
  used traffic, changes proxy credentials/groups, revokes subscriptions or resets a core.
  Replaying an outbox target cannot add another allowance or move its expiry.
- Applying a relative-duration rewarded template repeatedly would move its expiry;
  applying its fixed cumulative byte ceiling could shrink an already used session.
  Therefore the template is validated as the native policy blueprint, then an absolute
  native user modification applies the verified reward to the existing credential.

The runtime verifies OWN user scopes, exact allowed group/template IDs, non-owner
status, bounded native role limits, no privileged resource writes, and no reset/revoke/
owner-change/next-plan permissions. It checks group/template state before granting.
Enable/quota settings are checked against native templates before saving an enabled
configuration; disabling remains possible without an active template. Read-only
native configuration checks are cached for at most 30 seconds. Quotas/templates
must be coordinated by the operator; an inconsistent configuration fails closed.

## Prepared configuration; not applied

Use `deploy/freemium/pasarguard.inventory.example.json` and the offline renderer:

```sh
python3 tools/prepare_freemium_pasarguard.py \
  --inventory /protected/freemium-inventory.json \
  --output /protected/freemium-native-drafts
```

This renderer never contacts a server. It outputs five disabled drafts: group,
temporary template, rewarded template, restricted role and administrator. Native
IDs are returned by PasarGuard and must be supplied; unresolved references remain
explicit `${...}` strings and are **not executable request bodies**. The administrator
password is a protected-file placeholder, never a generated/committed credential.

An owner can create only the new group using approved existing inbound tags, create
the two disabled templates referencing its returned ID, create the restricted role
with those returned IDs, then create the dedicated administrator with that role.
The new role permits own-user create/read/update and read-only access to the allowed
group/templates. Other resources and usage reset/subscription revocation are denied.
`require_template=false` is intentional: native absolute user PUT must remain usable;
allowed template IDs and group IDs still restrict resource access.

The prepared native limits are 5,000 total owned users, 5 GB cumulative user quota,
and 1,800 seconds maximum expiry from now. The 5 GB ceiling allows consumed bytes to
remain cumulative across renewals at the default daily limits. It is not a new 5 GB
reward. More permissive SPD quota settings require an explicit owner review of the
role and templates first. Configure per-Freemium expired-account cleanup with native
PasarGuard facilities; do not change global/Premium cleanup policies automatically.

The disabled drafts are additionally rendered locally at
`/Users/busnet/Downloads/spd-freemium-native-20261212/disabled-native-drafts`, with an
unresolved inbound tag and IDs. They were not submitted to the live panel.

## What the operator must supply

1. Owner-approved existing VLESS/REALITY inbound tag(s) and the new group ID. Groups
   may reference existing inbounds without editing the Premium group or its users.
2. The two assigned template IDs and restricted role ID. The owner can apply the drafts
   personally; providing owner credentials to the application is unnecessary.
3. A protected reference for the dedicated Freemium administrator username/password,
   plus the panel HTTPS origin. Never reuse the Premium administrator credentials.
4. An authorized non-production panel/node environment for live enforcement and
   uninterrupted-transfer tests. Existing production Premium users are not fixtures.
5. For actual Google reward E2E: a separate Rewarded Ad Unit, reward item `freemium`,
   reward amount `1`, and SSV callback configuration. Google verification public keys
   are fetched from Google's fixed HTTPS endpoint; no invented signing key is used.

Backend variables are documented in `.env.example`, including the separate database,
PG origin/credentials/groups, native template IDs, and numeric SSV ad-unit suffix.
The runtime is absent when `FREEMIUM_DATABASE_PATH` is unset and disabled by default
when configured. The release Android Rewarded Ad Unit is empty by default.

## Verification and material limits

Local automated tests verify template creation request shape, isolation rejection,
absolute quota/expiry updates, unchanged traffic usage, absence of credential/group
changes in reward PUTs, durable retry, owner checks, daily grant limits and signed
SSV tamper/replay/expiry protection. These are **loopback/synthetic contract tests**,
not live PasarGuard or real Google reward callbacks.

Official 5.6.0 `UserOperation._apply_modified_user` compares `node_payload_signature`
before and after modification and skips node updates if it is unchanged. The native
signature contains credentials, effective inbounds and status; quota/expiry changes
while active need not fan out. This supports upgrade without restarting the client
TUN, but the live installed-node behavior still requires measurement.

Native expiration and traffic limiting are scheduled. Upstream 5.6.0 defaults are
`JOB_RECORD_USER_USAGES_INTERVAL=10` seconds and `JOB_REVIEW_USERS_INTERVAL=30` seconds.
These are **upstream defaults, not verified live settings**. They imply observation
and enforcement lag; native quota configuration is not proof of an exact per-byte
or sub-second cut-off. Node transport/removal behavior and queued work also matter.
Do not advertise hard precision or certify ongoing-stream cutoff from API readback.

**Not run / release blockers:** live 120-second expiry, 20 MB/250 MB traffic exhaustion,
ongoing TCP-stream cutoff, native usage correlation, a real signed Google callback,
and active-tunnel continuity while granting reward. These need the isolated native
configuration/access above. Do not deploy or enable Freemium until they pass.

## Official sources

- https://docs.pasarguard.org/en/panel/groups/
- https://docs.pasarguard.org/en/panel/user_template/
- https://github.com/PasarGuard/panel/blob/2b75db15cb0019a00252c59f9d1c34e6082a121f/app/models/admin_role.py
- https://github.com/PasarGuard/panel/blob/2b75db15cb0019a00252c59f9d1c34e6082a121f/app/operation/user.py
- https://github.com/PasarGuard/panel/blob/2b75db15cb0019a00252c59f9d1c34e6082a121f/app/node/user.py
- https://github.com/PasarGuard/panel/blob/2b75db15cb0019a00252c59f9d1c34e6082a121f/app/jobs/review_users.py
- https://github.com/PasarGuard/panel/blob/2b75db15cb0019a00252c59f9d1c34e6082a121f/config.py
