#!/usr/bin/env bash
# Makes or deletes the computer a live test runs against. up ID PROVIDER MODEL: create it and turn Shoal's agent on
# (retried while the computer is still being set up). down ID: delete it. The key comes from SHOAL_TEST_KEY and is
# never printed.
set -euo pipefail
base="${SHOAL_BASE_URL:-https://dev.useshoal.com/api/v1}"
auth=(-H "Authorization: Bearer ${SHOAL_TEST_KEY:?SHOAL_TEST_KEY is not set}")
id="$2"
case "$1" in
  up)
    curl -sSf "${auth[@]}" -H "Content-Type: application/json" -X POST "$base/computers" \
      -d "{\"agent_id\":\"$id\",\"labels\":[\"e2e\"]}" -o /dev/null
    body="{\"provider\":\"$3\",\"model\":\"$4\",\"instructions\":\"Be brief. Use your tools to do what is asked.\"}"
    for i in $(seq 1 30); do
      code=$(curl -s -o /dev/null -w "%{http_code}" "${auth[@]}" -H "Content-Type: application/json" -X PUT "$base/computers/$id/agent" -d "$body")
      [ "$code" = "200" ] && { echo "computer $id ready, agent on"; exit 0; }
      echo "agent not on yet ($code), retrying"; sleep 10
    done
    echo "could not turn the agent on" >&2; exit 1 ;;
  down)
    curl -sS "${auth[@]}" -X DELETE "$base/computers/$id" -o /dev/null -w "deleted $id: %{http_code}\n" ;;
  *) echo "usage: $0 up ID PROVIDER MODEL | down ID" >&2; exit 2 ;;
esac
