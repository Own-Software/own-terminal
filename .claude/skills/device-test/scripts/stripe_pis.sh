#!/usr/bin/env bash
# stripe_pis.sh [SINCE]: list test-mode PaymentIntents created since SINCE (any `date -d` text, default 1 hour ago),
# oldest first: id, amount in pence, status. Reads the restricted test key from backend/.env without printing it.
set -euo pipefail
cd "$(dirname "$0")/../../../../backend"
KEY=$(grep '^STRIPE_SECRET_KEY=' .env | cut -d= -f2-)
case "$KEY" in rk_test_*|sk_test_*) ;; *) echo "not a test key: refusing" >&2; exit 1 ;; esac
curl -s -G -u "$KEY:" https://api.stripe.com/v1/payment_intents \
  --data-urlencode "created[gte]=$(date -d "${1:-1 hour ago}" +%s)" -d limit=100 |
  python3 -c '
import json, sys
d = json.load(sys.stdin)
if "error" in d: sys.exit(d["error"].get("message"))
for p in reversed(d["data"]): print(p["id"], p["amount"], p["status"], "LIVE!" if p["livemode"] else "")'
