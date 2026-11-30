#!/bin/sh
set -eu
PAYLOAD="${TAIXU_PLUGIN_PAYLOAD:?missing payload}"
TOOL="${TAIXU_TOOL_DIR:?missing plugin directory}"
DATA="${TAIXU_TOOL_DATA:?missing plugin data}"
VERSION=0.47.0
ARCHIVE_SHA=960ceb5f1f5f0b0939b32b5b1d41dec6d9a7113137b0703c68dca0d169a260fc
RTK_SHA=e440fc61077925d98fdea5c6bf817df2c3c85e6b96aea5d02659c2a6f42d93ce
LICENSE_SHA=4044ade9c21d8b084d3d16a03375cf3b7e166b946a327bb37a3fbbdb53287cfd
URL="https://github.com/rtk-ai/rtk/releases/download/v$VERSION/rtk-aarch64-unknown-linux-gnu.tar.gz"
TMP="$DATA/rtk-staging"
command -v curl >/dev/null && command -v sha256sum >/dev/null && command -v tar >/dev/null || { echo 'RTK requires curl, sha256sum and tar' >&2; exit 127; }
mkdir -p "$TMP" "$TOOL/bin" "$TOOL/licenses"
trap 'rm -f "$TMP"/*.partial "$TMP/rtk.new"' EXIT HUP INT TERM
curl --fail --location --retry 2 --output "$TMP/rtk.tar.gz.partial" "$URL"
printf '%s  %s\n' "$ARCHIVE_SHA" "$TMP/rtk.tar.gz.partial" | sha256sum -c - >/dev/null
tar -tzf "$TMP/rtk.tar.gz.partial" | grep -Fxq rtk || { echo 'Pinned RTK release executable missing' >&2; exit 1; }
tar -xOzf "$TMP/rtk.tar.gz.partial" rtk > "$TMP/rtk.new"
printf '%s  %s\n' "$RTK_SHA" "$TMP/rtk.new" | sha256sum -c - >/dev/null
[ -s "$PAYLOAD/licenses/LICENSE.apache-2.0" ] || { echo 'Apache-2.0 license text missing' >&2; exit 1; }
printf '%s  %s\n' "$LICENSE_SHA" "$PAYLOAD/licenses/LICENSE.apache-2.0" | sha256sum -c - >/dev/null
chmod 755 "$TMP/rtk.new"
"$TMP/rtk.new" --version | grep -Fq "$VERSION"
mv "$TMP/rtk.new" "$TOOL/bin/rtk"
cp "$PAYLOAD/licenses/LICENSE.apache-2.0" "$TOOL/licenses/LICENSE.apache-2.0"
