#!/bin/sh
set -eu
TOOL="${TAIXU_TOOL_DIR:?missing plugin directory}"
[ -x "$TOOL/bin/fx" ] && [ -x "$TOOL/bin/btop" ] || { echo 'fx or btop command is missing' >&2; exit 1; }
[ -s "$TOOL/licenses/LICENSE-fx" ] && [ -s "$TOOL/licenses/LICENSE-btop" ] || { echo 'fx or btop license notice is missing' >&2; exit 1; }
"$TOOL/bin/fx" --version | grep -F '40.0.1'
"$TOOL/bin/btop" --version | grep -F '1.4.8'
