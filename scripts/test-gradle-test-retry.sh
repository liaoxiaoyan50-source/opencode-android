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
  echo "Could not GET \"https://repo.maven.apache.org/maven2/com/google/guava/listenablefuture/1.0/listenablefuture-1.0.jar\"."
  echo "Received status code 429 from server: Too Many Requests"
  exit 1
fi
echo "mock command succeeded"
MOCK

cat > "${TMP}/permanent-command.sh" <<'MOCK'
#!/usr/bin/env bash
set -Eeuo pipefail
count=0
[[ -f "$ATTEMPT_FILE" ]] && count="$(cat "$ATTEMPT_FILE")"
count=$((count + 1))
printf '%s\n' "$count" > "$ATTEMPT_FILE"
echo "Kotlin compilation error"
exit 2
MOCK

cat > "${TMP}/always-429.sh" <<'MOCK'
#!/usr/bin/env bash
count=0
[[ -f "$ATTEMPT_FILE" ]] && count="$(cat "$ATTEMPT_FILE")"
count=$((count + 1))
printf '%s\n' "$count" > "$ATTEMPT_FILE"
echo "Received status code 429 from server: Too Many Requests"
exit 1
MOCK
chmod +x "${TMP}"/*.sh
WORKFLOW="${ROOT}/.github/workflows/release.yml"
grep -Fq "bash scripts/gradle-test-retry.sh ./gradlew :app:assembleFullRelease :app:assembleLiteRelease" "$WORKFLOW" || {
  echo "FAIL: Full/Lite Release APK build must use the Maven 429 retry helper" >&2
  exit 1
}


ATTEMPT_FILE="${TMP}/retry-count" MAX_ATTEMPTS=3 RETRY_DELAY_SECONDS=0 \
  CI_ANNOTATIONS=false RETRY_SOURCE="mock dependency repository" \
  TEST_LOG_FILE="${TMP}/retry.log" bash "$RETRY" bash "${TMP}/flaky-command.sh" \
  > "${TMP}/retry-runner.log" 2>&1
[[ "$(cat "${TMP}/retry-count")" == "2" ]] || { echo "FAIL: transient 429 was not retried exactly once" >&2; exit 1; }

if ATTEMPT_FILE="${TMP}/permanent-count" MAX_ATTEMPTS=3 RETRY_DELAY_SECONDS=0 \
  CI_ANNOTATIONS=false RETRY_SOURCE="mock dependency repository" \
  TEST_LOG_FILE="${TMP}/permanent.log" bash "$RETRY" bash "${TMP}/permanent-command.sh" \
  > "${TMP}/permanent-runner.log" 2>&1; then
  echo "FAIL: non-transient failure unexpectedly passed" >&2
  exit 1
fi
[[ "$(cat "${TMP}/permanent-count")" == "1" ]] || { echo "FAIL: non-429 failure was retried" >&2; exit 1; }

if ATTEMPT_FILE="${TMP}/always-429-count" MAX_ATTEMPTS=3 RETRY_DELAY_SECONDS=0 \
  CI_ANNOTATIONS=false RETRY_SOURCE="mock dependency repository" \
  TEST_LOG_FILE="${TMP}/always-429.log" bash "$RETRY" bash "${TMP}/always-429.sh" \
  > "${TMP}/always-429-runner.log" 2>&1; then
  echo "FAIL: persistent 429 unexpectedly passed" >&2
  exit 1
fi
[[ "$(cat "${TMP}/always-429-count")" == "3" ]] || { echo "FAIL: retry limit was not respected" >&2; exit 1; }

for runner_log in "${TMP}"/*-runner.log; do
  if grep -Eq '::(warning|error)::' "$runner_log"; then
    echo "FAIL: a mock dependency test emitted a GitHub warning/error annotation" >&2
    cat "$runner_log" >&2
    exit 1
  fi
done

echo "PASS: Gradle dependency retry tests (mock 429s do not emit CI annotations)"
