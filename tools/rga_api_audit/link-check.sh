#!/usr/bin/env bash
set -eu
here="$(cd "$(dirname "$0")" && pwd)"
sdk="$1"
tool="$2"
out="$3"
mkdir -p "$out"
cxx="$tool/bin/aarch64-linux-android26-clang++"
inc="$sdk/include"
lib="$sdk/libs/AndroidNdk/arm64-v8a"
fmt=(-std=c++17 -Wall -Wextra -Werror -fPIC -I"$inc" -DUSE_AHARDWAREBUFFER=1)
compile() { "$cxx" "${fmt[@]}" "$@" -c "$here/probe.cpp"; }
compile -o "$out/fd.o"
compile -DAUDIT_AHB -o "$out/ahb.o"
set +e
compile -DANDROID=1 -DAUDIT_OFFICIAL_HEADER -o "$out/official-header.o" >"$out/official-header.log" 2>&1
echo "official Android header compile exit=$?"
"$cxx" -shared -Wl,--no-undefined "$out/fd.o" "$lib/librga.so" -o "$out/fd-control.so" >"$out/fd.log" 2>&1
echo "FD positive control link exit=$?"
"$cxx" -shared -Wl,--no-undefined "$out/ahb.o" "$lib/librga.so" -o "$out/ahb-dynamic.so" >"$out/ahb-dynamic.log" 2>&1
echo "AHB dynamic link exit=$?"
"$cxx" -shared -Wl,--no-undefined "$out/ahb.o" "$lib/librga.a" -o "$out/ahb-static.so" >"$out/ahb-static.log" 2>&1
echo "AHB static link exit=$?"
set -e
"$tool/bin/llvm-readelf" -h "$out/fd-control.so" | grep -E 'Class:|Machine:'
"$tool/bin/llvm-nm" -C "$out/ahb.o" | grep 'AHardwareBuffer'
for f in "$out"/*.log; do echo "-- $f"; cat "$f"; done

