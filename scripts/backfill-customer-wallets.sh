#!/bin/zsh
# Creates a wallet for every customer in customerdb that does not have one yet.
# Safe to re-run: POST /api/v1/wallets/individual/ensure returns the existing wallet if there is one.
# Usage: scripts/backfill-customer-wallets.sh [paymentServiceUrl] [customerDb]
PAY=${1:-http://localhost:8085}
DB=${2:-customerdb}
psql -h localhost -d "$DB" -tA -F $'\t' -c \
  "select id, trim(concat_ws(' ', nullif(fname,''), nullif(mname,''), nullif(lname,''))), coalesce(username,''), coalesce(email,''), coalesce(mobile_number,'') from customers" |
while IFS=$'\t' read -r id name username email phone; do
  [ -z "$id" ] && continue
  [ -z "$name" ] && name="$username"
  body=$(python3 -c 'import json,sys; print(json.dumps({"customerId":sys.argv[1],"customerName":sys.argv[2],"customerEmail":sys.argv[3] or None,"customerPhone":sys.argv[4] or None}))' "$id" "$name" "$email" "$phone")
  code=$(curl -s -o /tmp/ensure.out -w "%{http_code}" -X POST "$PAY/api/v1/wallets/individual/ensure" -H 'Content-Type: application/json' -d "$body")
  echo "$id -> HTTP $code $(python3 -c 'import json; d=json.load(open("/tmp/ensure.out")); print(d.get("walletId",""), d.get("status",""))' 2>/dev/null)"
done
