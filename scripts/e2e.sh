#!/usr/bin/env bash
# E2E-сценарий: проверка собранного Docker-образа через HTTP API.
# Использование: ./scripts/e2e.sh <image>
set -euo pipefail

IMAGE="${1:?Usage: e2e.sh <image>}"
CONTAINER="temp-converter-e2e"
PORT=18080
BASE="http://localhost:${PORT}"
PASS=0
FAIL=0
mkdir -p e2e-report
exec > >(tee e2e-report/e2e.log) 2>&1

cleanup() {
  docker rm -f "${CONTAINER}" >/dev/null 2>&1 || true
}
trap cleanup EXIT

echo "=== E2E: starting ${IMAGE} ==="
docker run -d --rm --name "${CONTAINER}" -p "${PORT}:8080" "${IMAGE}" >/dev/null

# Ожидание готовности приложения (до 30 секунд)
for i in $(seq 1 30); do
  if curl -fsS "${BASE}/health" >/dev/null 2>&1; then break; fi
  sleep 1
done

check() {
  local desc="$1" url="$2" expected_status="$3" expected_body="$4"
  local status body
  status=$(curl -sS -o /tmp/e2e_body -w '%{http_code}' "${url}")
  body=$(cat /tmp/e2e_body)
  if [ "${status}" = "${expected_status}" ] && [ "${body}" = "${expected_body}" ]; then
    echo "PASS: ${desc} -> ${status} '${body}'"
    PASS=$((PASS + 1))
  else
    echo "FAIL: ${desc} -> got ${status} '${body}', want ${expected_status} '${expected_body}'"
    FAIL=$((FAIL + 1))
  fi
}

# Полезный пользовательский сценарий: конвертация температур через API
check "health"                 "${BASE}/health"                          200 "OK"
check "100 C -> F (boiling)"   "${BASE}/convert?value=100&from=C&to=F"   200 "100.00 C = 212.00 F"
check "32 F -> C (freezing)"   "${BASE}/convert?value=32&from=F&to=C"    200 "32.00 F = 0.00 C"
check "300 K -> C"             "${BASE}/convert?value=300&from=K&to=C"   200 "300.00 K = 26.85 C"
check "-40 C -> F (cross)"     "${BASE}/convert?value=-40&from=C&to=F"   200 "-40.00 C = -40.00 F"
check "invalid value -> 400"   "${BASE}/convert?value=abc&from=C&to=F"   400 "Invalid number: abc"
check "unknown scale -> 400"   "${BASE}/convert?value=1&from=X&to=F"     400 "Unknown scale: X (expected C, F or K)"

echo "=== E2E result: ${PASS} passed, ${FAIL} failed ==="
[ "${FAIL}" -eq 0 ]
