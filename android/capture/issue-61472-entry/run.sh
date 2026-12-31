#!/usr/bin/env bash
set -euo pipefail
scenario_dir=$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)
# Compile the comparison host in Debug only. Check its exact original blob before namespacing it.
source_file=android/core/ui/src/main/kotlin/ai/okou/android/OkouNavDisplay.kt
baseline="$scenario_dir/before.patch"
debug_dir=android/core/ui/src/debug/kotlin/ai/okou/android/entrybaseline
mkdir -p "$debug_dir"
copy="$debug_dir/Before.kt"
test ! -e "$copy"
test "$(patch --batch -s -o - "$source_file" < "$baseline" | git hash-object --stdin)" = 7d2e5a3ae03fc6273702f41f4de491708c8ed4fe
trap 'rm -f "$copy"' EXIT
patch --batch -s -o - "$source_file" < "$baseline" |
    sed -e 's/^package ai.okou.android$/package ai.okou.android.entrybaseline\n\nimport ai.okou.android.*/' \
        -e '/^internal val LocalOkouSceneLifecycleOwner =/d' > "$copy"
bash android/scripts/run-capture-scenario.sh "$scenario_dir" entry.mp4 settled.png
