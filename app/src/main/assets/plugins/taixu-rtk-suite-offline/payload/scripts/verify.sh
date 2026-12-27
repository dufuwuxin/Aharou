#!/bin/sh
set -eu
TOOL="${TAIXU_TOOL_DIR:?missing plugin directory}"
[ -x "$TOOL/bin/rtk" ] && [ -s "$TOOL/licenses/LICENSE.apache-2.0" ] || { echo 'RTK executable or Apache-2.0 license is missing' >&2; exit 1; }
"$TOOL/bin/rtk" --version | grep -F '0.47.0'
