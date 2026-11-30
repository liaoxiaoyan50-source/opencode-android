#!/usr/bin/env bash
set -Eeuo pipefail
APK_PATH="${1:-apks/full/release/app-full-release.apk}"
PACKAGE_NAME="${PACKAGE_NAME:-dev.opencode.mobile}"
fail() { echo "::error::$*" >&2; exit 1; }
command -v adb >/dev/null 2>&1 || fail "adb 不可用"
command -v unzip >/dev/null 2>&1 || fail "unzip 不可用，无法读取 APK ABI"
[[ -s "$APK_PATH" ]] || fail "Full APK 不存在或为空: $APK_PATH"
PAGE_SIZE="$(adb shell getconf PAGESIZE | tr -d '\r\n')"
echo "PAGESIZE=${PAGE_SIZE}"
[[ "$PAGE_SIZE" == "16384" ]] || fail "PAGESIZE=${PAGE_SIZE} != 16384，当前不是 16 KB page 镜像"
# Compare the actual APK native-library ABIs with the emulator's supported ABIs.
# The production APK is intentionally arm64-v8a-only; the current hosted 16 KB
# emulator is x86_64, so native execution is not a valid assertion on that image.
APK_ABIS="$(unzip -Z1 "$APK_PATH" | awk -F/ 'NF == 3 && $1 == "lib" && $3 ~ /\.so$/ {print $2}' | sort -u)"
[[ -n "$APK_ABIS" ]] || fail "APK 内未找到 lib/<abi>/*.so 原生库"
DEVICE_ABIS="$(adb shell getprop ro.product.cpu.abilist | tr -d '\r' | tr ',' '\n' | sed '/^[[:space:]]*$/d')"
[[ -n "$DEVICE_ABIS" ]] || fail "无法读取模拟器支持的 ABI 列表"
echo "APK_ABIS=$(printf '%s' "$APK_ABIS" | paste -sd, -)"
echo "DEVICE_ABIS=$(printf '%s' "$DEVICE_ABIS" | paste -sd, -)"
ABI_MATCH=0
while IFS= read -r apk_abi; do
  [[ -n "$apk_abi" ]] || continue
  if printf '%s\n' "$DEVICE_ABIS" | grep -Fxq "$apk_abi"; then ABI_MATCH=1; break; fi
done <<< "$APK_ABIS"
if adb install -r "$APK_PATH"; then
  if [[ "$ABI_MATCH" -eq 0 ]]; then
    echo "NATIVE_RUNTIME_CHECK=skipped"
    echo "INFO: APK 与 16 KB 模拟器没有共同 ABI；已验证页面大小和 APK 安装，跳过不适用的 PRoot 执行检查。"
    echo "INFO: ARM64 ELF 对齐由 Gate 1/1b 验证；native runtime execution 需 arm64-v8a 设备/模拟器。"
  else
    LIBDIR="$(adb shell dumpsys package "$PACKAGE_NAME" | tr -d '\r' | sed -n '/nativeLibraryDir=/{s/.*nativeLibraryDir=\([^ ]*\).*/\1/p;q;}')"
    echo "nativeLibraryDir=${LIBDIR}"
    [[ -n "$LIBDIR" ]] || fail "ABI 匹配但 nativeLibraryDir 为空（package=${PACKAGE_NAME}，APK_ABIS=$(printf '%s' "$APK_ABIS" | paste -sd, -)）"
    adb shell "[ -x '${LIBDIR}/libproot.so' ] && [ -x '${LIBDIR}/libproot-loader.so' ] && '${LIBDIR}/libproot.so' --version" \
      || fail "nativeLibraryDir 中 PRoot/外置 loader 不存在、不可执行或 libproot --version 失败: ${LIBDIR}"
    echo "NATIVE_RUNTIME_CHECK=executed"
    echo "libproot + external loader OK: ${LIBDIR}"
  fi
else
  if [[ "$ABI_MATCH" -eq 0 ]]; then
    echo "NATIVE_RUNTIME_CHECK=skipped"
    echo "INFO: APK 安装在 ABI 不匹配的 16 KB 模拟器上失败；原生执行检查不适用。"
    echo "INFO: ARM64 ELF 对齐由 Gate 1/1b 验证。"
  else
    fail "ABI 匹配但 Full APK 安装失败"
  fi
fi
echo "16 KB emulator smoke completed"
