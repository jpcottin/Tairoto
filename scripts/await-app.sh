# Sourced by the end-to-end scripts.
#
# await_app SERIAL [SECONDS]: waits until Tairoto has the screen to itself
# (its window has the focus three checks in a row). On an emulator starved of
# CPU, Android's own renderer can take longer than five seconds over its first
# frames, and Android then puts "Tairoto isn't responding" over the lagoon: a
# dialog that would take the test's touches. It is answered with Wait, and
# noted, since the ANR is kept for the logs anyway.

await_app() {
    local s=$1 limit=${2:-120} calm=0 focus xy
    local end=$((SECONDS + limit))
    while [ $SECONDS -lt $end ]; do
        focus=$(adb -s "$s" shell dumpsys window 2>/dev/null | grep -m1 mCurrentFocus || true)
        case $focus in
            *"Not Responding"*)
                calm=0
                xy=$(_await_wait_button "$s")
                if [ -n "$xy" ]; then
                    echo "  $s: Android thought the app was not responding; pressing Wait"
                    adb -s "$s" shell input tap $xy
                fi
                ;;
            *com.jpcottin.tairoto/*)
                calm=$((calm + 1))
                [ $calm -ge 3 ] && return 0
                ;;
            *) calm=0 ;;
        esac
        sleep 1
    done
    echo "  $s: the app never had the screen to itself in ${limit}s ($focus)" >&2
    return 1
}

# The middle of the dialog's Wait button, as "x y", from the screen's layout.
_await_wait_button() {
    adb -s "$1" exec-out uiautomator dump /dev/tty 2>/dev/null |
        python3 -c '
import re, sys
xml = sys.stdin.read()
for node in re.findall(r"<node [^>]*>", xml):
    if "aerr_wait" in node or "text=\"Wait\"" in node:
        m = re.search(r"bounds=\"\[(\d+),(\d+)\]\[(\d+),(\d+)\]\"", node)
        if m:
            a, b, c, d = map(int, m.groups())
            print((a + c) // 2, (b + d) // 2)
            break
'
}
