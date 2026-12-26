#!/usr/bin/env bash
# Demo of upload, review and reconciliation on published redacted samples (plan M8.3).
#
#   scripts/demo/demo.sh up          start a separate stack on http://127.0.0.1:8090
#   scripts/demo/demo.sh upload      upload three invoices and wait for their decisions
#   scripts/demo/demo.sh reconcile   import the order history and print the report
#   scripts/demo/demo.sh down        remove the stack and its data
#
# Between upload and reconcile, open the review UI, correct the total of the one invoice whose
# amounts don't add up, and approve it. docs/demo.md tells the whole story.
#
# The stack has its own project name, database, storage and throwaway credentials, so it never
# touches the data of `make up run`. A stand-in replays the samples' approved answers: no real
# model is called and nothing is paid.
set -euo pipefail
cd "$(dirname "$0")/../.."

out="build/demo"
base="http://127.0.0.1:8090"

# The colima socket, as in the Makefile, unless the caller chose a Docker host.
if [[ -z "${DOCKER_HOST:-}" && -S "$HOME/.colima/default/docker.sock" ]]; then
  export DOCKER_HOST="unix://$HOME/.colima/default/docker.sock"
fi

compose() {
  docker compose -p invoice-intel-demo --env-file /dev/null \
    -f compose.yaml -f compose.ci.yaml -f scripts/demo/compose.demo.yaml "$@"
}

load_credentials() {
  [[ -f "$out/credentials.env" ]] || { echo "Run '$0 up' first." >&2; exit 1; }
  # shellcheck source=/dev/null
  source "$out/credentials.env"
}

# The password goes through stdin, so it isn't in the process list.
api() { curl -fsS -K <(printf 'user = "admin:%s"\n' "$APP_ADMIN_PASSWORD") "$@"; }

up() {
  python3 scripts/demo/prepare.py "$out"
  [[ -f "$out/credentials.env" ]] \
    || (umask 077; scripts/ci/stack-credentials.sh > "$out/credentials.env")
  load_credentials
  docker image inspect invoice-intel:demo > /dev/null 2>&1 || docker build -t invoice-intel:demo .
  compose up -d --wait --wait-timeout 180
  echo "Ready: $base/review (user admin, password in $out/credentials.env)"
}

upload() {
  load_credentials
  local file id status
  for file in "$out"/invoice-*.pdf; do
    id="$(api -F "files=@$file" "$base/api/documents" | jq -r '.[0].id')"
    status=""
    for _ in $(seq 1 60); do
      status="$(api "$base/api/documents/$id" | jq -r .status)"
      case "$status" in AUTO_APPROVED | NEEDS_REVIEW | REVIEWED | FAILED) break ;; esac
      sleep 1
    done
    printf '%-16s %s\n' "$(basename "$file")" "$status"
  done
}

reconcile() {
  load_credentials
  api -F "file=@$out/orders.csv" "$base/api/order-history" \
    | jq -r '"Imported \(.imported) orders"'
  api -X POST "$base/api/reconciliation/run" | jq -r '
    (.rows[] | [.orderToken, .status, (.amountDiff // "-" | tostring)] | @tsv),
    "\(.matchedDocuments) of \(.documents) invoices matched"' | column -t -s $'\t'
}

down() {
  [[ -f "$out/credentials.env" ]] && load_credentials
  compose down -v
  rm -rf "$out"
}

case "${1:-}" in
  up | upload | reconcile | down) "$1" ;;
  *) sed -n '2,8p' "$0" | sed 's/^# \{0,1\}//'; exit 2 ;;
esac
