#!/usr/bin/env python3
"""OPTIONAL historical isolation drafts; not required by the current Freemium runtime.
Render native PasarGuard 5.6.0 request drafts. No network access or provisioning.
IDs are returned by PasarGuard/entered by an owner, never guessed or auto-reused.
"""
import argparse
import json
import os
from pathlib import Path


def drafts(inventory):
    if inventory.get("pasarguard_version") != "5.6.0":
        raise ValueError("Revalidate the native schema for the installed version")
    tags = inventory.get("freemium_inbound_tags", [])
    if not tags or len(tags) > 50 or not all(isinstance(t, str) and 0 < len(t) <= 128 and not any(ord(c) < 32 for c in t) for t in tags):
        raise ValueError("Supply owner-approved existing inbound tags; no inbound/core is created")
    group = inventory.get("freemium_group_id")
    temporary = inventory.get("temporary_template_id")
    rewarded = inventory.get("rewarded_template_id")
    role = inventory.get("freemium_role_id")
    for value in (group, temporary, rewarded, role):
        if value is not None and (type(value) is not int or value <= 0):
            raise ValueError("Native IDs must be positive integers or unresolved null")
    if group is not None and group in inventory.get("premium_group_ids", []):
        raise ValueError("Freemium must not reuse a Premium group")
    if temporary is not None and temporary == rewarded:
        raise ValueError("Temporary and rewarded templates must be distinct")
    group_ref = group if group is not None else "${NEW_FREEMIUM_GROUP_ID}"
    templates = []
    for name, seconds, size in [("SPD_Freemium_Temporary", 120, 20_000_000), ("SPD_Freemium_Rewarded", 1800, 250_000_000)]:
        templates.append({"name": name, "group_ids": [group_ref], "data_limit": size,
                          "expire_duration": seconds, "status": "active", "reset_usages": False,
                          "data_limit_reset_strategy": "no_reset", "is_disabled": True,
                          "username_prefix": None, "username_suffix": None, "extra_settings": None})
    restricted_role = {
        "name": "SPD_Freemium_Runtime",
        "permissions": {
            "users": {"create": True, "read": {"scope": 1}, "read_simple": {"scope": 1}, "update": {"scope": 1},
                      "delete": None, "reset_usage": None, "revoke_sub": None, "set_owner": None, "activate_next_plan": None},
            "groups": {"read": True, "read_simple": True},
            "templates": {"read": True, "read_simple": True}
        },
        "access": {"require_template": False, "allowed_group_ids": [group_ref],
                   "allowed_template_ids": [temporary or "${TEMPORARY_TEMPLATE_ID}", rewarded or "${REWARDED_TEMPLATE_ID}"]},
        "limits": {"max_users": 5000, "data_limit_min": 1, "data_limit_max": 5_000_000_000, "expire_max": 1800},
        "features": {"can_use_reset_strategy": False, "can_use_next_plan": False},
        "disconnect_users_when_limited": True, "disconnect_users_when_disabled": True,
        "disabled_when_limited": True
    }
    username = inventory.get("freemium_admin_username", "spd_freemium")
    if not isinstance(username, str) or not __import__('re').fullmatch(r'[a-z0-9_]{3,32}', username):
        raise ValueError("Invalid dedicated administrator username")
    return {
        "group.create.json": {"name": "SPD_Freemium", "inbound_tags": list(dict.fromkeys(tags)), "is_disabled": True},
        "temporary-template.create.json": templates[0],
        "rewarded-template.create.json": templates[1],
        "role.create.json": restricted_role,
        "admin.create.json": {"username": username, "password": "${READ_FROM_PROTECTED_SECRET_FILE}",
                              "role_id": role or "${FREEMIUM_ROLE_ID}", "status": "disabled"},
    }


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--inventory", type=Path, required=True)
    parser.add_argument("--output", type=Path, required=True)
    args = parser.parse_args()
    result = drafts(json.loads(args.inventory.read_text()))
    os.umask(0o077)
    args.output.mkdir(mode=0o700, parents=True, exist_ok=False)
    for name, body in result.items():
        (args.output / name).write_text(json.dumps(body, indent=2) + "\n")
    (args.output / "NOT_APPLIED.txt").write_text("Offline drafts only. Resolve symbolic IDs and protected password before use. Objects are disabled. No request was sent.\n")
    print("Prepared five disabled native configuration drafts; no network requests sent.")


if __name__ == "__main__":
    main()
