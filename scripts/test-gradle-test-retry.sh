#!/usr/bin/env bash
set -Eeuo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
RETRY="${ROOT}/scripts/gradle-test-retry.sh"
TMP="$(mktemp -d)"
trap 'rm -rf "$TMP"' EXIT

cat > "${TMP}/flaky-command.sh" <<'MOCK'
#!/usr/bin/env bash
set -Eeuo pipefail
count=0
[[ -f "$ATTEMPT_FILE" ]] && count="$(cat "$ATTEMPT_FILE")"
count=$((count + 1))
printf '%s\n' "$count" > "$ATTEMPT_FILE"
if [[ "$count" -eq 1 ]]; then
  echo "Failed to fetch maven artifact"
  echo "HTTP response code: 429"
  exit 1
fi
echo "mock command succeeded"
MOCK

cat > "${TMP}/permanent-command.sh" <<'MOCK'
#!/usr/bin/env bash
set -Eeuo pipefail
count=0
[[ -f "$ATTEMPT_FILE" ]] && count="$(cat "$ATTEMPT_FILE")"
printf '%s\n' "$count" > "$ATTEMPT_FILE"
printf '%s\\n' "$count" > "$ATTEMPT_FILE"
echo "Kotlin compilation error"
exit 2
MOCK

cat > "${TMP}/always-429.sh" <<'MOCK'
#!/usr/bin/env bash
count=0
[[ -f "$ATTEMPT_FILE" ]] && count="$(cat "$ATTEMPT_FILE")"
count=$((count + 1))
printf '%s\n' "$count" > "$ATTEMPT_FILE"
echo "HTTP response code: 429"
exit 1
MOCK
chmod +x "${TMP}"/*.sh

ATTEMPT_FILE="${TMP}/retry-count" MAX_ATTEMPTS=3 RETRY_DELAY_SECONDS=0 \
  TEST_LOG_FILE="${TMP}/retry.log" bash "$RETRY" bash "${TMP}/flaky-command.sh"
[[ "$(cat "${TMP}/retry-count")" == "2" ]] || { echo "FAIL: transient 429 was not retried exactly once" >&2; exit 1; }

ATTEMPT_FILE="${TMP}/permanent-count" MAX_ATTEMPTS=3 RETRY_DELAY_SECONDS=0 \
  TEST_LOG_FILE="${TMP}/permanent.log" bash "$RETRY" bash "${TMP}/permanent-command.sh" && {
    echo "FAIL: non-transient failure unexpectedly passed" >&2
    exit 1
  }
[[ "$(cat "${TMP}/permanent-count")" == "1" ]] || { echo "FAIL: non-429 failure was retried" >&2; exit 1; }

ATTEMPT_FILE="${TMP}/always-429-count" MAX_ATTEMPTS=3 RETRY_DELAY_SECONDS=0 \
  TEST_LOG_FILE="${TMP}/always-429.log" bash "$RETRY" bash "${TMP}/always-429.sh" && {
    echo "FAIL: persistent 429 unexpectedly passed" >&2
    exit 1
  }
[[ "$(cat "${TMP}/always-429-count")" == "3" ]] || { echo "FAIL: retry limit was not respected" >&2; exit 1; }

echo "PASS: Gradle dependency retry tests"
