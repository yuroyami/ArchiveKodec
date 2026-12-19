#!/usr/bin/env bash
# Starts a headless Android emulator for integration-tests/android-device/run.py, on CI's Linux
# runner, and waits until it has booted.
# Usage: emulator.sh <API level | latest>
set -euo pipefail
api="$1"
sdk="${ANDROID_HOME:?set ANDROID_HOME}"
sdkmanager="$sdk/cmdline-tools/latest/bin/sdkmanager"
avdmanager="$sdk/cmdline-tools/latest/bin/avdmanager"

# The emulator needs KVM; GitHub's Linux runners have it, behind a device permission.
if [[ -e /dev/kvm ]]; then
  echo 'KERNEL=="kvm", GROUP="kvm", MODE="0666", OPTIONS+="static_node=kvm"' | sudo tee /etc/udev/rules.d/99-kvm.rules >/dev/null
  sudo udevadm control --reload-rules
  sudo udevadm trigger --name-match=kvm
fi

# The x86_64 system image for the level, "default" before "google_apis"; "latest" is the highest
# level that has one.
images=$("$sdkmanager" --list 2>/dev/null | grep -oE 'system-images;android-[0-9]+;(default|google_apis);x86_64' | sort -u)
if [[ "$api" == latest ]]; then
  api=$(sed -E 's/system-images;android-([0-9]+);.*/\1/' <<<"$images" | sort -n | tail -1)
fi
image=$(grep -E "^system-images;android-$api;default;" <<<"$images" || grep -E "^system-images;android-$api;google_apis;" <<<"$images" | head -1)
image=$(head -1 <<<"$image")
[[ -n "$image" ]] || { echo "No x86_64 system image for API $api" >&2; exit 1; }
echo "Using $image"

"$sdkmanager" "emulator" "platform-tools" "$image" >/dev/null
# avdmanager and the emulator can default to different folders (~/.config/.android and
# ~/.android), so name one for both.
export ANDROID_AVD_HOME="${RUNNER_TEMP:-/tmp}/avd"
mkdir -p "$ANDROID_AVD_HOME"
echo no | "$avdmanager" create avd --force -n tests -k "$image" >/dev/null
log="${RUNNER_TEMP:-/tmp}/emulator.log"
nohup "$sdk/emulator/emulator" -avd tests -no-window -no-audio -no-boot-anim -no-snapshot \
  -gpu swiftshader_indirect -memory 3072 >"$log" 2>&1 &
emulator=$!

# Stop with the emulator's own output when it exits or never shows up, rather than wait forever.
fail() {
  echo "$1" >&2
  tail -80 "$log" >&2
  exit 1
}
adb="$sdk/platform-tools/adb"
for _ in $(seq 1 60); do
  kill -0 "$emulator" 2>/dev/null || fail "The emulator exited"
  [[ "$("$adb" get-state 2>/dev/null)" == device ]] && break
  sleep 5
done
[[ "$("$adb" get-state 2>/dev/null)" == device ]] || fail "The emulator did not reach adb in 5 minutes"
for _ in $(seq 1 180); do
  kill -0 "$emulator" 2>/dev/null || fail "The emulator exited while booting"
  if [[ "$("$adb" shell getprop sys.boot_completed 2>/dev/null | tr -d '\r')" == 1 ]]; then
    echo "API $api booted"
    exit 0
  fi
  sleep 5
done
fail "The emulator did not boot in 15 minutes"
