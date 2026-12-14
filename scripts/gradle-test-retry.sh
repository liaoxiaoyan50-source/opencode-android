#!/usr/bin/env bash
# Retry Gradle test invocations only for transient dependency-repository rate limits.
set -Eeuo pipefail

if (($# == 0)); then
  echo "Usage: $0 <gradle-command> [args...]" >&2
  exit 64
fi

MAX_ATTEMPTS="${MAX_ATTEMPTS:-4}"
RETRY_DELAY_SECONDS="${RETRY_DELAY_SECONDS:-15}"
TEST_LOG_FILE="${TEST_LOG_FILE:-gradle-test.log}"
CI_ANNOTATIONS="${CI_ANNOTATIONS:-true}"
RETRY_SOURCE="${RETRY_SOURCE:-dependency repository}"

if ! [[ "$MAX_ATTEMPTS" =~ ^[1-9][0-9]*$ ]]; then
  echo "MAX_ATTEMPTS must be a positive integer" >&2
  exit 64
fi
if ! [[ "$RETRY_DELAY_SECONDS" =~ ^[0-9]+$ ]]; then
  echo "RETRY_DELAY_SECONDS must be a non-negative integer" >&2
  exit 64
fi
if [[ "$CI_ANNOTATIONS" != "true" && "$CI_ANNOTATIONS" != "false" ]]; then
  echo "CI_ANNOTATIONS must be true or false" >&2
  exit 64
fi

emit_annotation() {
  local level="$1"
  shift
  local message="$*"
  if [[ "$CI_ANNOTATIONS" == "true" ]]; then
    printf '::%s::%s\n' "$level" "$message"
  else
    printf '%s: %s\n' "${level^^}" "$message" >&2
  fi
}

for ((attempt = 1; attempt <= MAX_ATTEMPTS; attempt++)); do
  echo "::group::Gradle test attempt ${attempt}/${MAX_ATTEMPTS}"
  set +e
  "$@" 2>&1 | tee "$TEST_LOG_FILE"
  status="${PIPESTATUS[0]}"
  set -e
  echo "::endgroup::"

  if ((status == 0)); then
    exit 0
  fi

  if ! grep -Eiq 'HTTP response code: 429|HTTP[[:space:]]+429|Too Many Requests|Failed to fetch maven artifact' "$TEST_LOG_FILE"; then
    emit_annotation error "Gradle failed with exit code ${status}; failure is not a detected dependency HTTP 429, so it will not be retried"
    exit "$status"
  fi

  if ((attempt == MAX_ATTEMPTS)); then
    emit_annotation error "Dependency repository rate limit persisted after ${MAX_ATTEMPTS} attempts"
    exit "$status"
  fi

  delay=$((RETRY_DELAY_SECONDS * (1 << (attempt - 1))))
  emit_annotation warning "${RETRY_SOURCE} returned HTTP 429; retrying in ${delay}s (attempt ${attempt}/${MAX_ATTEMPTS})"
  sleep "$delay"
done

exit 1
