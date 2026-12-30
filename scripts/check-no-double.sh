#!/usr/bin/env bash
# Fails if the app's code uses Double or Float. Amounts are whole cents, and nothing else in the app
# needs them so far. Comments may mention them. For drawing, use CGFloat, which is fine in screens.
set -euo pipefail
cd "$(dirname "$0")/../ios"

if grep -rnE --include='*.swift' '\b(Double|Float|doubleValue|floatValue)\b' \
  WalletKit/Sources LedgerWallet | grep -vE '^[^:]+:[0-9]+: *//'; then
  echo "Use Int64 cents (Money) for amounts, and Duration for time." >&2
  exit 1
fi
