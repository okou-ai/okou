#!/usr/bin/env bash
set -euo pipefail
scenario=$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)
bash android/scripts/capture-screenshot-scenario.sh "$scenario" \
  no-body-light.png working-light.png elapsed-light.png duration-light.png steps-light.png \
  continued-light.png success-static-light.png success-metrics-light.png expanded-light.png \
  failure-static-light.png failure-metrics-light.png stopped-static-light.png stopped-metrics-light.png \
  success-static-dark.png success-metrics-dark.png failure-static-dark.png failure-metrics-dark.png \
  stopped-static-dark.png stopped-metrics-dark.png
