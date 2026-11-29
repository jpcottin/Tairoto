#!/usr/bin/env bash
# Installs the new Android Emulator, still in preview (sdkmanager --channel=3 "emulators/latest"),
# beside the classic one, and prints where it is: EMULATOR=$(scripts/install-new-emulator.sh).
# The package is listed in a newer SDK repository format than older command-line tools read
# ("only understands SDK XML versions up to 3"), so those are brought up to date first.
set -euo pipefail
sdk="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-$HOME/Android/Sdk}}"
sm="$sdk/cmdline-tools/latest/bin/sdkmanager"
{ yes || true; } | "$sm" --install "cmdline-tools;latest" > /dev/null
# A tool cannot replace itself while it runs: the new one may land beside it, in latest-2.
for d in "$sdk"/cmdline-tools/latest*; do
    [ -x "$d/bin/sdkmanager" ] && [ "$d/bin/sdkmanager" -nt "$sm" ] && sm="$d/bin/sdkmanager"
done
{ yes || true; } | "$sm" --channel=3 --install "emulators/latest" > /dev/null
emulator="$sdk/emulators/latest/emulator"
[ -x "$emulator" ] || { echo "the new emulator did not install" >&2; exit 1; }
echo "$emulator"
