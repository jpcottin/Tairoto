#!/usr/bin/env bash
# Builds and runs the native unit tests on the host: no device, no emulator.
# The simulation and the mesh builder are plain C++; Google Test comes from the
# NDK's bundled sources (or a system copy under /usr/src/googletest).
#
#   scripts/host-tests.sh
#   scripts/host-tests.sh --gtest_filter='Turtle.*'
set -euo pipefail
cd "$(dirname "$0")/.."
cpp=engine/src/main/cpp
out=build/host-tests
mkdir -p "$out"

gtest=""
sdk="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-$HOME/Android/Sdk}}"
for d in "${NDK:-/nonexistent}/sources/third_party/googletest" "$sdk"/ndk/*/sources/third_party/googletest; do
    [ -d "$d" ] && gtest="$d"
done
if [ -z "$gtest" ] && [ -d /usr/src/googletest/googletest ]; then
    gtest=/usr/src/googletest/googletest
fi
if [ -z "$gtest" ]; then
    echo "Google Test sources not found: install an NDK or libgtest-dev, or set NDK=<ndk root>" >&2
    exit 2
fi

cxx="${CXX:-c++}"
# Google Test is compiled once and kept, per compiler and per Google Test (another NDK, another
# compiler: built again rather than linked against other headers); the project sources every time.
gt="$out/gtest-$(printf '%s %s' "$cxx" "$gtest" | cksum | cut -d' ' -f1)"
mkdir -p "$gt"
if [ ! -f "$gt/gtest.o" ] || [ "$gtest/src/gtest-all.cc" -nt "$gt/gtest.o" ]; then
    "$cxx" -std=c++17 -O2 -I"$gtest/include" -I"$gtest" -c "$gtest/src/gtest-all.cc" -o "$gt/gtest.o"
    "$cxx" -std=c++17 -O2 -I"$gtest/include" -I"$gtest" -c "$gtest/src/gtest_main.cc" -o "$gt/gtest_main.o"
fi
"$cxx" -std=c++17 -O2 -g -Wall -Wextra -Werror \
    -I"$cpp" -I"$gtest/include" \
    "$cpp/test/sim_test.cpp" "$cpp/test/mesh_test.cpp" "$cpp/test/feeding_test.cpp" "$cpp/test/bottom_test.cpp" "$cpp/test/decor_test.cpp" "$cpp/test/net_test.cpp" "$cpp/test/audio_test.cpp" \
    "$cpp/sim/world.cpp" "$cpp/sim/feeding.cpp" "$cpp/sim/bottom.cpp" "$cpp/sim/decor.cpp" "$cpp/sim/net.cpp" "$cpp/sim/current.cpp" "$cpp/render/mesh.cpp" "$cpp/audio/synth.cpp" \
    "$gt/gtest.o" "$gt/gtest_main.o" \
    -lpthread -o "$out/engine_tests"
exec "$out/engine_tests" "$@"
