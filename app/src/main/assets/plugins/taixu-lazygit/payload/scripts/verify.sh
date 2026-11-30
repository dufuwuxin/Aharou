#!/bin/sh
set -eu
TOOL="${TAIXU_TOOL_DIR:?missing plugin directory}"
[ -x "$TOOL/bin/lazygit" ] && [ -s "$TOOL/licenses/LICENSE" ] || { echo 'Lazygit or its MIT license is missing' >&2; exit 1; }
"$TOOL/bin/lazygit" --version | grep -F '0.66.2'
