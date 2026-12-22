#!/bin/sh
# Run one seeded bug: build its bench, run it to the end, and require a failed check whose message contains EXPECT.
# A build error or a crash does not count as finding the bug.
# Usage: checks/mutant.sh NAME BENCH EXPECT [iverilog options and files...]
# IVERILOG, VVP, FILES (more sources) and PLUSARGS come from the environment.
NAME=$1 BENCH=$2 EXPECT=$3
shift 3
log="build/$NAME.log"
if ! "${IVERILOG:-iverilog}" -g2012 -s "$BENCH" -o "build/$NAME" "$@" $FILES > "$log" 2>&1; then
  echo "mutant $NAME does not build:"
  cat "$log"
  exit 1
fi
"${VVP:-vvp}" -n "build/$NAME" +verbose $PLUSARGS > "$log" 2>&1
if grep -q 'RESULT: FAIL' "$log" && grep -qF -- "$EXPECT" "$log"; then
  echo "mutant $NAME found: $(grep -m1 -F -- "$EXPECT" "$log")"
else
  echo "mutant $NAME was not found, or not by '$EXPECT':"
  tail -3 "$log"
  exit 1
fi
