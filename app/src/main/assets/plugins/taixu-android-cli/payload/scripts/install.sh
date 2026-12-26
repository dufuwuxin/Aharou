#!/bin/sh
set -eu
PAYLOAD="${TAIXU_PLUGIN_PAYLOAD:?missing payload}"
ROOT="${TAIXU_TOOL_DATA:?missing plugin data}"
TOOL="${TAIXU_TOOL_DIR:?missing plugin directory}"
VERSION=1.0.16625370
BASE="https://dl.google.com/android/cli/$VERSION/linux_arm64"
LAUNCHER_SHA=c56de0230dbbea470f13f1bf8f4d983584248c401eb5365bbbde6555949954cf
CLI_SHA=72d8ab31a3d7bab92793c37c7a72b5c854c09027c7975120e2c1413df983bcb4
TMP="$ROOT/download-staging"
need() { command -v "$1" >/dev/null 2>&1 || { echo "missing dependency: $1" >&2; exit 127; }; }
sha() { printf '%s  %s\n' "$1" "$2" | sha256sum -c - >/dev/null; }
need curl; need sha256sum; need od; need tr; need getconf
libc=$(getconf GNU_LIBC_VERSION 2>/dev/null || true)
case "$libc" in
  glibc\ *) libc=${libc#glibc } ;;
  *) echo 'Google Android CLI requires glibc >= 2.25; this Aharou container does not report glibc' >&2; exit 1 ;;
esac
set -- $libc
major=${1%%.*}; minor=${1#*.}
if [ "$major" -lt 2 ] || { [ "$major" -eq 2 ] && [ "${minor%%.*}" -lt 25 ]; }; then
  echo "Google Android CLI requires glibc >= 2.25; found $libc" >&2
  exit 1
fi
mkdir -p "$TMP" "$ROOT/android-user-home/bin" "$TOOL/bin" "$TOOL/lib"
if [ -e "$ROOT/android-user-home/bin/android-cli" ] &&
   [ "$(sha256sum "$ROOT/android-user-home/bin/android-cli" | cut -d' ' -f1)" != "$CLI_SHA" ]; then
  echo 'An existing user-provided android-cli differs from the pinned Google release; refusing to replace it.' >&2
  exit 1
fi
if [ -e "$TOOL/lib/android-launcher" ] &&
   [ "$(sha256sum "$TOOL/lib/android-launcher" | cut -d' ' -f1)" != "$LAUNCHER_SHA" ]; then
  echo 'An existing user-modified Android launcher was found; refusing to replace it.' >&2
  exit 1
fi
cleanup() { rm -f "$TMP/android-launcher.partial" "$TMP/android-cli.partial"; }
trap cleanup EXIT HUP INT TERM
curl --fail --location --retry 2 --output "$TMP/android-launcher.partial" "$BASE/android"
curl --fail --location --retry 2 --output "$TMP/android-cli.partial" "$BASE/android-cli"
sha "$LAUNCHER_SHA" "$TMP/android-launcher.partial"
sha "$CLI_SHA" "$TMP/android-cli.partial"
aarch64() {
  [ "$(od -An -t x1 -N 4 "$1" | tr -d ' \n')" = 7f454c46 ] &&
  [ "$(od -An -t x1 -j 18 -N 2 "$1" | tr -d ' \n')" = b700 ]
}
aarch64 "$TMP/android-launcher.partial" || { echo 'Google launcher is not ELF64 AArch64' >&2; exit 1; }
aarch64 "$TMP/android-cli.partial" || { echo 'Google Android CLI is not ELF64 AArch64' >&2; exit 1; }
chmod 755 "$TMP/android-launcher.partial" "$TMP/android-cli.partial"
# On update, keep the last working pair until both verified downloads have arrived.
mv "$TMP/android-launcher.partial" "$TOOL/lib/android-launcher.new"
mv "$TMP/android-cli.partial" "$ROOT/android-user-home/bin/android-cli.new"
# Same-filesystem renames avoid replacing a working individual tool with a partial download.
if ! mv "$TOOL/lib/android-launcher.new" "$TOOL/lib/android-launcher"; then
  mv "$TOOL/lib/android-launcher.new" "$TOOL/lib/android-launcher"
fi
if ! mv "$ROOT/android-user-home/bin/android-cli.new" "$ROOT/android-user-home/bin/android-cli"; then
  mv "$ROOT/android-user-home/bin/android-cli.new" "$ROOT/android-user-home/bin/android-cli"
fi
cat > "$TOOL/bin/android" <<'WRAPPER'
#!/bin/sh
set -eu
SCRIPT_DIR=$(CDPATH= cd -- "$(dirname -- "$0")" && pwd -P)
TOOL="${TAIXU_TOOL_DIR:-$(CDPATH= cd -- "$SCRIPT_DIR/.." && pwd -P)}"
DATA="${TAIXU_TOOL_DATA:-$TOOL/data}"
[ -x "$TOOL/lib/android-launcher" ] || { echo 'Android CLI plugin is not installed' >&2; exit 127; }
export ANDROID_USER_HOME="${ANDROID_USER_HOME:-$DATA/android-user-home}"
mkdir -p "$ANDROID_USER_HOME"
case " $* " in *" --no-metrics "*) ;; *) set -- --no-metrics "$@" ;; esac
exec "$TOOL/lib/android-launcher" "$@"
WRAPPER
chmod 755 "$TOOL/bin/android"
"$TOOL/bin/android" --version
[ -d "$ROOT/android-user-home/cli/bundles" ] || { echo 'Android CLI self-extraction did not complete' >&2; exit 1; }
[ "$(sha256sum "$TOOL/lib/android-launcher" | cut -d' ' -f1)" = "$LAUNCHER_SHA" ] ||
  install -m 755 "$TOOL/lib/android-launcher" "$PAYLOAD/google-android-launcher"
[ "$(sha256sum "$ROOT/android-user-home/bin/android-cli" | cut -d' ' -f1)" = "$CLI_SHA" ] ||
  install -m 755 "$ROOT/android-user-home/bin/android-cli" "$PAYLOAD/google-android-cli"
