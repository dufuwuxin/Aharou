#!/bin/sh
set -eu
PAYLOAD="${TAIXU_PLUGIN_PAYLOAD:?missing payload}"
TOOL="${TAIXU_TOOL_DIR:?missing plugin directory}"
DATA="${TAIXU_TOOL_DATA:?missing plugin data}"
VERSION=0.66.2
URL="https://github.com/jesseduffield/lazygit/releases/download/v$VERSION/lazygit_${VERSION}_linux_arm64.tar.gz"
SHA=79a3161eeb642f0473e23db6341f7baabd4a5933e921a9c1167c5d5c765c41a4
TMP="$DATA/download-staging"
command -v curl >/dev/null && command -v sha256sum >/dev/null && command -v tar >/dev/null || { echo 'Install curl, sha256sum and tar first' >&2; exit 127; }
mkdir -p "$TMP" "$TOOL/bin" "$TOOL/licenses"
trap 'rm -f "$TMP/lazygit.tar.gz.partial" "$TMP/lazygit.new" "$TMP/LICENSE.new"' EXIT HUP INT TERM
curl --fail --location --retry 2 --output "$TMP/lazygit.tar.gz.partial" "$URL"
printf '%s  %s\n' "$SHA" "$TMP/lazygit.tar.gz.partial" | sha256sum -c - >/dev/null
tar -tzf "$TMP/lazygit.tar.gz.partial" | grep -Fxq lazygit || { echo 'Pinned Lazygit archive entry missing' >&2; exit 1; }
tar -tzf "$TMP/lazygit.tar.gz.partial" | grep -Fxq LICENSE || { echo 'Pinned Lazygit license entry missing' >&2; exit 1; }
tar -xOzf "$TMP/lazygit.tar.gz.partial" lazygit > "$TMP/lazygit.new"
tar -xOzf "$TMP/lazygit.tar.gz.partial" LICENSE > "$TMP/LICENSE.new"
[ -s "$TMP/lazygit.new" ] && [ -s "$TMP/LICENSE.new" ] || { echo 'Lazygit payload/license missing' >&2; exit 1; }
chmod 755 "$TMP/lazygit.new"
"$TMP/lazygit.new" --version | grep -Fq "$VERSION"
# Publish only after the archive hash, license, and real ARM64 command all pass.
mv "$TMP/lazygit.new" "$TOOL/bin/lazygit"
mv "$TMP/LICENSE.new" "$TOOL/licenses/LICENSE"
