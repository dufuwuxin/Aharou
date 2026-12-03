#!/bin/sh
set -eu
PAYLOAD="${TAIXU_PLUGIN_PAYLOAD:?missing payload}"
TOOL="${TAIXU_TOOL_DIR:?missing plugin directory}"
DATA="${TAIXU_TOOL_DATA:?missing plugin data}"
ARCHIVE="$DATA/yazi-aarch64-unknown-linux-musl.zip"
STAGE="$DATA/yazi-staging"
URL="https://github.com/sxyazi/yazi/releases/download/v26.9.1/yazi-aarch64-unknown-linux-musl.zip"
SHA=dd569daecaae914185f295634109295ccd25c1b42b02eb89a74f651970024f2e
command -v curl >/dev/null && command -v sha256sum >/dev/null || { echo 'Yazi requires curl and sha256sum' >&2; exit 127; }
if ! command -v python3 >/dev/null 2>&1; then
  LIB="$HOME/.aicode/lib/env-common.sh"
  [ -r "$LIB" ] || { echo 'Yazi needs Python 3, but the Aharou package-manager helper is unavailable' >&2; exit 127; }
  . "$LIB"
  detect_pmgr
  pkg_add python3 || { echo 'Unable to install Python 3 in the selected container' >&2; exit 127; }
fi
mkdir -p "$TOOL/bin" "$TOOL/licenses" "$STAGE"
trap 'rm -f "$ARCHIVE.partial"; rm -rf "$STAGE"' EXIT HUP INT TERM
curl --fail --location --retry 2 --output "$ARCHIVE.partial" "$URL"
printf '%s  %s\n' "$SHA" "$ARCHIVE.partial" | sha256sum -c - >/dev/null
python3 - "$ARCHIVE.partial" "$STAGE" <<'PY'
from pathlib import Path
import stat
import sys
import zipfile

archive, staging = Path(sys.argv[1]), Path(sys.argv[2])
root = "yazi-aarch64-unknown-linux-musl/"
with zipfile.ZipFile(archive) as z:
    members = {}
    for info in z.infolist():
        if info.is_dir():
            continue
        relative = info.filename.removeprefix(root)
        if info.filename != root + relative or relative not in {"yazi", "ya", "LICENSE"}:
            continue
        if (info.external_attr >> 16) & 0o170000 == stat.S_IFLNK or info.file_size > 64 * 1024 * 1024:
            raise SystemExit("Invalid Yazi release entry")
        members[relative] = info
    if set(members) != {"yazi", "ya", "LICENSE"}:
        raise SystemExit("Yazi release archive lacks required binaries or license")
    for name, info in members.items():
        target = staging / name
        target.write_bytes(z.read(info))
        if not target.is_file() or target.stat().st_size != info.file_size:
            raise SystemExit(f"Yazi release entry size mismatch: {name}")
PY
[ -s "$STAGE/yazi" ] && [ -s "$STAGE/ya" ] && [ -s "$STAGE/LICENSE" ] || { echo 'Yazi release archive is incomplete' >&2; exit 1; }
chmod 755 "$STAGE/yazi" "$STAGE/ya"
"$STAGE/yazi" --version | grep -Fq '26.9.1'
"$STAGE/ya" --version | grep -Fq '26.9.1'
mv "$STAGE/yazi" "$TOOL/bin/yazi"
mv "$STAGE/ya" "$TOOL/bin/ya"
mv "$STAGE/LICENSE" "$TOOL/licenses/LICENSE"
mv "$ARCHIVE.partial" "$ARCHIVE"
