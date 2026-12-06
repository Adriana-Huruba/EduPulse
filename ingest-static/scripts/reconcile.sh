#!/usr/bin/env bash
set -euo pipefail

BASE_URL="${1:-http://localhost:8080/ingest-static}"
URL="${BASE_URL%/}/api/v1/ingest/manifest/reconcile"

echo "Running manifest reconciliation against ${URL} ..."
RESPONSE="$(curl -fsS "${URL}")"
echo "${RESPONSE}"

if echo "${RESPONSE}" | grep -q '"inSync":true'; then
  echo "OK: zero drift between manifest and vector store."
  exit 0
else
  echo "DRIFT DETECTED between manifest and vector store!" >&2
  exit 1
fi
