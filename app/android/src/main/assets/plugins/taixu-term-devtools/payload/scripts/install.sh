#!/bin/sh
set -eu
PAYLOAD="${TAIXU_PLUGIN_PAYLOAD:?missing payload}"
TOOL="${TAIXU_TOOL_DIR:?missing plugin directory}"
DATA="${TAIXU_TOOL_DATA:?missing plugin data}"
TMP="$DATA/term-devtools-staging"
FX_VERSION=40.0.1
FX_SHA=90377fbdbe3a01f791032a289986867ff1f8fe20ce94b45f20ecb399f7b69411
FX_LICENSE_SHA=f2c369e1796dc84c37cf34a966033e8850e535567fde32ef74b672726ed61d23
BTOP_VERSION=1.4.8
BTOP_SHA=95328e26ab08f42033af26628e2d169206a5a420f35669ce17459ef85114c14c
BTOP_LICENSE_SHA=cfc7749b96f63bd31c3c42b5c471bf756814053e847c10f3eb003417bc523d30
command -v curl >/dev/null && command -v sha256sum >/dev/null && command -v tar >/dev/null || { echo 'term-devtools requires curl, sha256sum and tar' >&2; exit 127; }
mkdir -p "$TMP" "$TOOL/bin" "$TOOL/licenses" "$TMP/btop-extract"
trap 'rm -f "$TMP"/*.partial "$TMP"/*.new; rm -rf "$TMP/btop-extract"' EXIT HUP INT TERM
fetch() {
  curl --fail --location --retry 2 --output "$2.partial" "$1"
  printf '%s  %s\n' "$3" "$2.partial" | sha256sum -c - >/dev/null
  mv "$2.partial" "$2"
}
fetch "https://github.com/antonmedv/fx/releases/download/$FX_VERSION/fx_linux_arm64" "$TMP/fx" "$FX_SHA"
fetch "https://raw.githubusercontent.com/antonmedv/fx/$FX_VERSION/LICENSE" "$TMP/LICENSE-fx" "$FX_LICENSE_SHA"
fetch "https://github.com/aristocratos/btop/releases/download/v$BTOP_VERSION/btop-aarch64-unknown-linux-musl.tar.gz" "$TMP/btop.tar.gz" "$BTOP_SHA"
printf '%s  %s\n' "$BTOP_SHA" "$TMP/btop.tar.gz" | sha256sum -c - >/dev/null
for item in ./btop/bin/btop ./btop/LICENSE; do
  tar -tzf "$TMP/btop.tar.gz" | grep -Fxq "$item" || { echo "btop archive member missing: $item" >&2; exit 1; }
done
tar -xOzf "$TMP/btop.tar.gz" ./btop/bin/btop > "$TMP/btop-extract/btop"
tar -xOzf "$TMP/btop.tar.gz" ./btop/LICENSE > "$TMP/btop-extract/LICENSE-btop"
printf '%s  %s\n' "$BTOP_LICENSE_SHA" "$TMP/btop-extract/LICENSE-btop" | sha256sum -c - >/dev/null
[ -s "$TMP/fx" ] && [ -s "$TMP/LICENSE-fx" ] && [ -s "$TMP/btop-extract/btop" ] || { echo 'term-devtools files are incomplete' >&2; exit 1; }
chmod 755 "$TMP/fx" "$TMP/btop-extract/btop"
"$TMP/fx" --version | grep -Fq "$FX_VERSION"
"$TMP/btop-extract/btop" --version | grep -Fq "$BTOP_VERSION"
mv "$TMP/fx" "$TOOL/bin/fx.new"
mv "$TMP/btop-extract/btop" "$TOOL/bin/btop.new"
mv "$TMP/LICENSE-fx" "$TOOL/licenses/LICENSE-fx.new"
mv "$TMP/btop-extract/LICENSE-btop" "$TOOL/licenses/LICENSE-btop.new"
mv "$TOOL/bin/fx.new" "$TOOL/bin/fx"
mv "$TOOL/bin/btop.new" "$TOOL/bin/btop"
mv "$TOOL/licenses/LICENSE-fx.new" "$TOOL/licenses/LICENSE-fx"
mv "$TOOL/licenses/LICENSE-btop.new" "$TOOL/licenses/LICENSE-btop"
