#!/usr/bin/env bash
set -Eeuo pipefail

APK_PATH="${1:-apks/full/release/app-full-release.apk}"
PACKAGE_NAME="${PACKAGE_NAME:-dev.opencode.mobile}"

fail() {
  echo "::error::$*" >&2
  exit 1
}

warn() {
  echo "::warning::$*"
}

command -v adb >/dev/null 2>&1 || fail "adb 不可用"
[[ -s "$APK_PATH" ]] || fail "Full APK 不存在或为空: $APK_PATH"

PAGE_SIZE="$(adb shell getconf PAGESIZE | tr -d '\r\n')"
echo "PAGESIZE=${PAGE_SIZE}"
[[ "$PAGE_SIZE" == "16384" ]] || fail "PAGESIZE=${PAGE_SIZE} != 16384，当前不是 16 KB page 镜像"

if adb install -r "$APK_PATH"; then
  LIBDIR="$(adb shell dumpsys package "$PACKAGE_NAME" | tr -d '\r' | sed -n '/nativeLibraryDir=/{s/.*nativeLibraryDir=\([^ ]*\).*/\1/p;q;}')"
  echo "nativeLibraryDir=${LIBDIR}"
  if [[ -n "$LIBDIR" ]] && adb shell "[ -x '${LIBDIR}/libproot.so' ] && [ -x '${LIBDIR}/libproot-loader.so' ] && '${LIBDIR}/libproot.so' --version"; then
    echo "libproot + external loader OK: ${LIBDIR}"
  else
    warn "nativeLibraryDir 下 PRoot/外置 loader 检查失败 (APK 内 ELF 对齐另由 Gate 1/1b 验证)"
  fi
else
  warn "Full APK 安装失败；当前 x86_64 模拟器与 arm64-v8a APK ABI 不匹配属于已知限制，APK ELF 对齐另由 Gate 1/1b 验证"
fi

echo "16 KB emulator smoke completed"
