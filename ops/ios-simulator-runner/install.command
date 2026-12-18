#!/bin/bash
# Run from a trusted kit as the logged-in CI user. Never run the runner with sudo.
set -euo pipefail
umask 077
export PATH=/usr/bin:/bin:/usr/sbin:/sbin
kit="$(cd "$(dirname "$0")" && pwd)"
tools="$HOME/.local/opt/okou-ios-ci"
runner="$HOME/ios-actions-runner"
mode=${1:---prepare}

verify() {
  local asset=$1 digest=$2
  [[ "$(shasum -a 256 "$asset" | awk '{print $1}')" == "$digest" ]] || {
    echo "Invalid or missing asset: $asset" >&2
    exit 1
  }
}

case "$mode" in
  --prepare|--register)
    groups=$(id -Gn)
    [[ "$(id -un)" == okouci && " $groups " != *" admin "* && "$HOME" == /Users/okouci ]] || {
      echo 'Sign in to the standard macOS account okouci. Do not use an administrator.' >&2
      exit 1
    }
    [[ "$(stat -f %Su "$HOME")" == okouci && "$(stat -f %Su /dev/console)" == okouci ]] || exit 1
    ;;
  --verify-kit) ;;
  *) echo 'Usage: install.command [--verify-kit|--prepare|--register]' >&2; exit 2 ;;
esac
cd "$kit"
verify actions-runner-osx-arm64-2.339.1.tar.gz 7858ee3f0b31047857e4d2a5ab1858ac57dc585152033cc3c806434376826962
verify python-standalone.tar.gz 608715a9847420a9928bdf8d2fb8138b85fdd688880a5f957c25513160597255
verify zstd-1.6.0.tar.gz 2ba599ae2a257976278e7e71e998433a387bfd18aa7b78678229fd5d84f5e9b8
[[ -f job-started.sh && -f select-simulator-runner.py ]] || exit 1
export DEVELOPER_DIR=/Applications/Xcode_27.1.app/Contents/Developer
[[ "$(uname -m)" == arm64 && "$(sw_vers -productVersion)" == 27.* ]] || exit 1
[[ "$(xcodebuild -version | tail -1)" == "Build version 27A9275" ]] || exit 1
for sdk in iphoneos iphonesimulator; do
  [[ "$(xcrun --sdk "$sdk" --show-sdk-build-version)" == 24A94232 ]] || exit 1
done
xcrun simctl list runtimes | grep -F 'iOS 27.0 (27.0 - 24A434)' | grep -v 'unavailable'
echo 'Kit checksums, host, Xcode and SDK checks passed.'
if [[ "$mode" == --verify-kit ]]; then exit 0; fi

if [[ "$mode" == --prepare ]]; then
  for target in "$runner" "$tools"; do
    if [[ -e "$target" || -L "$target" ]]; then
      echo "Refusing to overwrite $target. Inspect the existing installation." >&2
      exit 1
    fi
  done
  mkdir -p "$tools/bin" "$runner"
  tar -xzf python-standalone.tar.gz -C "$tools"
  ln -s ../python/bin/python3 "$tools/bin/python3"
  tar -xzf zstd-1.6.0.tar.gz -C "$tools"
  make -j4 -C "$tools/zstd-1.6.0/programs" zstd
  install -m 700 "$tools/zstd-1.6.0/programs/zstd" "$tools/bin/"
  tar -xzf actions-runner-osx-arm64-2.339.1.tar.gz -C "$runner"
  install -m 700 job-started.sh "$runner/job-started.sh"
  install -m 600 select-simulator-runner.py "$runner/queue-policy.py"
  printf 'ACTIONS_RUNNER_HOOK_JOB_STARTED=%s/job-started.sh\n' "$runner" > "$runner/.env"
fi

cmp job-started.sh "$runner/job-started.sh"
cmp select-simulator-runner.py "$runner/queue-policy.py"
grep -Fx "ACTIONS_RUNNER_HOOK_JOB_STARTED=$runner/job-started.sh" "$runner/.env"
"$tools/bin/python3" -I -c 'import sys, hashlib, tomllib; assert sys.version_info[:2] == (3, 12) and hasattr(hashlib, "file_digest")'
"$tools/bin/zstd" --version
if GITHUB_EVENT_NAME=pull_request RUNNER_NAME=sea-mini-1-ios GITHUB_REPOSITORY_ID=1096175506 "$runner/job-started.sh"; then
  echo 'The job hook did not reject a PR.' >&2
  exit 1
fi
"$tools/bin/python3" -I - <<'PYTHON'
import json
import subprocess

runtime = "com.apple.CoreSimulator.SimRuntime.iOS-27-0"
def simctl(*args):
    return subprocess.check_output(["xcrun", "simctl", *args], text=True).strip()

def phones():
    inventory = json.loads(simctl("list", "devices", "available", "--json"))
    return [d for d in inventory["devices"].get(runtime, []) if d["name"] == "iPhone 18 Pro"]

if not phones():
    simctl("create", "iPhone 18 Pro", "com.apple.CoreSimulator.SimDeviceType.iPhone-18-Pro", runtime)
device, = phones()
if device["state"] != "Shutdown":
    raise SystemExit("The CI simulator must be idle")
udid = device["udid"]
simctl("boot", udid)
try:
    subprocess.run(["xcrun", "simctl", "bootstatus", udid], check=True, timeout=180)
finally:
    simctl("shutdown", udid)
PYTHON

if [[ "$mode" == --prepare ]]; then
  echo "Account, device and runner files ready. To register, run: bash '$kit/install.command' --register"
  exit 0
fi
cd "$runner"
[[ ! -e .runner && ! -e .credentials && ! -e .service && -t 0 ]] || {
  echo 'Use a local terminal and an unregistered installation. Never repeat an uncertain registration.' >&2
  exit 1
}
read -rs -p 'Short-lived repository runner registration token: ' registration
printf '\n'
ACTIONS_RUNNER_INPUT_TOKEN="${registration:?}" ./config.sh --unattended --no-default-labels \
  --url https://github.com/okou-ai/okou --name sea-mini-1-ios --labels okou-ios-simulator-sea-mini-1 --work _work
unset registration
grep -Fx "ACTIONS_RUNNER_HOOK_JOB_STARTED=$runner/job-started.sh" .env
./svc.sh install
./svc.sh start
./svc.sh status
