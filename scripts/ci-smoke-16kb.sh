#!/usr/bin/env bash
set -Eeuo pipefail

APK_PATH="${1:-apks/full/release/app-full-release.apk}"
TEST_APP_APK="${2:-}"
TEST_APK="${3:-}"
PACKAGE_NAME="${PACKAGE_NAME:-dev.opencode.mobile}"
TEST_PACKAGE_NAME="${TEST_PACKAGE_NAME:-dev.opencode.mobile.test}"
INSTRUMENTATION_RUNNER="${INSTRUMENTATION_RUNNER:-androidx.test.runner.AndroidJUnitRunner}"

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

APK_ENTRIES="$(unzip -Z1 "$APK_PATH")" || fail "无法读取 APK ZIP 目录: $APK_PATH"
echo "APK_PATH=$APK_PATH"
echo "APK_SIZE_BYTES=$(stat -c '%s' "$APK_PATH")"
echo "APK_SHA256=$(sha256sum "$APK_PATH" | cut -d' ' -f1)"
echo "APK_NATIVE_ENTRIES:"
printf '%s\n' "$APK_ENTRIES" | awk -F/ 'NF == 3 && $1 == "lib" && $3 ~ /\.so$/ {print "  " $0}'
APK_ABIS="$(printf '%s\n' "$APK_ENTRIES" | awk -F/ 'NF == 3 && $1 == "lib" && $3 ~ /\.so$/ {print $2}' | sort -u)"
[[ -n "$APK_ABIS" ]] || fail "APK 内未找到 lib/<abi>/*.so 原生库"

VERIFY_TMP="$(mktemp -d)"
trap 'rm -rf "$VERIFY_TMP"' EXIT
for required in libproot.so libproot-loader.so libqemu_aarch64.so; do
  entry="lib/arm64-v8a/${required}"
  extracted="${VERIFY_TMP}/${required}"
  if ! grep -Fxq "$entry" <<< "$APK_ENTRIES"; then
    fail "APK 原生库条目为空或不存在: $entry"
  fi
  if ! unzip -p "$APK_PATH" "$entry" > "$extracted"; then
    fail "APK 无法提取原生库条目: $entry"
  fi
  [[ -s "$extracted" ]] || fail "APK 原生库条目为空或不存在: $entry"
  echo "APK_ENTRY_OK=$entry ($(stat -c '%s' "$extracted") bytes)"
done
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

# Some x86_64 Android images run ARM64 APK processes through libndk_translation.
# In that case the ARM64 executable must be tested from the translated app process,
# not by invoking it directly from the x86_64 ADB shell.
NATIVE_BRIDGE="$(adb shell getprop ro.dalvik.vm.native.bridge | tr -d '\r\n')"
ARM64_ISA="$(adb shell getprop ro.dalvik.vm.isa.arm64 | tr -d '\r\n')"
ARM64_TRANSLATION=0
if [[ -n "$NATIVE_BRIDGE" && "$NATIVE_BRIDGE" != "0" && -n "$ARM64_ISA" ]] \
  && printf '%s\n' "$APK_ABIS" | grep -Fxq "arm64-v8a"; then
  ARM64_TRANSLATION=1
  echo "ARM64_TRANSLATION=${NATIVE_BRIDGE}"
  echo "ARM64_TRANSLATION_ISA=${ARM64_ISA}"
fi

# libndk_translation currently cannot forward PR_SET_SECCOMP for translated ARM64
# guests. PRoot's PROOT_NO_SECCOMP switch disables only its optional seccomp
# acceleration; ptrace-based syscall tracing and the real guest execution remain
# enabled. Apply this compatibility switch only to the instrumentation process.
INSTRUMENTATION_ARGS=()
if [[ "$ARM64_TRANSLATION" -eq 1 ]]; then
  INSTRUMENTATION_ARGS=(-e disable_proot_seccomp 1)
  echo "PROOT_TRANSLATION_COMPAT=PROOT_NO_SECCOMP"
else
  echo "PROOT_TRANSLATION_COMPAT=none"
fi

CAN_RUN_ARM64=0
if [[ "$ABI_MATCH" -eq 1 || "$ARM64_TRANSLATION" -eq 1 ]]; then
  CAN_RUN_ARM64=1
fi

if [[ "$CAN_RUN_ARM64" -eq 1 ]]; then
  [[ -s "$TEST_APP_APK" ]] || fail "缺少 Lite Debug 测试目标 APK: ${TEST_APP_APK:-<未提供>}"
  [[ -s "$TEST_APK" ]] || fail "缺少 Android instrumentation APK: ${TEST_APK:-<未提供>}"

  echo "运行 Android app-process PRoot smoke: ${TEST_PACKAGE_NAME}/${INSTRUMENTATION_RUNNER}"
  adb uninstall "$TEST_PACKAGE_NAME" >/dev/null 2>&1 || true
  adb uninstall "$PACKAGE_NAME" >/dev/null 2>&1 || true
  adb install -r "$TEST_APP_APK" || fail "无法安装 app-process smoke 目标 APK"
  adb install -r -t "$TEST_APK" || fail "无法安装 Android instrumentation APK（包括 testOnly 测试包）"

  # Clear prior app-install noise so any process/native crash belongs to this test run.
  adb logcat -c >/dev/null 2>&1 || true
  set +e
  INSTRUMENTATION_OUTPUT="$(adb shell am instrument -w -r "\${INSTRUMENTATION_ARGS[@]}" "\${TEST_PACKAGE_NAME}/\${INSTRUMENTATION_RUNNER}" 2>&1)"
  INSTRUMENTATION_RC=$?
  set -e
  printf '%s\n' "$INSTRUMENTATION_OUTPUT"

  dump_instrumentation_logcat() {
    echo "=== Android logcat (last 500 lines; instrumentation failure diagnostics) ===" >&2
    adb logcat -d -v threadtime -t 500 2>&1 || true
    echo "=== End Android logcat ===" >&2
  }

  if [[ "$INSTRUMENTATION_RC" -ne 0 ]] \
    || printf '%s\n' "$INSTRUMENTATION_OUTPUT" | grep -Fq 'INSTRUMENTATION_RESULT: shortMsg=Process crashed.'; then
    echo "Instrumentation process crashed or returned exit code $INSTRUMENTATION_RC" >&2
    dump_instrumentation_logcat
    fail "PRoot app-process instrumentation failed (exit=$INSTRUMENTATION_RC)"
  fi

  if [[ "$ARM64_TRANSLATION" -eq 1 ]]; then
    if ! printf '%s\n' "$INSTRUMENTATION_OUTPUT" | grep -Fq 'PROOT_NO_SECCOMP=1'; then
      echo "translated ARM64 instrumentation omitted the seccomp compatibility marker" >&2
      dump_instrumentation_logcat
      fail "translated ARM64 smoke did not confirm the PRoot seccomp compatibility switch"
    fi
  else
    if ! printf '%s\n' "$INSTRUMENTATION_OUTPUT" | grep -Fq 'PROOT_NO_SECCOMP=unset'; then
      echo "native ARM64 instrumentation changed the default PRoot seccomp mode" >&2
      dump_instrumentation_logcat
      fail "native ARM64 smoke unexpectedly changed the default PRoot seccomp mode"
    fi
  fi

  if ! printf '%s\n' "$INSTRUMENTATION_OUTPUT" | grep -Eq 'OK \([0-9]+ tests?\)'; then
    echo "Android instrumentation did not report a passing test" >&2
    dump_instrumentation_logcat
    fail "PRoot app-process instrumentation did not report a passing test"
  fi
  echo "NATIVE_RUNTIME_CHECK=executed"
else
  echo "NATIVE_RUNTIME_CHECK=skipped"
  echo "INFO: 16 KB image has no ARM64 ABI or ARM64 native bridge; PRoot execution is not supported by this emulator."
  echo "INFO: ARM64 ELF alignment is still enforced by Gate 1/1b."
fi

# Verify the exact Full Release APK can still be installed after the instrumentation run.
adb uninstall "$TEST_PACKAGE_NAME" >/dev/null 2>&1 || true
adb uninstall "$PACKAGE_NAME" >/dev/null 2>&1 || true
if adb install -r "$APK_PATH"; then
  echo "RELEASE_APK_INSTALL=success"
else
  if [[ "$CAN_RUN_ARM64" -eq 0 ]]; then
    echo "RELEASE_APK_INSTALL=unsupported-abi"
    echo "INFO: Full APK is ARM64-only and this emulator has no ARM64 execution support."
  else
    fail "模拟器具备 ARM64 ABI/native bridge 支持，但 Full Release APK 安装失败"
  fi
fi

echo "16 KB emulator smoke completed"
