#!/usr/bin/env bash
# Sign the exact publishing payload before exercising it on an isolated emulator.
# CI uses --install-emulator (Bash 5.1+) to provision a disposable device SDK.
# Without it, the caller supplies an SDK with the emulator and image installed.
set -euo pipefail
umask 077

format=apk
install_emulator_flag=false
while [[ $# -gt 0 ]]; do
  case "$1" in
    --install-emulator)
      install_emulator_flag=true
      shift
      ;;
    --format)
      if [[ $# -lt 2 ]] || [[ "$2" != apk && "$2" != aab ]]; then
        echo "Usage: $0 [--format apk|aab] [--install-emulator]" >&2
        exit 2
      fi
      format=$2
      shift 2
      ;;
    *)
      echo "Usage: $0 [--format apk|aab] [--install-emulator]" >&2
      exit 2
      ;;
  esac
done

BUNDLETOOL_URL="https://github.com/google/bundletool/releases/download/1.18.3/bundletool-all-1.18.3.jar"
BUNDLETOOL_SHA256="a099cfa1543f55593bc2ed16a70a7c67fe54b1747bb7301f37fdfd6d91028e29"

root=$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)
export ANDROID_HOME=${ANDROID_HOME:-${XDG_DATA_HOME:-$HOME/.local/share}/android-sdk}
cd "$root"
if [[ -n "${OKOU_AVD_ROOT:-}" && $install_emulator_flag == true ]]; then
  # Snapshots record absolute SDK and AVD locations. Each hosted job owns a
  # fresh directory at the same path as the clean snapshot producer.
  work=$OKOU_AVD_ROOT
  mkdir "$work"
else
  unset OKOU_AVD_ROOT
  work=$(mktemp -d)
fi
trap 'rm -rf "$work"' EXIT
trap 'exit 130' INT
trap 'exit 143' TERM

keytool -genkeypair -keystore "$work/test.p12" -storetype PKCS12 \
  -storepass android -keypass android -alias release-test \
  -keyalg RSA -keysize 2048 -validity 1 -dname 'CN=Okou Android Release Smoke' -noprompt

version=$(cat version.txt)
mkdir -p build/reports/release
artifacts=$(mktemp -d "$root/build/reports/release/run.XXXXXX")
bundletool_jar=${OKOU_BUNDLETOOL_JAR:-"$work/bundletool.jar"}

build_payload() {
  if [[ $format == apk ]]; then
    bash ../.github/scripts/artifacts/build-okou-android-apk.sh "$version" "$artifacts"
  else
    (cd .. && bash .github/scripts/artifacts/build-okou-android-aab.sh :app:testPlayUnitTest)
  fi
}

ensure_bundletool() {
  if [[ $format != aab || -n "${OKOU_BUNDLETOOL_JAR:-}" ]]; then
    return 0
  fi
  bash ../.github/scripts/download-verified.sh \
    "$BUNDLETOOL_URL" "$BUNDLETOOL_SHA256" "$bundletool_jar"
}

device_sdk=$ANDROID_HOME
if [[ $install_emulator_flag == true ]]; then
  device_sdk="$work/sdk"
  # Only the device tools see this SDK. Gradle and signing keep the original
  # SDK throughout, including while sdkmanager updates package metadata.
  install_emulator() {
    local start=$SECONDS attempt status
    renice -n 19 -p "$BASHPID" >/dev/null
    if [[ $(uname -s) == Linux ]]; then
      ionice -c 3 -p "$BASHPID"
    fi
    for attempt in 1 2; do
      mkdir -p "$device_sdk/cmdline-tools"
      cp -R "$ANDROID_HOME/cmdline-tools/17093898" "$device_sdk/cmdline-tools/"
      cp -R "$ANDROID_HOME"/{licenses,platform-tools} "$device_sdk/"
      if ANDROID_HOME="$device_sdk" ANDROID_SDK_ROOT="$device_sdk" \
        "$device_sdk/cmdline-tools/17093898/bin/sdkmanager" --sdk_root="$device_sdk" \
          emulator 'system-images;android-35;google_apis;x86_64' 2>&1 | tee "$work/sdkmanager.log"; then
        break
      else
        status=$?
      fi
      if (( status != 1 )) || ! grep -Fq 'System Image: Error on ZipFile unknown archive' "$work/sdkmanager.log"; then
        return "$status"
      fi
      find "$device_sdk" -type f -name 'x86_64-35_r*.zip' -exec wc -c {} +
      if (( attempt == 2 )); then return "$status"; fi
      # Discard partial installs without changing the absolute path recorded by Quick Boot.
      echo "::warning::Unreadable Android system image archive, retrying once with a clean device SDK"
      rm -rf "$device_sdk"
    done
    echo "Release emulator packages installed in $((SECONDS - start))s"
    if [[ -n "${OKOU_AVD_ROOT:-}" ]]; then
      timeout --foreground 270s python3 scripts/release_avd.py || echo "::warning::Release AVD restore unavailable"
    fi
    ensure_bundletool
  }

  # Job control gives each command its own process group. On failure or
  # cancellation stop the other job, including children of its shell wrapper.
  # shellcheck disable=SC2329 # Invoked indirectly by trap EXIT.
  stop_jobs() {
    local pid
    for pid in $(jobs -pr); do
      kill -KILL -- "-$pid" 2>/dev/null || true
    done
    wait
  }
  set -m
  trap 'stop_jobs; rm -rf "$work"' EXIT
  install_emulator </dev/null &
  installer=$!
  TMPDIR="$work" build_payload </dev/null &
  builder=$!
  wait -n -p first
  if [[ $first == "$installer" ]]; then
    wait "$builder"
    echo "Release assembly completed with emulator packages ready"
  else
    start=$SECONDS
    wait "$installer"
    echo "Release assembly waited $((SECONDS - start))s for emulator packages"
  fi
  set +m
  trap 'rm -rf "$work"' EXIT
else
  build_payload
  ensure_bundletool
fi

if [[ $format == aab ]]; then
  unsigned="$artifacts/okou-android-$version-unsigned.aab"
  mapping="$artifacts/okou-android-$version-mapping.txt.gz"
  (
    set -o noclobber
    cat app/build/outputs/bundle/play/app-play.aab > "$unsigned"
    gzip -n -c app/build/outputs/mapping/play/mapping.txt > "$mapping"
  )
else
  unsigned="$artifacts/okou-android-$version-unsigned.apk"
  mapping="$artifacts/okou-android-$version-mapping.txt.gz"
fi

if [[ -n "${GITHUB_OUTPUT:-}" ]]; then
  printf 'release-directory=%s\n' "$artifacts" >> "$GITHUB_OUTPUT"
fi

keystore_b64=$(base64 < "$work/test.p12")

stop_process_groups() {
  local limit=$1
  shift
  local pid waited=0 still_running=0
  (( $# > 0 )) || return 0
  for pid in "$@"; do
    kill -TERM -- "-$pid" 2>/dev/null || true
  done
  while (( waited < limit )); do
    still_running=0
    for pid in "$@"; do
      if kill -0 -- "-$pid" 2>/dev/null; then
        still_running=1
        break
      fi
    done
    (( still_running == 0 )) && break
    sleep 0.1
    waited=$((waited + 1))
  done
  for pid in "$@"; do
    kill -KILL -- "-$pid" 2>/dev/null || true
  done
}

# shellcheck disable=SC2329 # Invoked indirectly by trap EXIT.
stop_post_build_jobs() {
  local pids=()
  mapfile -t pids < <(jobs -pr)
  stop_process_groups 20 "${pids[@]}"
  wait 2>/dev/null || true
}

if [[ $format == apk ]]; then
  signed="$artifacts/tested-app.apk"
  ANDROID_RELEASE_KEYSTORE_BASE64=$keystore_b64 \
    ANDROID_RELEASE_KEYSTORE_PASSWORD=android ANDROID_RELEASE_KEY_ALIAS=release-test \
    bash ../.github/scripts/artifacts/sign-okou-android-apk.sh "$version" "$unsigned" "$signed"
  verify_release_payload() {
    python3 scripts/verify-release-pair.py "$unsigned" "$mapping" "$signed" \
      app/build/outputs/mapping/release/mapping.txt "$artifacts/pair-identity.json"
    python3 scripts/check-release-api.py "$signed" app/build/outputs/mapping/release/mapping.txt
  }
  run_release_smoke() {
    ANDROID_HOME="$device_sdk" ANDROID_SDK_ROOT="$device_sdk" \
      python3 scripts/release-smoke.py "$signed" "$artifacts" "$version"
  }
else
  signed="$artifacts/tested-app.aab"
  test -s "$bundletool_jar"
  # bundletool builds and signs device splits from the bundle payload independent of the
  # Play upload signature; verify-release-pair proves identical non-signature entries.
  verify_release_payload() {
    ANDROID_RELEASE_KEYSTORE_BASE64=$keystore_b64 \
      ANDROID_RELEASE_KEYSTORE_PASSWORD=android ANDROID_RELEASE_KEY_ALIAS=release-test \
      bash ../.github/scripts/artifacts/sign-okou-android-aab.sh "$unsigned" "$signed"
    python3 scripts/verify-release-pair.py "$unsigned" "$mapping" "$signed" \
      app/build/outputs/mapping/play/mapping.txt "$artifacts/pair-identity.json"
    python3 scripts/check-release-api.py "$signed" app/build/outputs/mapping/play/mapping.txt --channel play
  }
  run_release_smoke() {
    ANDROID_HOME="$device_sdk" ANDROID_SDK_ROOT="$device_sdk" \
      OKOU_RELEASE_KEYSTORE_PASSWORD=android \
      python3 scripts/release-smoke.py --channel play \
        --bundletool "$bundletool_jar" --keystore "$work/test.p12" --key-alias release-test \
        "$unsigned" "$artifacts" "$version"
  }
fi

set -m
trap 'stop_post_build_jobs; rm -rf "$work"' EXIT
verify_release_payload </dev/null &
verifier=$!
run_release_smoke </dev/null &
smoker=$!
first=""
first_rc=0
wait -n -p first || first_rc=$?
if [[ $first == "$verifier" ]]; then
  if (( first_rc != 0 )); then
    stop_process_groups 50 "$smoker"
    wait "$smoker" 2>/dev/null || true
    set +m
    trap 'rm -rf "$work"' EXIT
    exit "$first_rc"
  fi
  smoke_rc=0
  wait "$smoker" || smoke_rc=$?
  set +m
  trap 'rm -rf "$work"' EXIT
  exit "$smoke_rc"
else
  # Let signing and pair verification finish even if smoke failed early so tested-app.aab
  # is retained for failure retracing and signing temp directories are cleaned up.
  verifier_rc=0
  wait "$verifier" || verifier_rc=$?
  set +m
  trap 'rm -rf "$work"' EXIT
  if (( first_rc != 0 )); then
    exit "$first_rc"
  fi
  exit "$verifier_rc"
fi
