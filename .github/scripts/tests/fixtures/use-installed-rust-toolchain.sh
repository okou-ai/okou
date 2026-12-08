#!/usr/bin/env bash

# Cargo fixture workspaces only need an installed Rust toolchain for metadata
# and lockfiles. Honor an explicit selection from the caller.
use_installed_fixture_rust_toolchain() {
  if [[ -n "${RUSTUP_TOOLCHAIN:-}" ]] || ! command -v rustup >/dev/null 2>&1; then
    return 0
  fi

  local installed_toolchain
  installed_toolchain="$(
    # Even listing toolchains in the checkout can synchronize its override.
    cd / && rustup toolchain list 2>/dev/null | awk '
      /no installed/ || NF == 0 { next }
      /\([^)]*default[^)]*\)/ && !preferred { preferred = $1 }
      !fallback { fallback = $1 }
      END { if (preferred != "") print preferred; else if (fallback != "") print fallback }
    '
  )"
  if [[ -n "$installed_toolchain" ]]; then
    export RUSTUP_TOOLCHAIN="$installed_toolchain"
  fi
}
