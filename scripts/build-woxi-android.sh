#!/usr/bin/env bash
set -euo pipefail

REPO_ROOT="$(cd "$(dirname "$0")/.." && pwd)"
WOXI_SRC="${WOXI_SRC:?Set WOXI_SRC to the local Woxi repository path}"
ANDROID_SDK_ROOT="${ANDROID_SDK_ROOT:-${ANDROID_HOME:-$HOME/Android/Sdk}}"
NDK_DIR="${ANDROID_NDK_HOME:-$(ls -d "$ANDROID_SDK_ROOT"/ndk/* | sort -V | tail -n 1)}"
TOOLCHAIN_BIN="$NDK_DIR/toolchains/llvm/prebuilt/linux-x86_64/bin"
API_LEVEL="${ANDROID_API_LEVEL:-26}"
PROFILE="${WOXI_CARGO_PROFILE:-studio}"
OUT_PATH="$REPO_ROOT/androidApp/src/main/jniLibs/arm64-v8a/libwoxi_cli.so"

export CC_aarch64_linux_android="$TOOLCHAIN_BIN/aarch64-linux-android${API_LEVEL}-clang"
export CXX_aarch64_linux_android="$TOOLCHAIN_BIN/aarch64-linux-android${API_LEVEL}-clang++"
export AR_aarch64_linux_android="$TOOLCHAIN_BIN/llvm-ar"
export CARGO_TARGET_AARCH64_LINUX_ANDROID_LINKER="$CC_aarch64_linux_android"
export CARGO_TARGET_AARCH64_LINUX_ANDROID_AR="$AR_aarch64_linux_android"
export CARGO_PROFILE_STUDIO_LTO="${CARGO_PROFILE_STUDIO_LTO:-false}"
export CARGO_PROFILE_STUDIO_OPT_LEVEL="${CARGO_PROFILE_STUDIO_OPT_LEVEL:-2}"
export CARGO_PROFILE_STUDIO_CODEGEN_UNITS="${CARGO_PROFILE_STUDIO_CODEGEN_UNITS:-4}"
export CARGO_PROFILE_STUDIO_STRIP="${CARGO_PROFILE_STUDIO_STRIP:-symbols}"

cargo build \
  --manifest-path "$WOXI_SRC/Cargo.toml" \
  --target aarch64-linux-android \
  --profile "$PROFILE" \
  --bin woxi

BUILT_BIN="$WOXI_SRC/target/aarch64-linux-android/$PROFILE/woxi"
mkdir -p "$(dirname "$OUT_PATH")"
cp "$BUILT_BIN" "$OUT_PATH"
"$TOOLCHAIN_BIN/llvm-strip" "$OUT_PATH"
chmod 755 "$OUT_PATH"

ls -lh "$OUT_PATH"
file "$OUT_PATH"
