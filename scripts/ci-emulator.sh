#!/usr/bin/env bash
# Starts a headless emulator for the UI tests, drawing with lavapipe (Mesa's
# software Vulkan, bundled with the emulator): no GPU needed, the same pixels
# on every machine. Used by CI; locally it makes its own AVD, so it never
# touches emulators already running.
#
#   scripts/ci-emulator.sh                  # AVD Tairoto_CI on port 5712 (CI: PORT=5554, where adb looks)
#   PORT=5714 AVD=Other scripts/ci-emulator.sh
#   LCD_WIDTH=720 LCD_HEIGHT=1600 LCD_DENSITY=280 ...   # the same phone in mm, under half the pixels to draw
#   ANDROID_SERIAL=emulator-5712 ./gradlew :app:connectedDebugAndroidTest
#   SNAPSHOTS=1 PIDFILE=/tmp/emu.pid ...   # quickboot: load the AVD's snapshot if it has one, save one on `adb emu kill`
#   SNAPSHOTS=1 RESTORE=1 ...              # coming back from that snapshot: the device is left exactly as it was
set -euo pipefail
AVD="${AVD:-Tairoto_CI}"
PORT="${PORT:-5712}"
IMAGE="${IMAGE:-system-images;android-37.0;default;x86_64}"
SERIAL="emulator-$PORT"
sdk="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-$HOME/Android/Sdk}}"
# The newest sdkmanager there is: once newer command-line tools are installed (scripts/install-new-emulator.sh
# does, for the new emulator), they write the SDK's files in a format the older ones no longer read, and those
# then fail to download a system image. A tool cannot replace itself, so the newer one may sit in latest-2.
sdkmanager="$sdk/cmdline-tools/latest/bin/sdkmanager"
for d in "$sdk"/cmdline-tools/latest*; do
    [ -x "$d/bin/sdkmanager" ] && [ "$d/bin/sdkmanager" -nt "$sdkmanager" ] && sdkmanager="$d/bin/sdkmanager"
done
# The SDK's own adb: a CI machine may have none on its PATH.
export PATH="$sdk/platform-tools:$PATH"

avd_dir="$HOME/.android/avd/$AVD.avd"
if [ ! -f "$avd_dir/config.ini" ]; then
    # Only what is missing: an SDK already set up keeps its versions.
    imgdir="$sdk/$(echo "$IMAGE" | tr ';' '/')"
    need=()
    [ -d "$imgdir" ] || need+=("$IMAGE")
    [ -x "$sdk/emulator/emulator" ] || need+=(emulator)
    [ -x "$sdk/platform-tools/adb" ] || need+=(platform-tools)
    # `yes` dies of a broken pipe once sdkmanager is done: not a failure.
    if [ ${#need[@]} -gt 0 ]; then { yes || true; } | "$sdkmanager" --install "${need[@]}" > /dev/null; fi
    [ -d "$imgdir" ] || { echo "the system image $IMAGE did not install" >&2; exit 1; }
    # A 16 KB page image (google_apis_ps16k) is the google_apis tag with a page size.
    tag=$(echo "$IMAGE" | cut -d';' -f3)
    tags=$tag
    case $tag in *_ps16k) tag=${tag%_ps16k}; tags="$tag,page_size_16kb" ;; esac
    # The AVD written out by hand: avdmanager's version must match the SDK's, a CI machine's often does not.
    mkdir -p "$avd_dir"
    # The image's own platform (android-37.0, android-37.2): with a bare android-37 a 37.2 image would claim to be 37.0.
    printf 'avd.ini.encoding=UTF-8\npath=%s\npath.rel=avd/%s.avd\ntarget=%s\n' "$avd_dir" "$AVD" "$(echo "$IMAGE" | cut -d';' -f2)" > "$HOME/.android/avd/$AVD.ini"
    cat > "$avd_dir/config.ini" <<CONFIG
AvdId=$AVD
avd.ini.displayname=$AVD
abi.type=x86_64
hw.cpu.arch=x86_64
hw.cpu.ncore=${CORES:-2}
image.sysdir.1=$(echo "$IMAGE" | tr ';' '/')/
tag.id=$tag
tag.ids=$tags
PlayStore.enabled=false
hw.lcd.width=${LCD_WIDTH:-1080}
hw.lcd.height=${LCD_HEIGHT:-2400}
hw.lcd.density=${LCD_DENSITY:-420}
hw.ramSize=4096
hw.keyboard=yes
hw.gpu.enabled=yes
disk.dataPartition.size=6G
CONFIG
fi

# adb first: a fresh machine makes its key when the server first starts, and the emulator
# trusts the key it finds when it boots; the other way round, adb is never let in.
# EMULATOR picks the emulator binary: the classic one ($sdk/emulator) by default, or the new
# one, in preview for now (sdkmanager --channel=3 "emulators/latest"), with
# EMULATOR=$sdk/emulators/latest/emulator.
# Set but empty is a mistake upstream (an install that failed), not a request for the classic one.
if [ "${EMULATOR+set}" = set ] && [ -z "$EMULATOR" ]; then echo "EMULATOR is set but empty" >&2; exit 1; fi
emulator="${EMULATOR:-$sdk/emulator/emulator}"
[ -x "$emulator" ] || { echo "no emulator at $emulator" >&2; exit 1; }
version=$("$emulator" -version 2>/dev/null || true)
echo "$version" | grep -m1 -i "emulator version" || true
adb start-server > /dev/null 2>&1 || true
snapshot=(-no-snapshot)
[ "${SNAPSHOTS:-0}" = 1 ] && snapshot=()
"$emulator" -avd "$AVD" -port "$PORT" -gpu lavapipe -no-window "${snapshot[@]}" \
    -no-audio -no-boot-anim -camera-back none -camera-front none > "${LOG:-/tmp/$AVD.log}" 2>&1 &
emu=$!
[ -n "${PIDFILE:-}" ] && echo "$emu" > "$PIDFILE"
log="${LOG:-/tmp/$AVD.log}"
booted() { [ "$(adb -s "$SERIAL" shell getprop sys.boot_completed 2>/dev/null | tr -d '\r')" = 1 ]; }
# Until it boots, or the emulator has gone (no KVM, a bad image): no point waiting ten minutes then.
for _ in $(seq 300); do booted && break; kill -0 "$emu" 2>/dev/null || break; sleep 2; done
if ! booted; then
    kill "$emu" 2>/dev/null || true
    echo "$SERIAL did not boot in 10 minutes. adb sees:" >&2
    adb devices -l >&2
    echo "The emulator said:" >&2
    tail -40 "$log" >&2
    exit 1
fi
a() { adb -s "$SERIAL" "$@"; }
if [ "${RESTORE:-0}" = 1 ]; then echo "$SERIAL is up again (lavapipe), left as it was"; exit 0; fi
a shell settings put global window_animation_scale 0
a shell settings put global transition_animation_scale 0
a shell settings put global animator_duration_scale 0
a shell svc power stayon true
# The lagoon hides the system bars: the first time, Android explains it in a window that takes the focus.
a shell settings put secure immersive_mode_confirmations confirmed
a shell input keyevent KEYCODE_WAKEUP
a shell wm dismiss-keyguard
echo "$SERIAL is up (lavapipe)"
