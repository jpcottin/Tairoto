#!/usr/bin/env bash
# The lagoon through a quickboot snapshot: a new AVD boots, Tairoto swims for a
# minute, the emulator is stopped (it saves a quickboot snapshot as it goes),
# and 40 s later it starts again from that snapshot. Tairoto must still be on
# the screen, the same process, drawing, and its creatures swimming: it logs a
# "pulse" line every 5 s (launched with tairoto.pulse) with the frames drawn,
# the time simulated and how many creatures moved since the line before. The
# performance overlay is on (tairoto.stats), so the screenshots show fps and frame time.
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
check() { # check "what" COMMAND...: a command that fails is a failed check, reported, not the end of the script
    local what=$1; shift
    if "$@"; then echo "  ok    $what"; else echo "  FAIL  $what"; failures=$((failures + 1)); fi
}
has_screen() { case $1 in *"$PKG/"*) return 0 ;; *) return 1 ;; esac; }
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
# A Google APIs image is busy for a while after it boots (settings, accounts, Play): an app opened
# then waits seconds for its first frame, and Android calls it not responding. Wait for it to settle:
# up at least 90 s (the rush does not always start at once, and the load average starts at 0), then
# the load under the cores and the CPUs under 40% busy over 5 s, three times running.
# (/proc/stat, not /proc/pressure/cpu, which the shell may not read.)
t0=$SECONDS
calm=0
for _ in $(seq 60); do
    read -r up load busy < <(a shell 'head -1 /proc/stat; sleep 5; head -1 /proc/stat; cat /proc/uptime /proc/loadavg' \
        | tr -d '\r' | python3 -c '
import sys
a, b, up, la = [l.split() for l in sys.stdin.read().splitlines()[:4]]
d = [int(y) - int(x) for x, y in zip(a[1:], b[1:])]
idle = d[3] + d[4]
print(up[0], la[0], round(100 * (1 - idle / max(1, sum(d)))))')
    if python3 -c 'import sys; u,l,b,c=map(float,sys.argv[1:]); sys.exit(0 if u>=90 and l<c and b<40 else 1)' \
        "$up" "$load" "${busy:-100}" "$CORES"; then
        calm=$((calm + 1)); [ "$calm" -ge 3 ] && break
    else
        calm=0
    fi
done
echo "  settled after $((SECONDS - t0))s (up ${up}s, load $load on $CORES cores, CPUs ${busy}% busy)"
a install -r -t "$APK" > /dev/null
a shell am start -S -n "$PKG/.MainActivity" --ez tairoto.pulse true --ez tairoto.stats true --ez tairoto.fresh true \
    --ez tairoto.hints false --ef tairoto.sound 0 > /dev/null
await_app "$SERIAL" 180
echo "== the lagoon swims for ${RUN_S}s"
sleep "$RUN_S"
pid_before=$(a shell pidof "$PKG" | tr -d '\r')
up_before=$(a shell cat /proc/uptime | cut -d' ' -f1 | tr -d '\r')
before=$(pulses)
n_before=$(printf '%s\n' "$before" | grep -c pulse || true)
last_before=$(printf '%s\n' "$before" | tail -1)
focus_before=$(a shell dumpsys window | grep -m1 mCurrentFocus || true)
a exec-out screencap -p > "$OUT/1-before-stop.png"
echo "  before the stop: pid $pid_before, up ${up_before}s, $n_before pulses, last $last_before"
echo "  focus: $focus_before"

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
check "it came back from the snapshot, not a cold boot (uptime ${up_before}s before the stop, ${up_after}s after)" \
    python3 -c 'import sys; sys.exit(0 if float(sys.argv[2]) > float(sys.argv[1]) else 1)' "$up_before" "$up_after"
check "Tairoto is the same process as before the stop (pid $pid_before, now ${pid_after:-gone})" \
    test -n "$pid_after" -a "$pid_after" = "$pid_before"
check "Tairoto had the screen before the stop" has_screen "$focus_before"
check "Tairoto has the screen after the start" has_screen "$focus"
check "it kept saying the lagoon lives after the start ($n_new new pulses)" test "$n_new" -ge 2
if [ -n "$last" ] && [ -n "$last_before" ]; then
    frames_before=$(field "$last_before" frames)
    frames=$(field "$last" frames)
    moved=$(field "$last" moved)
    compared=$(field "$last" compared)
    vulkan=$(field "$last" vulkan)
    check "it draws: frames $frames_before before the stop, $frames now" test "$frames" -gt "$frames_before"
    check "Vulkan is rendering ($vulkan)" test "$vulkan" = RENDERING
    check "creatures are swimming: $moved of $compared moved in the last 5 s" test "$compared" -gt 0 -a $((moved * 2)) -ge "$compared"
else
    check "it draws, and creatures swim (no pulse to read)" false
fi
check "the screen changes from one moment to the next" \
    bash -c '! cmp -s "$1" "$2"' _ "$OUT/3-swimming-a.png" "$OUT/4-swimming-b.png"

if [ "${KEEP:-0}" != 1 ]; then a emu kill > /dev/null 2>&1 || true; wait_gone; fi
if [ "$failures" -gt 0 ]; then echo "FAIL: $failures check(s)"; exit 1; fi
echo PASS
