#!/usr/bin/env bash
# The lagoon through a quickboot snapshot: a new AVD boots, Tairoto swims for a
# minute, the emulator is stopped (it saves a quickboot snapshot as it goes),
# and 40 s later it starts again from that snapshot. Tairoto must still be on
# the screen, the same process, drawing, and its creatures swimming: it logs a
# "pulse" line every 5 s (launched with tairoto.pulse) with the frames drawn,
# the time simulated and how many creatures moved since the line before.
#
#   EMULATOR=~/Android/Sdk/emulators/latest/emulator scripts/snapshot-e2e.sh
#   IMAGE="system-images;android-37.2;google_apis_ps16k;x86_64" AVD=Tairoto_Snap372 scripts/snapshot-e2e.sh
#   RUN_S=60 GAP_S=40 ...   # how long it swims before the stop; from the emulator gone to the start
#
# The AVD is made new each run (it is this script's own: Tairoto_Snap by default), so the
# first boot is a cold one and the second can only come from the snapshot it saved.
set -euo pipefail
here=$(cd "$(dirname "$0")" && pwd)
AVD=${AVD:-Tairoto_Snap}
PORT=${PORT:-5716}
IMAGE=${IMAGE:-system-images;android-37.0;google_apis_ps16k;x86_64}
RUN_S=${RUN_S:-60}
GAP_S=${GAP_S:-40}
OUT=${OUT:-build/snapshot-e2e}
APK=${APK:-app/build/outputs/apk/debug/app-debug.apk}
SERIAL=emulator-$PORT
PKG=com.jpcottin.tairoto
sdk="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-$HOME/Android/Sdk}}"
export PATH="$sdk/platform-tools:$PATH"
# shellcheck source=await-app.sh
source "$here/await-app.sh"

mkdir -p "$OUT"
rm -f "$OUT"/*.png "$OUT"/*.log "$OUT"/*.txt "$OUT"/*.jsonl
avd_dir="$HOME/.android/avd/$AVD.avd"
pidfile="$OUT/emulator.pid"
a() { adb -s "$SERIAL" "$@"; }
failures=0
check() { # check CONDITION-EXIT-CODE "what"
    if [ "$1" = 0 ]; then echo "  ok    $2"; else echo "  FAIL  $2"; failures=$((failures + 1)); fi
}
pulses() { a exec-out run-as "$PKG" cat files/net-log.jsonl 2>/dev/null | grep '"ev":"pulse"' || true; }
field() { python3 -c 'import json,sys; print(json.loads(sys.argv[1])[sys.argv[2]])' "$1" "$2"; }

# Until the emulator has gone and let go of its disks (qemu holds them until the snapshot is saved).
wait_gone() {
    local pid
    pid=$(cat "$pidfile")
    local t0=$SECONDS
    for _ in $(seq 180); do kill -0 "$pid" 2>/dev/null || break; sleep 1; done
    echo "  the emulator process exited after $((SECONDS - t0))s"
    if kill -0 "$pid" 2>/dev/null; then
        echo "  the emulator was still up 3 minutes after it was asked to stop; killing it" >&2
        kill "$pid" 2>/dev/null || true
        sleep 5
    fi
    # No process holding its files: the lock files themselves stay behind (multiinstance.lock), empty.
    if command -v fuser > /dev/null; then
        for _ in $(seq 60); do fuser -s "$avd_dir"/* 2> /dev/null || break; sleep 1; done
    fi
    echo "  its disks were free after $((SECONDS - t0))s"
}

rm -rf "$avd_dir" "$HOME/.android/avd/$AVD.ini"
export AVD PORT IMAGE SNAPSHOTS=1 PIDFILE="$pidfile" CORES="${CORES:-4}"

echo "== cold boot of a new $AVD ($IMAGE)"
LOG="$OUT/emulator-1.log" "$here/ci-emulator.sh"
a install -r -t "$APK" > /dev/null
a shell am start -S -n "$PKG/.MainActivity" --ez tairoto.pulse true --ez tairoto.fresh true \
    --ez tairoto.hints false --ef tairoto.sound 0 > /dev/null
await_app "$SERIAL" 180
echo "== the lagoon swims for ${RUN_S}s"
sleep "$RUN_S"
pid_before=$(a shell pidof "$PKG" | tr -d '\r')
up_before=$(a shell cat /proc/uptime | cut -d' ' -f1 | tr -d '\r')
before=$(pulses)
n_before=$(printf '%s\n' "$before" | grep -c pulse || true)
last_before=$(printf '%s\n' "$before" | tail -1)
a exec-out screencap -p > "$OUT/1-before-stop.png"
echo "  before the stop: pid $pid_before, up ${up_before}s, $n_before pulses, last $last_before"

echo "== stopping the emulator (it saves a quickboot snapshot)"
stopped=$(date +%s)
a emu kill > /dev/null || true
wait_gone
echo "  gone after $(( $(date +%s) - stopped ))s"
grep -iE "snapshot" "$OUT/emulator-1.log" | tail -5 || true
sleep "$GAP_S"

echo "== starting it again, ${GAP_S}s after it stopped, from the snapshot"
started=$(date +%s)
RESTORE=1 LOG="$OUT/emulator-2.log" "$here/ci-emulator.sh"
echo "  up again after $(( $(date +%s) - started ))s"
grep -iE "snapshot" "$OUT/emulator-2.log" | tail -5 || true
up_after=$(a shell cat /proc/uptime | cut -d' ' -f1 | tr -d '\r')
pid_after=$(a shell pidof "$PKG" | tr -d '\r')
focus=$(a shell dumpsys window | grep -m1 mCurrentFocus || true)
a exec-out screencap -p > "$OUT/2-after-start.png"
# Long enough for three more pulses (every 5 s).
sleep 17
after=$(pulses)
new=$(printf '%s\n' "$after" | tail -n +"$((n_before + 1))" | grep pulse || true)
n_new=$(printf '%s\n' "$new" | grep -c pulse || true)
last=$(printf '%s\n' "$new" | tail -1)
a exec-out screencap -p > "$OUT/3-swimming-a.png"
sleep 2
a exec-out screencap -p > "$OUT/4-swimming-b.png"
printf '%s\n' "$after" > "$OUT/pulses.jsonl"
a logcat -d > "$OUT/logcat.txt" 2>/dev/null || true
echo "  after the start: pid ${pid_after:-none}, up ${up_after}s, $n_new new pulses, last ${last:-none}"
echo "  focus: $focus"

echo "== checks"
python3 -c 'import sys; sys.exit(0 if float(sys.argv[2]) > float(sys.argv[1]) else 1)' "$up_before" "$up_after"
check $? "it came back from the snapshot, not a cold boot (uptime ${up_before}s before the stop, ${up_after}s after)"
[ -n "$pid_after" ] && [ "$pid_after" = "$pid_before" ]
check $? "Tairoto is the same process as before the stop (pid $pid_before, now ${pid_after:-gone})"
case $focus in *"$PKG/"*) r=0 ;; *) r=1 ;; esac
check $r "Tairoto has the screen"
[ "$n_new" -ge 2 ]
check $? "it kept saying the lagoon lives after the start ($n_new new pulses)"
if [ -n "$last" ] && [ -n "$last_before" ]; then
    frames_before=$(field "$last_before" frames)
    frames=$(field "$last" frames)
    moved=$(field "$last" moved)
    compared=$(field "$last" compared)
    vulkan=$(field "$last" vulkan)
    [ "$frames" -gt "$frames_before" ]
    check $? "it draws: frames $frames_before before the stop, $frames now"
    [ "$vulkan" = RENDERING ]
    check $? "Vulkan is rendering ($vulkan)"
    [ "$compared" -gt 0 ] && [ $((moved * 2)) -ge "$compared" ]
    check $? "creatures are swimming: $moved of $compared moved in the last 5 s"
else
    check 1 "it draws, and creatures swim (no pulse to read)"
fi
cmp -s "$OUT/3-swimming-a.png" "$OUT/4-swimming-b.png" && r=1 || r=0
check $r "the screen changes from one moment to the next"

if [ "${KEEP:-0}" != 1 ]; then a emu kill > /dev/null 2>&1 || true; wait_gone; fi
if [ "$failures" -gt 0 ]; then echo "FAIL: $failures check(s)"; exit 1; fi
echo PASS
