#!/usr/bin/env bash

set -euo pipefail

script_dir="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
results_script="$script_dir/checks/semgrep-results.py"
test_dir="$(mktemp -d)"
trap 'rm -rf -- "$test_dir"' EXIT

cat > "$test_dir/baseline.json" <<'EOF'
{
  "existing.rule": 1
}
EOF

cat > "$test_dir/within-baseline.json" <<'EOF'
{
  "results": [
    {"check_id": "existing.rule"}
  ]
}
EOF

cat > "$test_dir/regression.json" <<'EOF'
{
  "results": [
    {"check_id": "existing.rule"},
    {"check_id": "existing.rule"}
  ]
}
EOF

cat > "$test_dir/empty.json" <<'EOF'
{
  "results": []
}
EOF

cat > "$test_dir/new-finding.json" <<'EOF'
{
  "results": [
    {"check_id": "new.rule"}
  ]
}
EOF

cat > "$test_dir/results.sarif" <<'EOF'
{
  "version": "2.1.0",
  "runs": [
    {
      "results": [
        {"ruleId": "existing.rule", "message": {"text": "nosemgrep"}, "suppressions": [{"kind": "inSource"}]},
        {"ruleId": "existing.rule", "message": {"text": "baseline"}},
        {"ruleId": "existing.rule", "message": {"text": "regression"}},
        {"ruleId": "new.rule", "message": {"text": "new"}, "suppressions": []},
        {"ruleId": "new.rule", "message": {"text": "accepted"}, "suppressions": [{"kind": "external", "status": "accepted"}]},
        {"ruleId": "new.rule", "message": {"text": "rejected"}, "suppressions": [{"kind": "inSource", "status": "rejected"}]},
        {"ruleId": "new.rule", "message": {"text": "pending"}, "suppressions": [{"kind": "inSource", "status": "underReview"}]}
      ]
    }
  ]
}
EOF

python3 "$results_script" \
  check full "$test_dir/baseline.json" "$test_dir/within-baseline.json"

if python3 "$results_script" \
  check full "$test_dir/baseline.json" "$test_dir/regression.json"; then
  echo "full scans must fail when a rule exceeds its baseline" >&2
  exit 1
fi

python3 "$results_script" \
  check diff "$test_dir/baseline.json" "$test_dir/empty.json"

if python3 "$results_script" \
  check diff "$test_dir/baseline.json" "$test_dir/new-finding.json"; then
  echo "diff scans must fail on every returned finding" >&2
  exit 1
fi

python3 "$results_script" \
  filter full \
  "$test_dir/baseline.json" \
  "$test_dir/results.sarif" \
  "$test_dir/full-filtered.sarif"

jq -e '
  [.runs[].results[].message.text] == ["regression", "new", "rejected", "pending"]
' "$test_dir/full-filtered.sarif" > /dev/null

python3 "$results_script" \
  filter diff \
  "$test_dir/baseline.json" \
  "$test_dir/results.sarif" \
  "$test_dir/diff-filtered.sarif"

jq -e '
  [.runs[].results[].message.text] == ["baseline", "regression", "new", "rejected", "pending"]
' "$test_dir/diff-filtered.sarif" > /dev/null

python3 - "$results_script" "$test_dir" <<'PY'
import copy
import json
from pathlib import Path
import subprocess
import sys

script = Path(sys.argv[1])
root = Path(sys.argv[2]) / "android-policy"
root.mkdir()
manifest = root / "android/app/src/main/AndroidManifest.xml"
manifest.parent.mkdir(parents=True)
source = '''<manifest xmlns:android="http://schemas.android.com/apk/res/android">
    <application>
        <activity android:name=".MainActivity" android:exported="true">
            <intent-filter>
                <action android:name="android.intent.action.MAIN" />
                <category android:name="android.intent.category.LAUNCHER" />
            </intent-filter>
            <meta-data android:name="android.app.shortcuts" android:resource="@xml/shortcuts" />
        </activity>
        <service
            android:name=".entry.OkouNewChatTileService"
            android:exported="true"
            android:permission="android.permission.BIND_QUICK_SETTINGS_TILE">
            <intent-filter>
                <action android:name="android.service.quicksettings.action.QS_TILE" />
            </intent-filter>
        </service>
        <service
            android:name=".entry.OkouVoiceTileService"
            android:exported="true"
            android:permission="android.permission.BIND_QUICK_SETTINGS_TILE">
            <intent-filter>
                <action android:name="android.service.quicksettings.action.QS_TILE" />
            </intent-filter>
        </service>
        <receiver
            android:name=".widget.QuickCaptureWidgetProvider"
            android:exported="true">
            <intent-filter>
                <action android:name="android.appwidget.action.APPWIDGET_UPDATE" />
            </intent-filter>
            <meta-data
                android:name="android.appwidget.provider"
                android:resource="@xml/widget_quick_capture_info" />
        </receiver>
        <receiver
            android:name=".widget.StatusChatsWidgetProvider"
            android:exported="true">
            <intent-filter>
                <action android:name="android.appwidget.action.APPWIDGET_UPDATE" />
            </intent-filter>
            <meta-data
                android:name="android.appwidget.provider"
                android:resource="@xml/widget_status_chats_info" />
        </receiver>
        <service
            android:name=".widget.StatusChatsWidgetRemoteViewsService"
            android:exported="false"
            android:permission="android.permission.BIND_REMOTEVIEWS" />
        <activity android:name=".ConnectorAuthorizationCallbackActivity" android:exported="true">
            <intent-filter android:autoVerify="true">
                <action android:name="android.intent.action.VIEW" />
                <category android:name="android.intent.category.DEFAULT" />
                <category android:name="android.intent.category.BROWSABLE" />
                <data
                    android:host="app.okou.ai"
                    android:path="/native/connector-authorization"
                    android:scheme="https" />
            </intent-filter>
            <intent-filter>
                <action android:name="android.intent.action.VIEW" />
                <category android:name="android.intent.category.DEFAULT" />
                <category android:name="android.intent.category.BROWSABLE" />
                <data
                    android:host="connector-authorization"
                    android:scheme="ai.okou.android" />
            </intent-filter>
        </activity>
        <activity android:name=".ShareEntryActivity" android:exported="true">
            <intent-filter>
                <action android:name="android.intent.action.SEND" />
                <category android:name="android.intent.category.DEFAULT" />
                <data android:mimeType="*/*" />
            </intent-filter>
            <intent-filter>
                <action android:name="android.intent.action.SEND_MULTIPLE" />
                <category android:name="android.intent.category.DEFAULT" />
                <data android:mimeType="*/*" />
            </intent-filter>
        </activity>
        <activity android:name=".PrivateActivity" android:exported="false" />
    </application>
</manifest>
'''
manifest.write_text(source)
(root / "baseline.json").write_text("{}")
rule = "java.android.security.exported_activity.exported_activity"
service_rule = "java.android.security.exported_service.exported_service"
receiver_rule = "java.android.security.exported_receiver.exported_receiver"
finding = {
    "check_id": rule,
    "path": "android/app/src/main/AndroidManifest.xml",
    "start": {"line": 3},
    "end": {"line": 9},
}
new_chat_tile_finding = {
    "check_id": service_rule,
    "path": "android/app/src/main/AndroidManifest.xml",
    "start": {"line": 10},
    "end": {"line": 17},
}
voice_tile_finding = {
    "check_id": service_rule,
    "path": "android/app/src/main/AndroidManifest.xml",
    "start": {"line": 18},
    "end": {"line": 25},
}
quick_capture_finding = {
    "check_id": receiver_rule,
    "path": "android/app/src/main/AndroidManifest.xml",
    "start": {"line": 26},
    "end": {"line": 35},
}
status_chats_finding = {
    "check_id": receiver_rule,
    "path": "android/app/src/main/AndroidManifest.xml",
    "start": {"line": 36},
    "end": {"line": 45},
}
connector_callback_finding = {
    "check_id": rule,
    "path": "android/app/src/main/AndroidManifest.xml",
    "start": {"line": 50},
    "end": {"line": 68},
}
share_finding = {
    "check_id": rule,
    "path": "android/app/src/main/AndroidManifest.xml",
    "start": {"line": 69},
    "end": {"line": 80},
}
sarif_finding = {
    "ruleId": rule,
    "locations": [{"physicalLocation": {
        "artifactLocation": {"uri": finding["path"]},
        "region": {"startLine": 3, "endLine": 9},
    }}],
}
tile_sarif_finding = {
    "ruleId": service_rule,
    "locations": [{"physicalLocation": {
        "artifactLocation": {"uri": new_chat_tile_finding["path"]},
        "region": {"startLine": 10, "endLine": 17},
    }}],
}
widget_sarif_finding = {
    "ruleId": receiver_rule,
    "locations": [{"physicalLocation": {
        "artifactLocation": {"uri": quick_capture_finding["path"]},
        "region": {"startLine": 26, "endLine": 35},
    }}],
}
connector_callback_sarif_finding = {
    "ruleId": rule,
    "locations": [{"physicalLocation": {
        "artifactLocation": {"uri": connector_callback_finding["path"]},
        "region": {"startLine": 50, "endLine": 68},
    }}],
}
share_sarif_finding = {
    "ruleId": rule,
    "locations": [{"physicalLocation": {
        "artifactLocation": {"uri": share_finding["path"]},
        "region": {"startLine": 69, "endLine": 80},
    }}],
}


def run(*args, success=True):
    result = subprocess.run(
        ["python3", str(script), *args], cwd=root, text=True, capture_output=True
    )
    assert (result.returncode == 0) == success, result.stdout + result.stderr


def check(findings, success=True):
    (root / "results.json").write_text(json.dumps({"results": findings}))
    for mode in ("diff", "full"):
        run("check", mode, "baseline.json", "results.json", success=success)


check([
    finding,
    new_chat_tile_finding,
    voice_tile_finding,
    quick_capture_finding,
    status_chats_finding,
    connector_callback_finding,
    share_finding,
])
manifest.write_text('<!-- <activity android:name=".MainActivity" android:exported="true" /> -->\n' + source)
check([
    dict(finding, start={"line": 4}, end={"line": 10}),
    dict(new_chat_tile_finding, start={"line": 11}, end={"line": 18}),
    dict(voice_tile_finding, start={"line": 19}, end={"line": 26}),
    dict(quick_capture_finding, start={"line": 27}, end={"line": 36}),
    dict(status_chats_finding, start={"line": 37}, end={"line": 46}),
    dict(connector_callback_finding, start={"line": 51}, end={"line": 69}),
    dict(share_finding, start={"line": 70}, end={"line": 81}),
])
manifest.write_text(source)
for changed in (
    dict(finding, check_id="other.security.rule"),
    dict(finding, check_id=service_rule),
    dict(new_chat_tile_finding, check_id=rule),
    dict(quick_capture_finding, check_id=rule),
    dict(finding, path="other/AndroidManifest.xml"),
    dict(finding, start={"line": 81}, end={"line": 81}),
    dict(finding, start={}),
    dict(share_finding, start={"line": 68}, end={"line": 80}),
):
    check([changed], success=False)

# Both report formats must preserve unrelated findings, even in the same file.
outside = copy.deepcopy(sarif_finding)
outside["locations"][0]["physicalLocation"]["region"] = {"startLine": 81, "endLine": 81}
unrelated = {"ruleId": "other.security.rule", "message": {"text": "unreviewed"}}
for mode in ("diff", "full"):
    (root / "input.sarif").write_text(json.dumps({"runs": [{
        "results": [sarif_finding, tile_sarif_finding, widget_sarif_finding, connector_callback_sarif_finding, share_sarif_finding, outside, unrelated],
    }]}))
    run("filter", mode, "baseline.json", "input.sarif", "filtered.sarif")
    filtered = json.loads((root / "filtered.sarif").read_text())
    assert filtered["runs"][0]["results"] == [outside, unrelated]

mutations = (
    source.replace('android:exported="false"', 'android:exported="true"'),
    source.replace('<activity android:name=".PrivateActivity"', '<activity-alias android:name=".PrivateActivity"').replace('android:exported="false"', 'android:exported="true"'),
    source.replace('<activity android:name=".PrivateActivity"', '<receiver android:name=".PrivateReceiver"').replace('android:exported="false"', 'android:exported="true"'),
    source.replace('android:exported="true"', '', 1),
    source.replace('.MainActivity', '.UnreviewedActivity'),
    source.replace('.ShareEntryActivity', '.OtherShareActivity'),
    source.replace('.ConnectorAuthorizationCallbackActivity', '.OtherCallbackActivity'),
    source.replace('android:path="/native/connector-authorization"', 'android:pathPrefix="/"'),
    source.replace('android:host="app.okou.ai"', 'android:host="evil.example"'),
    source.replace('android:autoVerify="true"', ''),
    source.replace('android:scheme="ai.okou.android"', 'android:scheme="https"'),
    source.replace('@xml/shortcuts', '@xml/other_shortcuts'),
    source.replace('<meta-data android:name="android.app.shortcuts" android:resource="@xml/shortcuts" />', ''),
    source.replace('android.permission.BIND_QUICK_SETTINGS_TILE', 'android.permission.DUMP', 1),
    source.replace('android.service.quicksettings.action.QS_TILE', 'android.intent.action.VIEW', 1),
    source.replace('.entry.OkouVoiceTileService', '.entry.OtherTileService'),
    source.replace('@xml/widget_quick_capture_info', '@xml/other_widget'),
    source.replace('android.appwidget.action.APPWIDGET_UPDATE', 'android.intent.action.VIEW', 1),
    source.replace('android.permission.BIND_REMOTEVIEWS', 'android.permission.DUMP'),
    source.replace('android.intent.action.SEND_MULTIPLE', 'android.intent.action.VIEW'),
    source.replace('<data android:mimeType="*/*" />', '<data android:scheme="https" android:mimeType="*/*" />', 1),
    source.replace('<category android:name="android.intent.category.DEFAULT" />', '<category android:name="android.intent.category.BROWSABLE" />', 1),
    source.replace('            </intent-filter>', '                <data android:scheme="okou" />\n            </intent-filter>', 1),
    source.replace('            </intent-filter>', '            </intent-filter>\n            <intent-filter><action android:name="android.intent.action.VIEW" /></intent-filter>', 1),
    source.replace('android.intent.category.LAUNCHER', 'android.intent.category.BROWSABLE'),
)
for changed_source in mutations:
    manifest.write_text(changed_source)
    # The manifest guard fails even when Semgrep reports no finding.
    check([], success=False)
manifest.write_text(source)
overlay = root / "android/app/src/debug/AndroidManifest.xml"
overlay.parent.mkdir(parents=True)
overlay.write_text('<manifest xmlns:android="http://schemas.android.com/apk/res/android"><application><service android:name=".PublicService" android:exported="true" /></application></manifest>')
check([], success=False)
overlay.unlink()
nested = root / "android/core/database/src/main/AndroidManifest.xml"
nested.parent.mkdir(parents=True)
nested.write_text('<manifest xmlns:android="http://schemas.android.com/apk/res/android"><application><service android:name=".NestedPublicService" android:exported="true" /></application></manifest>')
check([], success=False)
nested.write_text('<manifest xmlns:android="http://schemas.android.com/apk/res/android"><application><receiver android:name=".ImplicitReceiver" /></application></manifest>')
check([], success=False)
nested.write_text('<manifest xmlns:android="http://schemas.android.com/apk/res/android"><application><service android:name=".PrivateService" android:exported="false" /></application></manifest>')
check([finding, share_finding])
nested_build = root / "android/core/database/build/intermediates/src/main/AndroidManifest.xml"
nested_build.parent.mkdir(parents=True)
nested_build.write_text('<manifest xmlns:android="http://schemas.android.com/apk/res/android"><application><activity android:name=".GeneratedPublicActivity" android:exported="true" /></application></manifest>')
check([finding, share_finding])
nested_link = root / "android/core/database/src/debug"
nested_link.symlink_to(nested.parent)
check([], success=False)
nested_link.unlink()
nested.unlink()
check([finding, share_finding])
manifest.unlink()
check([], success=False)
manifest.write_text(source)
print("Android public-entry audit: reviewed entries accepted; new components/routes/findings refused")
PY

echo "semgrep-results tests passed"
