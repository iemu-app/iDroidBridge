#!/usr/bin/env python3
# SPDX-License-Identifier: GPL-2.0-or-later
"""Checks that each privileged overlay app allowlists its privileged permissions.

system_server refuses to finish booting when a privileged app asks for a
permission whose protection level includes "privileged" and the app's
privapp-permissions file does not list it, so the check runs before a build.
"""

import argparse
import pathlib
import re
import sys
import xml.etree.ElementTree as ET

ANDROID = "{http://schemas.android.com/apk/res/android}"
REPO_ROOT = pathlib.Path(__file__).resolve().parent.parent


def privileged_permissions(framework_manifest):
    levels = {}
    for element in ET.parse(framework_manifest).getroot().iter("permission"):
        name = element.get(ANDROID + "name")
        level = element.get(ANDROID + "protectionLevel", "")
        if name:
            levels.setdefault(name, set()).update(level.split("|"))
    return {name for name, level in levels.items() if "privileged" in level}


def privileged_apps(packages):
    for blueprint in sorted(packages.glob("*/Android.bp")):
        if re.search(r"^\s*privileged:\s*true\s*,", blueprint.read_text(), re.MULTILINE):
            yield blueprint.parent


def check(packages, framework_manifest):
    privileged = privileged_permissions(framework_manifest)
    problems = []
    for app in privileged_apps(packages):
        # A prebuilt package's allowlist is written from its APK, whose
        # compiled manifest this check does not read.
        if not (app / "AndroidManifest.xml").exists():
            continue
        manifest = ET.parse(app / "AndroidManifest.xml").getroot()
        package = manifest.get("package")
        asked = {e.get(ANDROID + "name") for e in manifest.iter("uses-permission")}
        allowlist = app / f"privapp_allowlist_{package}.xml"
        listed = set()
        if allowlist.exists():
            for entry in ET.parse(allowlist).getroot().iter("privapp-permissions"):
                if entry.get("package") == package:
                    listed |= {p.get("name") for p in entry.iter("permission")}
        for permission in sorted((asked & privileged) - listed):
            problems.append(f"{package}: {permission} is privileged but not in {allowlist.name}")
    return problems


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--aosp-source", required=True, type=pathlib.Path)
    parser.add_argument("--packages", type=pathlib.Path, default=REPO_ROOT / "overlay/packages")
    args = parser.parse_args()
    framework = args.aosp_source / "frameworks/base/core/res/AndroidManifest.xml"
    problems = check(args.packages, framework)
    for problem in problems:
        print(f"check-privapp-allowlist: {problem}", file=sys.stderr)
    return 1 if problems else 0


if __name__ == "__main__":
    sys.exit(main())
