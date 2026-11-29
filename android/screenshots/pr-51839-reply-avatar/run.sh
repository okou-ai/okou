#!/usr/bin/env bash
set -euo pipefail
scenario=$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)
bash android/scripts/capture-screenshot-scenario.sh "$scenario" \
  01-running-before-reply.png 02-failed-before-reply.png 03-stopped-before-reply.png \
  04-running-with-reply.png 05-reduced-motion.png 06-failed-with-reply.png \
  07-stopped-with-reply.png 08-completed.png 09-history.png
