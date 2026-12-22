#!/usr/bin/env bash
# Build PRoot + loader from pinned upstream sources and copy them into
# the app's jniLibs as libproot.so / libproot-loader.so.
# ABI: SANDALWOOD_ABI=arm64-v8a (default, user APK) or x86_64 (UI-test APK).
#
# Sources (pinned, checksum-verified):
#   - termux/proot v5.1.107.105 (GPL-2.0-or-later; Android fixes)
#   - talloc 2.4.2 (LGPL-3.0-or-later; statically linked)
#
# Requires: Android NDK (ANDROID_NDK_HOME or the project-local layout),
# curl, unzip, tar, make. Builds for API 26, matching minSdk.
set -euo pipefail

ROOT="$(cd "$(dirname "$0")/.." && pwd)"
API_LEVEL=26
ABI="${SANDALWOOD_ABI:-arm64-v8a}"
case "$ABI" in
    arm64-v8a) TARGET="aarch64-linux-android" ;;
    x86_64)    TARGET="x86_64-linux-android" ;;
    *) echo "Unsupported SANDALWOOD_ABI: $ABI (use arm64-v8a or x86_64)" >&2; exit 1 ;;
esac
OUT_DIR="$ROOT/app/src/main/jniLibs/$ABI"
WORK="${PROOT_BUILD_DIR:-$ROOT/build/proot-build-$ABI}"

PROOT_VERSION="5.1.107.105"
PROOT_URL="https://github.com/termux/proot/archive/v${PROOT_VERSION}.zip"
PROOT_SHA256="d41ccba799f2998b19f13b89cf1bcc756cdd1f264f8d74f41fbf6bcf77990971"
TALLOC_VERSION="2.4.2"
TALLOC_URL="https://www.samba.org/ftp/talloc/talloc-${TALLOC_VERSION}.tar.gz"
TALLOC_SHA256="85ecf9e465e20f98f9950a52e9a411e14320bc555fa257d87697b7e7a9b1d8a6"

NDK_HOME="${ANDROID_NDK_HOME:-}"
if [ -z "$NDK_HOME" ]; then
    for candidate in "$HOME"/workspace/tools/android-sdk/ndk/*; do
        if [ -d "$candidate/toolchains/llvm" ]; then
            NDK_HOME="$candidate"
        fi
    done
fi
if [ -z "$NDK_HOME" ] || [ ! -d "$NDK_HOME/toolchains/llvm" ]; then
    echo "Android NDK not found. Set ANDROID_NDK_HOME." >&2
    exit 1
fi
TOOLCHAIN="$NDK_HOME/toolchains/llvm/prebuilt/linux-x86_64/bin"
CC="$TOOLCHAIN/${TARGET}${API_LEVEL}-clang"
AR="$TOOLCHAIN/llvm-ar"
STRIP="$TOOLCHAIN/llvm-strip"

mkdir -p "$WORK" "$OUT_DIR"
cd "$WORK"

download() {
    local url="$1" file="$2" sha="$3"
    if [ ! -f "$file" ]; then
        curl -fL --retry 3 -o "$file" "$url"
    fi
    echo "$sha  $file" | sha256sum -c -
}

download "$PROOT_URL" "proot-${PROOT_VERSION}.zip" "$PROOT_SHA256"
download "$TALLOC_URL" "talloc-${TALLOC_VERSION}.tar.gz" "$TALLOC_SHA256"

rm -rf "proot-${PROOT_VERSION}" "talloc-${TALLOC_VERSION}"
unzip -q "proot-${PROOT_VERSION}.zip"
tar xzf "talloc-${TALLOC_VERSION}.tar.gz"

# Static talloc: compile the single library source directly with a
# minimal replace.h (the full waf configure is not needed for Android).
TALLOC_DIR="$WORK/talloc-${TALLOC_VERSION}"
cat > "$WORK/replace.h" <<'EOF'
#pragma once
#include <stdlib.h>
#include <stdio.h>
#include <string.h>
#include <stdarg.h>
#include <stddef.h>
#include <stdint.h>
#include <stdbool.h>
#include <unistd.h>
#include <limits.h>
#include <errno.h>
#define HAVE_VA_COPY 1
#define HAVE_CONSTRUCTOR_ATTRIBUTE 1
#define HAVE_INTPTR_T 1
#define TALLOC_BUILD_VERSION_MAJOR 2
#define TALLOC_BUILD_VERSION_MINOR 4
#define TALLOC_BUILD_VERSION_RELEASE 2
#ifndef MIN
#define MIN(a, b) ((a) < (b) ? (a) : (b))
#endif
#ifndef MAX
#define MAX(a, b) ((a) > (b) ? (a) : (b))
#endif
EOF
"$CC" -O2 -fPIC -I"$WORK" -I"$TALLOC_DIR" \
    -c "$TALLOC_DIR/talloc.c" -o "$WORK/talloc.o"
"$AR" rcs "$WORK/libtalloc.a" "$WORK/talloc.o"

# PRoot + standalone loader. PROOT_LOADER env (set by the app probe)
# points PRoot at libproot-loader.so in nativeLibraryDir, so the
# wrapped/extracted loader path is never used on Android.
PROOT_DIR="$WORK/proot-${PROOT_VERSION}"
make -C "$PROOT_DIR/src" clean >/dev/null 2>&1 || true
make -C "$PROOT_DIR/src" \
    CC="$CC" \
    STRIP="$STRIP" \
    OBJCOPY="$TOOLCHAIN/llvm-objcopy" \
    OBJDUMP="$TOOLCHAIN/llvm-objdump" \
    CPPFLAGS="-D_FILE_OFFSET_BITS=64 -D_GNU_SOURCE -I. -I$PROOT_DIR/src -DARG_MAX=131072 -DVERSION=\\\"${PROOT_VERSION}\\\" -I$TALLOC_DIR" \
    CFLAGS="-Wall -Wextra -O2 -Wno-implicit-function-declaration -Wno-int-conversion" \
    LDFLAGS="-L$WORK -ltalloc -Wl,-z,noexecstack" \
    proot loader/loader

cp "$PROOT_DIR/src/proot" "$OUT_DIR/libproot.so"
cp "$PROOT_DIR/src/loader/loader" "$OUT_DIR/libproot-loader.so"
chmod 755 "$OUT_DIR/libproot.so" "$OUT_DIR/libproot-loader.so"
ls -lh "$OUT_DIR/libproot.so" "$OUT_DIR/libproot-loader.so"
file "$OUT_DIR/libproot.so" "$OUT_DIR/libproot-loader.so" || true
