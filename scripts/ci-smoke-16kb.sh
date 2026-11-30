#!/usr/bin/env bash
set -Eeuo pipefail

APK_PATH="${1:-apks/full/release/app-full-release.apk}"
PACKAGE_NAME="${PACKAGE_NAME:-dev.opencode.mobile}"

fail() {
  echo "::error::$*" >&2
  exit 1
}

command -v adb >/dev/null 2>&1 || fail "adb 不可用"
command -v unzip >/dev/null 2>&1 || fail "unzip 不可用，无法读取 APK ABI"
[[ -s "$APK_PATH" ]] || fail "Full APK 不存在或为空: $APK_PATH"

PAGE_SIZE="$(adb shell getconf PAGESIZE | tr -d '\r\n')"
echo "PAGESIZE=${PAGE_SIZE}"
[[ "$PAGE_SIZE" == "16384" ]] || fail "PAGESIZE=${PAGE_SIZE} != 16384，当前不是 16 KB page 镜像"

APK_ABIS="$(unzip -Z1 "$APK_PATH" | awk -F/ 'NF == 3 && $1 == "lib" && $3 ~ /\.so$/ {print $2}' | sort -u)"
[[ -n "$APK_ABIS" ]] || fail "APK 内未找到 lib/<abi>/*.so 原生库"
DEVICE_ABIS="$(adb shell getprop ro.product.cpu.abilist | tr -d '\r' | tr ',' '\n' | sed '/^[[:space:]]*$/d')"
[[ -n "$DEVICE_ABIS" ]] || fail "无法读取模拟器支持的 ABI 列表"
echo "APK_ABIS=$(printf '%s' "$APK_ABIS" | paste -sd, -)"
echo "DEVICE_ABIS=$(printf '%s' "$DEVICE_ABIS" | paste -sd, -)"

ABI_MATCH=0
while IFS= read -r apk_abi; do
  [[ -n "$apk_abi" ]] || continue
  if printf '%s\n' "$DEVICE_ABIS" | grep -Fxq "$apk_abi"; then
    ABI_MATCH=1
    break
  fi
done <<< "$APK_ABIS"

# Android 15 Google APIs x86_64 images may run ARM64 native code through
# libndk_translation.so. A missing arm64-v8a entry in ro.product.cpu.abilist
# alone is therefore not enough to classify the APK as ABI-incompatible.
NATIVE_BRIDGE="$(adb shell getprop ro.dalvik.vm.native.bridge | tr -d '\r\n')"
ARM64_ISA="$(adb shell getprop ro.dalvik.vm.isa.arm64 | tr -d '\r\n')"
ARM64_TRANSLATION=0
if [[ "$NATIVE_BRIDGE" != "" && "$NATIVE_BRIDGE" != "0" && "$ARM64_ISA" != "" ]] \
  && printf '%s\n' "$APK_ABIS" | grep -Fxq "arm64-v8a"; then
  ARM64_TRANSLATION=1
  echo "ARM64_TRANSLATION=${NATIVE_BRIDGE}"
  echo "ARM64_TRANSLATION_ISA=${ARM64_ISA}"
fi

if adb install -r "$APK_PATH"; then
  if [[ "$ABI_MATCH" -eq 0 && "$ARM64_TRANSLATION" -eq 0 ]]; then
    echo "NATIVE_RUNTIME_CHECK=skipped"
    echo "INFO: APK 与 16 KB 模拟器没有共同 ABI，也没有 ARM64 native bridge；已验证页面大小和 APK 安装，跳过不适用的 PRoot 执行检查。"
    echo "INFO: ARM64 ELF 对齐由 Gate 1/1b 验证；native runtime execution 需 arm64-v8a 设备或带 ARM64 native bridge 的模拟器。"
  else
    APP_DUMP="$(adb shell dumpsys package "$PACKAGE_NAME" | tr -d '\r')"
    # Android releases differ in the field name: dumpsys can expose either
    # nativeLibraryDir or legacyNativeLibraryDir.
    LIBDIR="$(printf '%s\n' "$APP_DUMP" | sed -n 's/.*nativeLibraryDir=\([^ ]*\).*/\1/p' | head -n 1)"
    LIBDIR_FIELD="nativeLibraryDir"
    if [[ -z "$LIBDIR" ]]; then
      LIBDIR="$(printf '%s\n' "$APP_DUMP" | sed -n 's/.*legacyNativeLibraryDir=\([^ ]*\).*/\1/p' | head -n 1)"
      LIBDIR_FIELD="legacyNativeLibraryDir"
    fi
    PRIMARY_ABI="$(printf '%s\n' "$APP_DUMP" | sed -n 's/.*primaryCpuAbi=\([^ ]*\).*/\1/p' | head -n 1)"
    echo "primaryCpuAbi=${PRIMARY_ABI}"
    echo "${LIBDIR_FIELD}=${LIBDIR}"
    [[ -n "$LIBDIR" && "$LIBDIR" != "null" ]] \
      || fail "ARM64 可执行但 nativeLibraryDir 为空（package=${PACKAGE_NAME}，primaryCpuAbi=${PRIMARY_ABI:-unknown}，bridge=${NATIVE_BRIDGE:-none}）"
    adb shell "[ -x '${LIBDIR}/libproot.so' ] && [ -x '${LIBDIR}/libproot-loader.so' ] && '${LIBDIR}/libproot.so' --version" \
      || fail "nativeLibraryDir 中 PRoot/外置 loader 不存在、不可执行或 libproot --version 失败: ${LIBDIR}"
    echo "NATIVE_RUNTIME_CHECK=executed"
    echo "libproot + external loader OK: ${LIBDIR}"
  fi
else
  if [[ "$ABI_MATCH" -eq 0 && "$ARM64_TRANSLATION" -eq 0 ]]; then
    echo "NATIVE_RUNTIME_CHECK=skipped"
    echo "INFO: APK 安装在无 ARM64 ABI/native bridge 的 16 KB 模拟器上失败；原生执行检查不适用。"
    echo "INFO: ARM64 ELF 对齐由 Gate 1/1b 验证。"
  else
    fail "设备 ABI/native bridge 支持 APK 架构，但 Full APK 安装失败"
  fi
fi

echo "16 KB emulator smoke completed"
