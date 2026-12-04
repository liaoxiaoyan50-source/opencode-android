#!/usr/bin/env bash
set -Eeuo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
SMOKE="${ROOT}/scripts/ci-smoke-16kb.sh"
TMP="$(mktemp -d)"
trap 'rm -rf "$TMP"' EXIT
mkdir -p "${TMP}/bin" "${TMP}/apk/lib/arm64-v8a"
printf 'fixture-so\n' > "${TMP}/apk/lib/arm64-v8a/libproot.so"
printf 'fixture-so\n' > "${TMP}/apk/lib/arm64-v8a/libproot-loader.so"
printf 'fixture-so\n' > "${TMP}/apk/lib/arm64-v8a/libqemu_aarch64.so"
python3 - "${TMP}/app.apk" "${TMP}/apk" <<'PY'
import pathlib
import sys
import zipfile
apk, root = pathlib.Path(sys.argv[1]), pathlib.Path(sys.argv[2])
with zipfile.ZipFile(apk, "w") as archive:
    for path in sorted(root.rglob("*")):
        if path.is_file():
            archive.write(path, path.relative_to(root).as_posix())
    # Keep the fixture large enough to catch ZIP-listing pipelines that SIGPIPE under pipefail.
    for index in range(2048):
        archive.writestr("zz-fixture/" + f"{index:04d}-" + "x" * 160 + ".txt", b"x")
PY
printf 'test target apk\n' > "${TMP}/target.apk"
printf 'instrumentation apk\n' > "${TMP}/instrumentation.apk"

grep -Fq 'script: bash scripts/ci-smoke-16kb.sh' "${ROOT}/.github/workflows/release.yml" || {
  echo 'FAIL: emulator-runner must invoke the standalone smoke script with one command' >&2
  exit 1
}
grep -Fq 'am instrument' "${SMOKE}" || {
  echo 'FAIL: native runtime smoke must execute inside the target Android app process' >&2
  exit 1
}
if grep -Fq 'legacyNativeLibraryDir' "${SMOKE}"; then
  echo 'FAIL: smoke script must not substitute legacyNativeLibraryDir for applicationInfo.nativeLibraryDir' >&2
  exit 1
fi

cat > "${TMP}/bin/adb" <<'MOCK_ADB'
#!/usr/bin/env bash
set -Eeuo pipefail
printf '%s\n' "$*" >> "${MOCK_ADB_CALLS:?}"
case "$*" in
  *"getconf PAGESIZE"*) printf '%s\r\n' "${MOCK_PAGE_SIZE:-16384}" ;;
  *"getprop ro.product.cpu.abilist"*) printf '%s\r\n' "${MOCK_DEVICE_ABIS:-x86_64,x86}" ;;
  *"getprop ro.dalvik.vm.native.bridge"*) printf '%s\r\n' "${MOCK_NATIVE_BRIDGE:-0}" ;;
  *"getprop ro.dalvik.vm.isa.arm64"*) printf '%s\r\n' "${MOCK_ARM64_ISA:-}" ;;
  *"logcat -c"*) exit 0 ;;
  *"logcat -d"*) printf 'MOCK_LOGCAT_CRASH: translated app process aborted before test completed\n'; exit 0 ;;
  *"am instrument"*)
    if [[ "${MOCK_INSTRUMENT_CRASH:-0}" == "1" ]]; then
      printf 'INSTRUMENTATION_RESULT: shortMsg=Process crashed.\n'
      exit 0
    fi
    printf 'INSTRUMENTATION_STATUS: stream=ProotRuntimeSmokeTest\n'
    if [[ "$*" == *"disable_proot_seccomp 1"* ]]; then
      printf 'PROOT_NO_SECCOMP=1\n'
    else
      printf 'PROOT_NO_SECCOMP=unset\n'
    fi
    if [[ "${MOCK_INSTRUMENT_RC:-0}" == "0" ]]; then
      printf 'OK (1 test)\n'
    else
      printf 'FAILURES!!!\n'
    fi
    exit "${MOCK_INSTRUMENT_RC:-0}"
    ;;
  *"install -r"*) exit "${MOCK_INSTALL_RC:-0}" ;;
  *"uninstall"*) exit 0 ;;
  *) exit 0 ;;
esac
MOCK_ADB
chmod +x "${TMP}/bin/adb"

# APKs missing a native library should fail with precise diagnostic output.
python3 - "${TMP}/missing-loader.apk" "${TMP}/apk" <<'PY'
import pathlib, sys, zipfile
apk, root = pathlib.Path(sys.argv[1]), pathlib.Path(sys.argv[2])
with zipfile.ZipFile(apk, "w") as archive:
    for path in sorted(root.rglob("*")):
        if path.is_file() and path.name != "libproot-loader.so":
            archive.write(path, path.relative_to(root).as_posix())
PY
if PATH="${TMP}/bin:${PATH}" MOCK_PAGE_SIZE=16384 MOCK_ADB_CALLS="${TMP}/missing-loader.calls" \
  bash "$SMOKE" "${TMP}/missing-loader.apk" "${TMP}/target.apk" "${TMP}/instrumentation.apk" \
  > "${TMP}/missing-loader.log" 2>&1; then
  echo 'FAIL: APK missing loader entry unexpectedly passed validation' >&2
  exit 1
fi
grep -q 'APK_NATIVE_ENTRIES:' "${TMP}/missing-loader.log"
grep -q 'APK 原生库条目为空或不存在: lib/arm64-v8a/libproot-loader.so' "${TMP}/missing-loader.log"

# An x86_64 image without ARM64 execution support must not claim execution coverage.
PATH="${TMP}/bin:${PATH}" MOCK_PAGE_SIZE=16384 MOCK_DEVICE_ABIS=x86_64 \
  MOCK_NATIVE_BRIDGE=0 MOCK_ARM64_ISA='' MOCK_ADB_CALLS="${TMP}/unsupported.calls" \
  bash "$SMOKE" "${TMP}/app.apk" "${TMP}/target.apk" "${TMP}/instrumentation.apk" \
  > "${TMP}/unsupported.log" 2>&1
grep -q 'NATIVE_RUNTIME_CHECK=skipped' "${TMP}/unsupported.log"
if grep -q 'am instrument' "${TMP}/unsupported.calls"; then
  echo 'FAIL: unsupported x86_64 emulator unexpectedly ran ARM64 instrumentation' >&2
  exit 1
fi

# An x86_64 image with an ARM64 translation bridge still does not provide native
# ARM64 runtime coverage. Keep the 16KB static APK gates, report an explicit skip,
# and do not launch the known-crashing translated PRoot test.
PATH="${TMP}/bin:${PATH}" MOCK_PAGE_SIZE=16384 MOCK_DEVICE_ABIS=x86_64,arm64-v8a \
  MOCK_NATIVE_BRIDGE=libndk_translation.so MOCK_ARM64_ISA=x86_64 \
  MOCK_ADB_CALLS="${TMP}/translated.calls" \
  bash "$SMOKE" "${TMP}/app.apk" "${TMP}/target.apk" "${TMP}/instrumentation.apk" \
  > "${TMP}/translated.log" 2>&1
grep -q 'ARM64_TRANSLATION=libndk_translation.so' "${TMP}/translated.log"
grep -q 'APK_ABIS=arm64-v8a' "${TMP}/translated.log"
grep -q 'NATIVE_RUNTIME_CHECK=skipped-translated-abi' "${TMP}/translated.log"
grep -q 'runtime execution remains unverified' "${TMP}/translated.log"
if grep -q 'am instrument' "${TMP}/translated.calls"; then
  echo 'FAIL: translated ARM64 emulator unexpectedly claimed runtime coverage' >&2
  exit 1
fi

# A direct ARM64 device uses the same target-process verification.
PATH="${TMP}/bin:${PATH}" MOCK_PAGE_SIZE=16384 MOCK_DEVICE_ABIS=arm64-v8a \
  MOCK_NATIVE_BRIDGE=0 MOCK_ARM64_ISA='' MOCK_ADB_CALLS="${TMP}/arm64.calls" \
  bash "$SMOKE" "${TMP}/app.apk" "${TMP}/target.apk" "${TMP}/instrumentation.apk" \
  > "${TMP}/arm64.log" 2>&1
grep -q 'NATIVE_RUNTIME_CHECK=executed' "${TMP}/arm64.log"
grep -q 'APK_ABIS=arm64-v8a' "${TMP}/arm64.log"
grep -q 'PROOT_NO_SECCOMP=unset' "${TMP}/arm64.log"
if grep -q 'disable_proot_seccomp' "${TMP}/arm64.calls"; then
  echo 'FAIL: native ARM64 smoke must retain the default PRoot seccomp acceleration' >&2
  exit 1
fi
grep -q 'am instrument' "${TMP}/arm64.calls"

# Instrumentation failure must fail the smoke job rather than being treated as a warning.
if PATH="${TMP}/bin:${PATH}" MOCK_PAGE_SIZE=16384 MOCK_DEVICE_ABIS=arm64-v8a \
  MOCK_NATIVE_BRIDGE=0 MOCK_ARM64_ISA='' MOCK_INSTRUMENT_RC=1 \
  MOCK_ADB_CALLS="${TMP}/instrumentation-failure.calls" \
  bash "$SMOKE" "${TMP}/app.apk" "${TMP}/target.apk" "${TMP}/instrumentation.apk" \
  > "${TMP}/instrumentation-failure.log" 2>&1; then
  echo 'FAIL: failed PRoot instrumentation unexpectedly passed' >&2
  exit 1
fi
grep -q 'instrumentation failed' "${TMP}/instrumentation-failure.log"

# A native crash may make am instrument return zero without printing test output.
# The smoke wrapper must classify it as a process crash and preserve logcat evidence.
if PATH="${TMP}/bin:${PATH}" MOCK_PAGE_SIZE=16384 MOCK_DEVICE_ABIS=arm64-v8a \
  MOCK_NATIVE_BRIDGE=0 MOCK_ARM64_ISA='' MOCK_INSTRUMENT_CRASH=1 \
  MOCK_ADB_CALLS="${TMP}/instrumentation-crash.calls" \
  bash "${SMOKE}" "${TMP}/app.apk" "${TMP}/target.apk" "${TMP}/instrumentation.apk" \
  > "${TMP}/instrumentation-crash.log" 2>&1; then
  echo 'FAIL: crashed PRoot instrumentation unexpectedly passed' >&2
  exit 1
fi
grep -q 'Instrumentation process crashed' "${TMP}/instrumentation-crash.log"
grep -q 'MOCK_LOGCAT_CRASH' "${TMP}/instrumentation-crash.log"
grep -q 'logcat -c' "${TMP}/instrumentation-crash.calls"
grep -q 'logcat -d' "${TMP}/instrumentation-crash.calls"

if PATH="${TMP}/bin:${PATH}" MOCK_PAGE_SIZE=4096 MOCK_ADB_CALLS="${TMP}/wrong-page.calls" \
  bash "$SMOKE" "${TMP}/app.apk" "${TMP}/target.apk" "${TMP}/instrumentation.apk" \
  > "${TMP}/wrong-page-size.log" 2>&1; then
  echo 'FAIL: 4 KB page image unexpectedly passed' >&2
  exit 1
fi
grep -q 'PAGESIZE=4096 != 16384' "${TMP}/wrong-page-size.log"

echo 'PASS: 16KB app-process native runtime smoke regression tests'
