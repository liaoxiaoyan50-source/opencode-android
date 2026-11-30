#!/usr/bin/env bash
set -Eeuo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
SMOKE="${ROOT}/scripts/ci-smoke-16kb.sh"
TMP="$(mktemp -d)"
trap 'rm -rf "$TMP"' EXIT
mkdir -p "${TMP}/bin" "${TMP}/apk/lib/arm64-v8a"
printf 'fixture-so\n' > "${TMP}/apk/lib/arm64-v8a/libproot.so"
printf 'fixture-so\n' > "${TMP}/apk/lib/arm64-v8a/libproot-loader.so"
python3 - "${TMP}/app.apk" "${TMP}/apk" <<'PY'
import pathlib
import sys
import zipfile
apk, root = pathlib.Path(sys.argv[1]), pathlib.Path(sys.argv[2])
with zipfile.ZipFile(apk, "w") as archive:
    for path in sorted(root.rglob("*")):
        if path.is_file():
            archive.write(path, path.relative_to(root).as_posix())
PY

grep -Fq 'script: bash scripts/ci-smoke-16kb.sh' "${ROOT}/.github/workflows/release.yml" || {
  echo 'FAIL: emulator-runner must invoke the standalone smoke script with one command' >&2
  exit 1
}

cat > "${TMP}/bin/adb" <<'MOCK_ADB'
#!/usr/bin/env bash
set -Eeuo pipefail
case "$*" in
  *"getconf PAGESIZE"*) printf '%s\r\n' "${MOCK_PAGE_SIZE:-16384}" ;;
  *"getprop ro.product.cpu.abilist"*) printf '%s\r\n' "${MOCK_DEVICE_ABIS:-x86_64,x86}" ;;
  *"getprop ro.dalvik.vm.native.bridge"*) printf '%s\r\n' "${MOCK_NATIVE_BRIDGE:-0}" ;;
  *"getprop ro.dalvik.vm.isa.arm64"*) printf '%s\r\n' "${MOCK_ARM64_ISA:-}" ;;
  *"install -r"*) exit "${MOCK_INSTALL_RC:-0}" ;;
  *"dumpsys package"*)
    if [[ "${MOCK_USE_LEGACY_LIBDIR:-0}" == "1" ]]; then
      printf '  legacyNativeLibraryDir=%s\r\n' "${MOCK_LIBDIR-/data/app/mock/lib/arm64}"
    else
      printf '  nativeLibraryDir=%s\r\n' "${MOCK_LIBDIR-/data/app/mock/lib/arm64}"
    fi
    ;;
  *"libproot.so"*) exit "${MOCK_LOADER_RC:-0}" ;;
  *) exit 0 ;;
esac
MOCK_ADB
chmod +x "${TMP}/bin/adb"

# No matching ABI and no native bridge: native execution is explicitly skipped.
PATH="${TMP}/bin:${PATH}" MOCK_PAGE_SIZE=16384 MOCK_DEVICE_ABIS=x86_64 \
  MOCK_NATIVE_BRIDGE=0 MOCK_ARM64_ISA='' \
  bash "$SMOKE" "${TMP}/app.apk" > "${TMP}/abi-mismatch.log" 2>&1
grep -q 'NATIVE_RUNTIME_CHECK=skipped' "${TMP}/abi-mismatch.log"
if grep -q '::warning::' "${TMP}/abi-mismatch.log"; then
  echo 'FAIL: a confirmed unsupported ABI must not be reported as a runtime warning' >&2
  exit 1
fi

# Android 15 x86_64 can expose ARM64 through libndk_translation; the smoke test
# must then resolve legacyNativeLibraryDir and attempt the real PRoot execution.
PATH="${TMP}/bin:${PATH}" MOCK_PAGE_SIZE=16384 MOCK_DEVICE_ABIS=x86_64,x86 \
  MOCK_NATIVE_BRIDGE=libndk_translation.so MOCK_ARM64_ISA=x86_64 \
  MOCK_USE_LEGACY_LIBDIR=1 MOCK_LIBDIR=/data/app/mock/lib/arm64 MOCK_LOADER_RC=0 \
  bash "$SMOKE" "${TMP}/app.apk" > "${TMP}/arm64-translation-ok.log" 2>&1
grep -q 'ARM64_TRANSLATION=libndk_translation.so' "${TMP}/arm64-translation-ok.log"
grep -q 'legacyNativeLibraryDir=/data/app/mock/lib/arm64' "${TMP}/arm64-translation-ok.log"
grep -q 'NATIVE_RUNTIME_CHECK=executed' "${TMP}/arm64-translation-ok.log"
grep -q 'libproot + external loader OK' "${TMP}/arm64-translation-ok.log"

# If a native bridge or direct ABI makes ARM64 runnable but PackageManager returns
# no usable native library directory, the check must fail instead of silently skipping.
if PATH="${TMP}/bin:${PATH}" MOCK_PAGE_SIZE=16384 MOCK_DEVICE_ABIS=x86_64 \
  MOCK_NATIVE_BRIDGE=libndk_translation.so MOCK_ARM64_ISA=x86_64 \
  MOCK_USE_LEGACY_LIBDIR=1 MOCK_LIBDIR='' \
  bash "$SMOKE" "${TMP}/app.apk" > "${TMP}/missing-libdir.log" 2>&1; then
  echo 'FAIL: ARM64 translation with empty nativeLibraryDir unexpectedly passed' >&2
  exit 1
fi
grep -q 'ARM64 可执行但 nativeLibraryDir 为空' "${TMP}/missing-libdir.log"

# Direct arm64-v8a devices are also supported.
PATH="${TMP}/bin:${PATH}" MOCK_PAGE_SIZE=16384 MOCK_DEVICE_ABIS=arm64-v8a \
  MOCK_NATIVE_BRIDGE=0 MOCK_ARM64_ISA='' MOCK_LIBDIR=/data/app/mock/lib/arm64 \
  bash "$SMOKE" "${TMP}/app.apk" > "${TMP}/arm64-direct-ok.log" 2>&1
grep -q 'NATIVE_RUNTIME_CHECK=executed' "${TMP}/arm64-direct-ok.log"

if PATH="${TMP}/bin:${PATH}" MOCK_PAGE_SIZE=4096 \
  bash "$SMOKE" "${TMP}/app.apk" > "${TMP}/wrong-page-size.log" 2>&1; then
  echo 'FAIL: 4 KB page image unexpectedly passed' >&2
  exit 1
fi
grep -q 'PAGESIZE=4096 != 16384' "${TMP}/wrong-page-size.log"

echo 'PASS: 16KB smoke script regression tests'
