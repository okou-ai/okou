#!/usr/bin/env bash
set -euo pipefail
scenario=$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)
bash android/scripts/capture-screenshot-scenario.sh "$scenario" \
  01-streaming-source.png 02-flowchart.png 03-expanded-source.png \
  04-single-image-fit.png 05-single-image-zoom.png 06-dark-sequence.png 07-invalid-source.png
