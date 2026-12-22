#!/bin/sh
# Checks every law, premise and witness: one line each. Exit code 1 if one of them is not as stated.
# Needs z3 and Python 3. Z3=... and PYTHON=... choose other programs.
cd "$(dirname "$0")" || exit 1
bad=0
for file in access merge combine law1 law2 law3 law4 law5; do
  # Each check prints its label and then the verdict. A claim is proved if its negation is unsat; the others must be sat.
  "${Z3:-z3}" "$file.smt2" 2>&1 | awk -v file="$file" '
    /^(proved|premises|witness): / && label == "" { label = $0; next }
    { ok = label != "" && $0 == (label ~ /^proved/ ? "unsat" : "sat")
      printf "%s %-8s %s\n", ok ? "ok   " : "WRONG", file, label (ok ? "" : " [" $0 "]")
      label = ""; n++; bad += !ok }
    END { if (n == 0 || label != "") { print "WRONG " file ": it ended early"; bad++ }
          exit bad > 0 }' || bad=1
done
for file in machine law6 law7; do
  "${PYTHON:-python3}" "$file.py" || bad=1
done
[ $bad = 0 ] && echo "All checks are as stated." || echo "Some checks are WRONG."
exit $bad
