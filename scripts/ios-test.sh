#!/usr/bin/env bash
# Runs the app's tests in a simulator, then checks that every test target really ran: xcodebuild
# leaves out a target it can't find, and still reports success.
#
# IOS_PART=1 or 2 runs only a part, for two machines at the same time. Part 2 is everything that part 1
# isn't, so a new test can't be forgotten.
set -euo pipefail
cd "$(dirname "$0")/../ios"
result=DerivedData/result.xcresult
rm -rf "$result"

part1=(LedgerWalletUITests/SendScreenTests LedgerWalletUITests/SettingsScreenTests)
case "${IOS_PART:-all}" in
  all) tests=() targets="WalletKitTests LedgerWalletTests LedgerWalletUITests" ;;
  1) tests=("${part1[@]/#/-only-testing:}") targets="LedgerWalletUITests" ;;
  2) tests=("${part1[@]/#/-skip-testing:}") targets="WalletKitTests LedgerWalletTests LedgerWalletUITests" ;;
  *) echo "IOS_PART must be 1 or 2." >&2; exit 1 ;;
esac

# One simulator and not a copy of it for each target: copies make a slow machine slower.
run_tests() {
  xcodebuild test -quiet -collect-test-diagnostics never -parallel-testing-enabled NO -project LedgerWallet.xcodeproj \
    -scheme LedgerWallet -destination "${IOS_DEVICE:-platform=iOS Simulator,name=iPhone 17}" \
    -derivedDataPath DerivedData "$@"
}

status=0
run_tests -resultBundlePath "$result" ${tests[@]+"${tests[@]}"} || status=$?

[ -d "$result" ] || { echo "No test result was written." >&2; exit 1; }
xcrun xcresulttool get test-results tests --path "$result" | TARGETS=$targets python3 -c '
import collections, json, os, sys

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
for target in os.environ["TARGETS"].split():
    results = ", ".join(f"{n} {result}" for result, n in counts[target].items())
    print(f"{target}: {results or 0}")
    missing |= not counts[target]["Passed"]
sys.exit("A test target did not run." if missing else 0)
'
[ "$status" != 0 ] || exit 0

# Prints why tests failed, which xcodebuild doesn't. On a slow machine, Xcode sometimes loses the
# simulator. If that is the reason for every failure, the tests to repeat go to the file. A wrong
# result is never repeated: a fault that only shows now and then would be hidden.
repeat=DerivedData/repeat.txt
xcrun xcresulttool get test-results summary --path "$result" | python3 -c '
import json, re, sys

lost = re.compile(
    r"^Issue recorded: (Failed to get matching snapshots: .*kAXError|Failed to terminate com\.ledgerwallet\.app|Failed to get background assertion)")
failures = json.load(sys.stdin)["testFailures"]
for failure in failures:
    print(failure["testIdentifierString"] + ": " + failure["failureText"])
only_lost = all(lost.match(failure["failureText"]) for failure in failures)
with open(sys.argv[1], "w") as file:
    for failure in failures if only_lost else []:
        print(failure["targetName"] + "/" + failure["testIdentifierString"], file=file)
' "$repeat"
[ -s "$repeat" ] || exit "$status"

echo "Xcode lost the simulator. Repeating only these tests, once."
again=()
while read -r test; do again+=("-only-testing:$test"); done < "$repeat"
result=DerivedData/repeat.xcresult
rm -rf "$result"
run_tests -resultBundlePath "$result" "${again[@]}" || { echo "Failed again." >&2; exit 1; }
xcrun xcresulttool get test-results summary --path "$result" | python3 -c '
import json, sys

passed, expected = json.load(sys.stdin)["passedTests"], int(sys.argv[1])
print(f"Repeated: {passed} of {expected} passed")
sys.exit(passed != expected)
' "${#again[@]}"
