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
  echo 'FAIL: emulator-runner must invoke the standalone smoke script with one command' >&2; exit 1;
}
cat > "${TMP}/bin/adb" <<'MOCK_ADB'
#!/usr/bin/env bash
set -Eeuo pipefail
case "$*" in
  *"getconf PAGESIZE"*) printf '%s\r\n' "${MOCK_PAGE_SIZE:-16384}" ;;
  *"getprop ro.product.cpu.abilist"*) printf '%s\r\n' "${MOCK_DEVICE_ABIS:-x86_64,x86}" ;;
  *"install -r"*) exit "${MOCK_INSTALL_RC:-0}" ;;
  *"dumpsys package"*) printf '  nativeLibraryDir=%s\r\n' "${MOCK_LIBDIR-/data/app/mock/lib/arm64}" ;;
  *"libproot.so"*) exit "${MOCK_LOADER_RC:-0}" ;;
  *) exit 0 ;;
esac
MOCK_ADB
chmod +x "${TMP}/bin/adb"
# Expected x86_64-vs-arm64 mismatch is an explicit skip, not a warning.
PATH="${TMP}/bin:${PATH}" MOCK_PAGE_SIZE=16384 MOCK_DEVICE_ABIS=x86_64 \
  bash "$SMOKE" "${TMP}/app.apk" > "${TMP}/abi-mismatch.log" 2>&1
grep -q 'APK_ABIS=arm64-v8a' "${TMP}/abi-mismatch.log"
grep -q 'DEVICE_ABIS=x86_64' "${TMP}/abi-mismatch.log"
grep -q 'NATIVE_RUNTIME_CHECK=skipped' "${TMP}/abi-mismatch.log"
! grep -q '::warning::' "${TMP}/abi-mismatch.log" || { echo 'FAIL: expected ABI mismatch reported as warning' >&2; exit 1; }
# A matching ABI must verify nativeLibraryDir and execute PRoot.
PATH="${TMP}/bin:${PATH}" MOCK_PAGE_SIZE=16384 MOCK_DEVICE_ABIS=arm64-v8a \
  MOCK_LIBDIR=/data/app/mock/lib/arm64 MOCK_LOADER_RC=0 \
  bash "$SMOKE" "${TMP}/app.apk" > "${TMP}/arm64-ok.log" 2>&1
grep -q 'NATIVE_RUNTIME_CHECK=executed' "${TMP}/arm64-ok.log"
grep -q 'libproot + external loader OK' "${TMP}/arm64-ok.log"
# If ABI matches but PackageManager returns an empty nativeLibraryDir, fail.
if PATH="${TMP}/bin:${PATH}" MOCK_PAGE_SIZE=16384 MOCK_DEVICE_ABIS=arm64-v8a \
  MOCK_LIBDIR='' bash "$SMOKE" "${TMP}/app.apk" > "${TMP}/missing-libdir.log" 2>&1; then
  echo 'FAIL: matching ABI with empty nativeLibraryDir unexpectedly passed' >&2; exit 1
fi
grep -q 'ABI 匹配但 nativeLibraryDir 为空' "${TMP}/missing-libdir.log"
if PATH="${TMP}/bin:${PATH}" MOCK_PAGE_SIZE=4096 \
  bash "$SMOKE" "${TMP}/app.apk" > "${TMP}/wrong-page-size.log" 2>&1; then
  echo 'FAIL: 4 KB page image unexpectedly passed' >&2; exit 1
fi
grep -q 'PAGESIZE=4096 != 16384' "${TMP}/wrong-page-size.log"
echo 'PASS: 16KB smoke script regression tests'
