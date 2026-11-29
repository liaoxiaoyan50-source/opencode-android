#!/usr/bin/env bash
set -Eeuo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
SMOKE="${ROOT}/scripts/ci-smoke-16kb.sh"
TMP="$(mktemp -d)"
trap 'rm -rf "$TMP"' EXIT
mkdir -p "${TMP}/bin"
printf 'test-apk\n' > "${TMP}/app.apk"

# Guard against regressing to a multiline android-emulator-runner script:
# that action executes each line in a separate /usr/bin/sh process.
grep -Fq 'script: bash scripts/ci-smoke-16kb.sh' "${ROOT}/.github/workflows/release.yml" || {
  echo 'FAIL: emulator-runner must invoke the standalone smoke script with one command' >&2
  exit 1
}

cat > "${TMP}/bin/adb" <<'MOCK_ADB'
#!/usr/bin/env bash
set -Eeuo pipefail
case "$*" in
  *"getconf PAGESIZE"*) printf '%s\r\n' "${MOCK_PAGE_SIZE:-16384}" ;;
  *"install -r"*) exit "${MOCK_INSTALL_RC:-1}" ;;
  *"dumpsys package"*) printf '  nativeLibraryDir=/data/app/mock/lib/arm64\r\n' ;;
  *"libproot.so"*) exit "${MOCK_LOADER_RC:-0}" ;;
  *) exit 0 ;;
esac
MOCK_ADB
chmod +x "${TMP}/bin/adb"

# A known x86_64-vs-arm64 install rejection must remain a warning after page-size passes.
PATH="${TMP}/bin:${PATH}" MOCK_PAGE_SIZE=16384 MOCK_INSTALL_RC=1 \
  bash "$SMOKE" "${TMP}/app.apk" > "${TMP}/abi-mismatch.log" 2>&1
grep -q 'PAGESIZE=16384' "${TMP}/abi-mismatch.log"
grep -q 'ABI 不匹配属于已知限制' "${TMP}/abi-mismatch.log"

# A non-16KB image must fail the smoke test.
if PATH="${TMP}/bin:${PATH}" MOCK_PAGE_SIZE=4096 \
  bash "$SMOKE" "${TMP}/app.apk" > "${TMP}/wrong-page-size.log" 2>&1; then
  echo 'FAIL: 4 KB page image unexpectedly passed' >&2
  exit 1
fi
grep -q 'PAGESIZE=4096 != 16384' "${TMP}/wrong-page-size.log"

# When installation is supported, the smoke test must check PRoot and its external loader.
PATH="${TMP}/bin:${PATH}" MOCK_PAGE_SIZE=16384 MOCK_INSTALL_RC=0 MOCK_LOADER_RC=0 \
  bash "$SMOKE" "${TMP}/app.apk" > "${TMP}/loader-ok.log" 2>&1
grep -q 'libproot + external loader OK' "${TMP}/loader-ok.log"

echo 'PASS: 16KB smoke script regression tests'
