#!/usr/bin/env bash
# Install the pinned command-line SDK on Linux/macOS; no emulator or IDE.
set -euo pipefail

accept=false
if [[ "${1:-}" == --accept-licenses ]]; then
  accept=true
  shift
fi
if [[ $# != 0 ]]; then
  echo 'Usage: bash android/scripts/setup-sdk.sh [--accept-licenses]' >&2
  exit 2
fi

sdk_root=${ANDROID_HOME:-${XDG_DATA_HOME:-$HOME/.local/share}/android-sdk}
tools_version=17093898
case "$(uname -s):$(uname -m)" in
  Linux:*) platform=linux; checksum=c71a5ad028f8cd0ed744b0876beb0007f93d082a7ba3e215685bb2b6420da9d3 ;;
  Darwin:arm64) platform=mac_arm64; checksum=ad8b5eb52d4c3138caa7cc23533d6ac2fb2768276c4c2ccf903965e89a39bb9a ;;
  *) echo 'Use Android Studio SDK Manager on this platform.' >&2; exit 2 ;;
esac
command -v java >/dev/null
command -v python3 >/dev/null
manager="$sdk_root/cmdline-tools/$tools_version/bin/sdkmanager"
if [[ ! -x "$manager" ]]; then
  if [[ -e "$sdk_root/cmdline-tools/$tools_version" ]]; then
    echo "Incomplete command-line tools installation at $sdk_root/cmdline-tools/$tools_version; inspect it before reinstalling." >&2
    exit 1
  fi
  mkdir -p "$sdk_root/cmdline-tools"
  staging=$(mktemp -d "$sdk_root/cmdline-tools/.setup.XXXXXX")
  trap 'rm -rf "$staging"' EXIT
  curl --fail --location --silent --show-error --retry 2 --retry-all-errors \
    "https://dl.google.com/android/repository/commandlinetools-${platform}-${tools_version}_latest.zip" \
    --output "$staging/tools.zip"
  python3 - "$staging/tools.zip" "$checksum" <<'PY'
import hashlib
import pathlib
import sys
path = pathlib.Path(sys.argv[1])
if hashlib.sha256(path.read_bytes()).hexdigest() != sys.argv[2]:
    raise SystemExit("Android command-line tools checksum mismatch")
PY
  unzip -q "$staging/tools.zip" -d "$staging/unpacked"
  mv "$staging/unpacked/cmdline-tools" "$sdk_root/cmdline-tools/$tools_version"
fi

export ANDROID_HOME="$sdk_root"
if [[ "$accept" == true ]]; then
  # A finite input avoids hiding sdkmanager failures behind yes/SIGPIPE.
  answers=$(mktemp "$sdk_root/.licenses.XXXXXX")
  trap 'rm -f "$answers"; if [[ -n "${staging:-}" ]]; then rm -rf "$staging"; fi' EXIT
  python3 -c 'print("y\n" * 100)' > "$answers"
  "$manager" --sdk_root="$sdk_root" --licenses < "$answers"
fi
"$manager" --sdk_root="$sdk_root" 'platform-tools' 'platforms;android-37.2' 'build-tools;37.0.0'
printf '\nAndroid SDK ready at %s\nExport ANDROID_HOME to this directory before building.\n' "$sdk_root"
