#!/usr/bin/env bash
# Runs the app's tests in a simulator, then checks that every test target really ran: xcodebuild
# leaves out a target it can't find, and still reports success.
set -euo pipefail
cd "$(dirname "$0")/../ios"
result=DerivedData/result.xcresult
rm -rf "$result"

status=0
xcodebuild test -quiet -project LedgerWallet.xcodeproj -scheme LedgerWallet \
  -destination "${IOS_DEVICE:-platform=iOS Simulator,name=iPhone 17}" \
  -derivedDataPath DerivedData -resultBundlePath "$result" || status=$?

[ -d "$result" ] || { echo "No test result was written." >&2; exit 1; }
xcrun xcresulttool get test-results tests --path "$result" | python3 -c '
import collections, json, sys

counts = collections.defaultdict(collections.Counter)

def walk(node, target):
    if node["nodeType"].endswith("test bundle"):
        target = node["name"]
    if node["nodeType"] == "Test Case":
        counts[target][node.get("result", "unknown")] += 1
    for child in node.get("children", []):
        walk(child, target)

for node in json.load(sys.stdin)["testNodes"]:
    walk(node, None)

missing = False
for target in ["WalletKitTests", "LedgerWalletTests", "LedgerWalletUITests"]:
    results = ", ".join(f"{n} {result}" for result, n in counts[target].items())
    print(f"{target}: {results or 0}")
    missing |= not counts[target]["Passed"]
sys.exit("A test target did not run." if missing else 0)
'
if [ "$status" != 0 ]; then
  # xcodebuild only names the tests that failed.
  xcrun xcresulttool get test-results summary --path "$result" | python3 -c '
import json, sys

for failure in json.load(sys.stdin)["testFailures"]:
    print(failure["testIdentifierString"] + ": " + failure["failureText"])
'
fi
exit "$status"
