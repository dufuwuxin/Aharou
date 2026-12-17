#!/bin/sh
set -eu
TOOL="${TAIXU_TOOL_DIR:?missing plugin directory}"
DATA="${TAIXU_TOOL_DATA:?missing plugin data}"
LAUNCHER_SHA=c56de0230dbbea470f13f1bf8f4d983584248c401eb5365bbbde6555949954cf
CLI_SHA=72d8ab31a3d7bab92793c37c7a72b5c854c09027c7975120e2c1413df983bcb4
[ -x "$TOOL/bin/android" ] && [ -x "$TOOL/lib/android-launcher" ] || { echo 'Android CLI launcher is missing' >&2; exit 1; }
[ -x "$DATA/android-user-home/bin/android-cli" ] || { echo 'Google android-cli payload is missing' >&2; exit 1; }
if [ -d "$DATA/android-user-home/bin" ]; then
  for tool in adb fastboot; do
    [ ! -e "$DATA/android-user-home/bin/$tool" ] || { echo "Existing Android SDK command would be shadowed: $tool" >&2; exit 1; }
  done
fi
printf '%s  %s\n' "$LAUNCHER_SHA" "$TOOL/lib/android-launcher" "$CLI_SHA" "$DATA/android-user-home/bin/android-cli" | sha256sum -c - >/dev/null
"$TOOL/bin/android" --version
"$TOOL/bin/android" info | grep -q '^version:'
