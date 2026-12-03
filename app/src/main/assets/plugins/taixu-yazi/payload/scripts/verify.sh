#!/bin/sh
set -eu
TOOL="${TAIXU_TOOL_DIR:?missing plugin directory}"
[ -x "$TOOL/bin/yazi" ] && [ -x "$TOOL/bin/ya" ] && [ -s "$TOOL/licenses/LICENSE" ] || { echo 'Yazi binaries or its MIT license are missing' >&2; exit 1; }
"$TOOL/bin/yazi" --version | grep -F '26.9.1'
"$TOOL/bin/ya" --version | grep -F '26.9.1'
