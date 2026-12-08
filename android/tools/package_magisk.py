#!/usr/bin/env python3
"""Build a reproducible Magisk privileged-system-app module.

SPDX-FileCopyrightText: 2026 PIR8 Software
SPDX-License-Identifier: GPL-3.0-only

The minimal Magisk installer shim follows the GPL-3.0-only BCP packaging
at commit 57977e5526b6ad3983d7db9c8a64236e6f1eff15.
"""

from __future__ import annotations

import argparse
import stat
import zipfile
from pathlib import Path

FIXED_TIME = (2026, 1, 1, 0, 0, 0)
UPDATE_BINARY = """#!/sbin/sh
umask 022
ui_print() { echo "$1"; }
require_new_magisk() {
  ui_print "Please install Magisk v20.4 or newer."
  exit 1
}
OUTFD=$2
ZIPFILE=$3
mount /data 2>/dev/null
[ -f /data/adb/magisk/util_functions.sh ] || require_new_magisk
. /data/adb/magisk/util_functions.sh
[ "$MAGISK_VER_CODE" -lt 20400 ] && require_new_magisk
install_module
exit 0
"""
UPDATER_SCRIPT = "#MAGISK\n"
REPOSITORY_ROOT = Path(__file__).resolve().parents[2]


def zip_info(name: str, executable: bool = False) -> zipfile.ZipInfo:
    info = zipfile.ZipInfo(name, FIXED_TIME)
    mode = stat.S_IFREG | (0o755 if executable else 0o644)
    info.external_attr = mode << 16
    info.compress_type = zipfile.ZIP_DEFLATED
    return info


def write_entry(
    archive: zipfile.ZipFile,
    name: str,
    data: bytes | str,
    *,
    executable: bool = False,
) -> None:
    payload = data.encode("utf-8") if isinstance(data, str) else data
    archive.writestr(zip_info(name, executable), payload)


def build_module(
    apk_path: Path,
    output_path: Path,
    *,
    version_name: str,
    version_code: int,
) -> None:
    if not apk_path.is_file():
        raise FileNotFoundError(f"APK not found: {apk_path}")
    if not version_name.strip():
        raise ValueError("version_name must not be blank")
    if version_code <= 0:
        raise ValueError("version_code must be positive")

    module_prop = "\n".join(
        [
            "id=agent-phonebooth",
            "name=Agent Phonebooth",
            f"version=v{version_name}",
            f"versionCode={version_code}",
            "author=PIR8 Software",
            "description=Privileged call-audio system app for Agent Phonebooth",
            "",
        ]
    )
    permissions = """<?xml version="1.0" encoding="utf-8"?>
<permissions>
    <privapp-permissions package="com.agentphone">
        <permission name="android.permission.CAPTURE_AUDIO_OUTPUT" />
        <permission name="android.permission.MODIFY_PHONE_STATE" />
    </privapp-permissions>
</permissions>
"""
    gpl_text = (REPOSITORY_ROOT / "LICENSES/GPL-3.0-only.txt").read_bytes()
    third_party_notices = (REPOSITORY_ROOT / "THIRD_PARTY_NOTICES.md").read_bytes()

    output_path.parent.mkdir(parents=True, exist_ok=True)
    with zipfile.ZipFile(output_path, "w") as archive:
        write_entry(archive, "module.prop", module_prop)
        write_entry(
            archive,
            "META-INF/com/google/android/update-binary",
            UPDATE_BINARY,
            executable=True,
        )
        write_entry(
            archive,
            "META-INF/com/google/android/updater-script",
            UPDATER_SCRIPT,
        )
        write_entry(
            archive,
            "system/etc/permissions/privapp-permissions-com.agentphone.xml",
            permissions,
        )
        write_entry(
            archive,
            "system/priv-app/com.agentphone/app.apk",
            apk_path.read_bytes(),
        )
        write_entry(archive, "LICENSES/GPL-3.0-only.txt", gpl_text)
        write_entry(archive, "THIRD_PARTY_NOTICES.md", third_party_notices)


def main() -> int:
    parser = argparse.ArgumentParser()
    parser.add_argument("--apk", type=Path, required=True)
    parser.add_argument("--output", type=Path, required=True)
    parser.add_argument("--version-name", required=True)
    parser.add_argument("--version-code", type=int, required=True)
    args = parser.parse_args()
    build_module(
        args.apk,
        args.output,
        version_name=args.version_name,
        version_code=args.version_code,
    )
    print(args.output.resolve())
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
