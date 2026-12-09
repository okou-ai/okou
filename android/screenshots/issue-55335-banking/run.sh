#!/usr/bin/env bash
set -euo pipefail
scenario=$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)
bash android/scripts/capture-screenshot-scenario.sh "$scenario" banking-light.png banking-accounts.png banking-duration.png banking-active.png banking-revoke.png banking-dark.png banking-repair.png banking-narrow.png banking-compact.png banking-connect.png banking-pending.png banking-read-failed.png banking-unavailable.png
