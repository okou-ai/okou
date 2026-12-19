#!/usr/bin/env bash
set -euo pipefail
scenario_dir=$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)
capture_status=0
bash android/scripts/run-capture-scenario.sh "$scenario_dir" menu.png rules.png queue.png rejected.png manage.png large-dark.png wide.png empty.png || capture_status=$?
cd android
test_status=0
./gradlew --no-daemon --max-workers=2 --console=plain --continue \
    :core:api-workflows:test :core:realtime:testDebugUnitTest :feature:workflows:testDebugUnitTest || test_status=$?
python3 - <<'PY'
from pathlib import Path
from xml.etree import ElementTree
for module in ("core/api-workflows", "core/realtime", "feature/workflows"):
    results = list(Path(module, "build/test-results").glob("*/TEST-*.xml"))
    cases = [case for xml in results for case in ElementTree.parse(xml).findall("testcase")]
    print(module, len(cases), "tests", sum(c.find("skipped") is not None for c in cases), "skipped")
    for case in cases:
        for failure in case.findall("failure"):
            print(case.get("name"), (failure.text or "")[:1200])
PY
if [[ "$test_status" != 0 ]]; then exit "$test_status"; fi
exit "$capture_status"
