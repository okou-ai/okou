#!/usr/bin/env bash
# The release job has both Developer ID signatures. Do not load a job or
# contact a real account on the signing runner.
set -euo pipefail
export HOME
HOME=$(mktemp -d "$RUNNER_TEMP/node-launch.XXXXXX")
HOME=$(cd "$HOME" && pwd -P)
cp "$1" "$HOME/okou-node"
"$HOME/okou-node" install --no-start --name 'Test & Verify'
plist="$HOME/Library/LaunchAgents/ai.okou.node.plist"
host="$HOME/Okou Node.app/Contents/MacOS/okou-node"
python3 - "$plist" "$host" <<'PY'
import plistlib
import sys
from pathlib import Path

plist = plistlib.loads(Path(sys.argv[1]).read_bytes())
assert plist["ProgramArguments"] == [sys.argv[2], "run", "--name", "Test & Verify", "--service"], plist
PY
# Reach the normal enrollment check through the same signed entry as launchd.
if OKOU_NODE_CONFIG="$HOME/empty.json" "$host" run --service 2>"$HOME/result"; then
  exit 1
fi
# The prompt is localized and the executable may be a quoted path.
grep -E "okou-node'? login$" "$HOME/result"

# A different executable beside the signed app must never run as its updater.
mv "$HOME/okou-node" "$HOME/release-cli"
printf '#!/bin/sh\nexit 0\n' > "$HOME/okou-node"
chmod 755 "$HOME/okou-node"
if OKOU_NODE_CONFIG="$HOME/empty.json" "$host" run --service 2>"$HOME/result"; then
  exit 1
fi
grep -F 'Invalid Okou Node CLI signature' "$HOME/result"
