#!/usr/bin/env bash
# Сборка OpenVPN 2 (из проекта ics-openvpn, GPLv2) под Android для Rackly.
# Результат: <out>/<abi>/libopenvpn.so и libovpnexec.so (исполняемый файл OpenVPN).
set -euo pipefail

OUT=$(realpath -m "${1:-native-out}")
HERE=$(cd "$(dirname "$0")" && pwd)
ICS_COMMIT=406ca60e28a6a927064539c32f97a0b6839f8d3f
ABIS=${ABIS:-"arm64-v8a armeabi-v7a x86_64"}
NDK=${ANDROID_NDK_LATEST_HOME:-${ANDROID_NDK_HOME:-}}
[ -n "$NDK" ] || { echo "NDK не найден"; exit 1; }
echo "NDK: $NDK"

WORK=$(mktemp -d)
cd "$WORK"
git init -q ics
cd ics
git remote add origin https://github.com/schwabe/ics-openvpn
git fetch -q --depth 1 origin "$ICS_COMMIT"
git checkout -q FETCH_HEAD
git submodule update --init --depth 1 \
  main/src/main/cpp/openvpn \
  main/src/main/cpp/openssl \
  main/src/main/cpp/lz4

CPP="$WORK/ics/main/src/main/cpp"
cp "$HERE/CMakeLists.txt" "$CPP/CMakeLists.txt"

for ABI in $ABIS; do
  echo "=== $ABI ==="
  cmake -S "$CPP" -B "$WORK/build-$ABI" -G Ninja \
    -DCMAKE_TOOLCHAIN_FILE="$NDK/build/cmake/android.toolchain.cmake" \
    -DANDROID_ABI="$ABI" \
    -DANDROID_PLATFORM=android-26 \
    -DCMAKE_BUILD_TYPE=Release \
    -DCMAKE_LIBRARY_OUTPUT_DIRECTORY="$OUT/$ABI" \
    -DCMAKE_RUNTIME_OUTPUT_DIRECTORY="$OUT/$ABI"
  cmake --build "$WORK/build-$ABI" --target libovpnexec.so -j"$(nproc)"
  "$NDK"/toolchains/llvm/prebuilt/linux-x86_64/bin/llvm-strip --strip-unneeded "$OUT/$ABI"/*.so
  # Только то, что нужно приложению
  find "$OUT/$ABI" -type f ! -name 'libopenvpn.so' ! -name 'libovpnexec.so' -delete
done

ls -la "$OUT"/*
