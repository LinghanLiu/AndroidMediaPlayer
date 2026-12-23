#!/usr/bin/env bash
set -euo pipefail
# Linux + Android NDK r27d. Builds only the isolated probe, never uses ADB.
if [ "$#" -lt 4 ] || [ "$#" -gt 5 ]; then echo "usage: $0 NDK_ROOT MPP_CHECKOUT FFMPEG_9_1_TAR_XZ EMPTY_BUILD_DIR [OFFICIAL_RGA_SDK]"; exit 2; fi
here="$(cd "$(dirname "$0")/.." && pwd)"
ndk="$(realpath "$1")"; mpp="$(realpath "$2")"; ff_tar="$(realpath "$3")"; out="$(realpath -m "$4")"
[ ! -e "$out" ] || { echo "Choose a fresh build directory"; exit 2; }
[ "$(git -C "$mpp" rev-parse HEAD)" = 9b56348cc61393c84662e6d6dd78feae67773a36 ]
[ -z "$(git -C "$mpp" status --porcelain --untracked-files=no)" ]
echo "1a4d394ae63d190a526cd052eb4415c156b5c5e2df37efab41a7de0b8fde2433  $ff_tar" | sha256sum --check
grep -q 'Pkg.Revision = 27.3.13750724' "$ndk/source.properties"
mkdir -p "$out/src" "$out/ff-build"
tar -xf "$ff_tar" -C "$out/src"
ff="$out/src/ffmpeg-9.1"
b="$ndk/toolchains/llvm/prebuilt/linux-x86_64/bin"
jobs=8
rga=()
if [ "$#" -eq 5 ]; then
    sdk="$(realpath "$5")"
    echo "93571910e829873cfe9821a7e9172d584b2ecae7665a92d8d206e3a1ada18bc2  $sdk/libs/AndroidNdk/arm64-v8a/librga.a" | sha256sum --check
    rga=(-DRGA_SDK="$sdk")
fi
(
 cd "$out/ff-build"
 "$ff/configure" --target-os=android --arch=aarch64 --enable-cross-compile \
 --cc="$b/aarch64-linux-android26-clang" --cxx="$b/aarch64-linux-android26-clang++" \
 --ar="$b/llvm-ar" --nm="$b/llvm-nm" --ranlib="$b/llvm-ranlib" --strip="$b/llvm-strip" \
 --enable-pic --disable-shared --enable-static --disable-programs --disable-doc \
 --disable-autodetect --disable-network --disable-everything --disable-avdevice \
 --disable-avfilter --disable-swscale --disable-swresample --enable-demuxer=mov \
 --enable-protocol=file --enable-bsf=hevc_mp4toannexb,h264_mp4toannexb --extra-cflags=-O2
 make -j"$jobs"
 grep -q '^#define CONFIG_HEVC_DECODER 0$' config_components.h
 grep -q '^#define CONFIG_H264_DECODER 0$' config_components.h
)
cmake -S "$mpp" -B "$out/mpp" -G 'Unix Makefiles' \
  -DCMAKE_TOOLCHAIN_FILE="$ndk/build/cmake/android.toolchain.cmake" \
  -DANDROID_ABI=arm64-v8a -DANDROID_PLATFORM=android-26 -DANDROID_STL=c++_static \
  -DCMAKE_BUILD_TYPE=Release -DCMAKE_POSITION_INDEPENDENT_CODE=ON \
  -DMPP_SOC=RK3528 -DBUILD_TEST=OFF -DBUILD_SHARED_LIBS=OFF
cmake --build "$out/mpp" --parallel "$jobs"
cmake -S "$here" -B "$out/probe" -G 'Unix Makefiles' \
  -DCMAKE_TOOLCHAIN_FILE="$ndk/build/cmake/android.toolchain.cmake" \
  -DANDROID_ABI=arm64-v8a -DANDROID_PLATFORM=android-26 -DANDROID_STL=c++_static \
  -DCMAKE_BUILD_TYPE=Release -DMPP_SOURCE="$mpp" -DMPP_LIB="$out/mpp/mpp/librockchip_mpp.so" \
  -DFFMPEG_SOURCE="$ff" -DFFMPEG_BUILD="$out/ff-build" "${rga[@]}"
cmake --build "$out/probe" --parallel "$jobs"
mkdir -p "$out/native"
"$b/llvm-strip" --strip-unneeded -o "$out/native/libamp_mpp_probe.so" "$out/probe/libamp_mpp_probe.so"
"$b/llvm-strip" --strip-unneeded -o "$out/native/librockchip_mpp.so" "$out/mpp/mpp/librockchip_mpp.so"
echo "Place these files into the isolated Android app's app/src/main/jniLibs/arm64-v8a:"
sha256sum "$out/native/"*.so
