#!/usr/bin/env bash
set -euo pipefail
cd "$(dirname "$0")/.."

# Release TypeScript's inferred types between the largest groups.
lint_state_returns() {
  node --max-old-space-size=3072 ../../scripts/lint-state-returns.mjs "$@"
}

lint_state_returns 'src/signals/routes/**/*.{ts,tsx}'
lint_state_returns 'src/signals/services/**/*.{ts,tsx}'
lint_state_returns 'src/**/*.{ts,tsx}' 'src/signals/routes/**' 'src/signals/services/**'
