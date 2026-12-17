#!/usr/bin/env python3
"""Build pinned, thin Aharou PROCESS packages for verified Taixu official plugins."""

import argparse
import hashlib
import json
import zipfile
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
SOURCE = ROOT / "app/android/src/main/assets/plugins"
PACKS = {
    "android-cli": "taixu-android-cli",
    "lazygit": "taixu-lazygit",
    "yazi": "taixu-yazi",
    "term-devtools": "taixu-term-devtools",
    "rtk-suite-offline": "taixu-rtk-suite-offline",
}


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--check", action="store_true", help="Check the APK assets exactly match their source package files")
    args = parser.parse_args()
    for name, directory in PACKS.items():
        folder = SOURCE / directory
        manifest = json.loads((folder / "manifest.json").read_bytes())
        payload = {
            path.relative_to(folder / "payload").as_posix(): path.read_bytes()
            for path in sorted((folder / "payload").rglob("*"))
            if path.is_file()
        }
        manifest["plugin"]["integrity"] = {
            name: hashlib.sha256(content).hexdigest()
            for name, content in sorted(payload.items())
        }
        manifest_bytes = (json.dumps(manifest, ensure_ascii=False, indent=2) + "\n").encode()
        target = SOURCE / f"{directory}.txplugin"
        members = {
            "manifest.json": manifest_bytes,
            **{f"payload/{path}": content for path, content in payload.items()},
        }
        if args.check:
            with zipfile.ZipFile(target) as archive:
                if sorted(archive.namelist()) != sorted(members):
                    raise SystemExit(f"{target.name}: member list does not match source payload")
                for member, content in members.items():
                    if archive.read(member) != content:
                        raise SystemExit(f"{target.name}: member bytes do not match {member}")
                if archive.testzip() is not None:
                    raise SystemExit(f"{target.name}: CRC check failed")
        else:
            with zipfile.ZipFile(target, "w") as archive:
                for member, content in sorted(members.items()):
                    info = zipfile.ZipInfo(member, (2026, 1, 1, 0, 0, 0))
                    info.compress_type = zipfile.ZIP_DEFLATED
                    info.external_attr = 0o100644 << 16
                    archive.writestr(info, content)
        digest = hashlib.sha256(target.read_bytes()).hexdigest()
        print(f"{target.name}: {target.stat().st_size} bytes sha256={digest}")


if __name__ == "__main__":
    main()
