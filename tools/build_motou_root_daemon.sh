#!/bin/sh

# Build the ARMv7/API19 root daemon used by MotouRemote on MagicCast_M18C.

set -eu

SCRIPT_DIR=$(CDPATH= cd -- "$(dirname -- "$0")" && pwd)
NDK_DIR=${ANDROID_NDK_HOME:-/Users/liu/Library/Android/sdk/ndk/25.2.9519653}
TOOLCHAIN=$NDK_DIR/toolchains/llvm/prebuilt/darwin-x86_64
CC=$TOOLCHAIN/bin/armv7a-linux-androideabi19-clang
STRIP=$TOOLCHAIN/bin/llvm-strip
OUTPUT_DIR=$SCRIPT_DIR/bin
OUTPUT=$OUTPUT_DIR/motou-rootd
CLIENT_OUTPUT=$OUTPUT_DIR/motou-rootctl

[ -x "$CC" ] || { echo "Android NDK compiler not found: $CC" >&2; exit 1; }

mkdir -p "$OUTPUT_DIR"
"$CC" \
    -std=c11 -Os -fPIE -pie \
    -fstack-protector-strong -D_FORTIFY_SOURCE=2 \
    -Wall -Wextra -Werror \
    -Wl,-z,relro,-z,now -Wl,--build-id=none \
    "$SCRIPT_DIR/motou_root_daemon.c" -o "$OUTPUT"
"$STRIP" --strip-all "$OUTPUT"
chmod 0755 "$OUTPUT"

"$CC" \
    -std=c11 -Os -fPIE -pie \
    -fstack-protector-strong -D_FORTIFY_SOURCE=2 \
    -Wall -Wextra -Werror \
    -Wl,-z,relro,-z,now -Wl,--build-id=none \
    "$SCRIPT_DIR/motou_rootctl.c" -o "$CLIENT_OUTPUT"
"$STRIP" --strip-all "$CLIENT_OUTPUT"
chmod 0755 "$CLIENT_OUTPUT"

file "$OUTPUT"
shasum -a 256 "$OUTPUT"
file "$CLIENT_OUTPUT"
shasum -a 256 "$CLIENT_OUTPUT"
