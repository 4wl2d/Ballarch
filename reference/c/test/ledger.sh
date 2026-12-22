#!/bin/sh
# usage: ledger.sh LEDGER DIR. The declarations must be those of the conformance program; both machines must give the
# expected answers and cells, and the judge must accept their traces.
set -e
here=$(dirname "$0") ledger=$1 out=$2
expected=$here/../../../conformance/ledger
mkdir -p "$out"
"$ledger" manifest > "$out/manifest.json"
# Left out: the types, which are text, and `durable`, because these cells are in RAM.
python3 - "$out/manifest.json" "$expected.json" << 'EOF'
import json, sys
def declared(path):
    return [(m["name"], sorted((c["name"], c["default"], c["merge"], c["repeats"]) for c in m["cells"]),
             [(s["name"], s["role"], sorted((t["cells"], t["access"]) for t in s["touches"])) for s in m["steps"]])
            for m in json.load(open(path))["modules"]]
if declared(sys.argv[1]) != declared(sys.argv[2]): sys.exit("ledger: the declarations differ from " + sys.argv[2])
EOF
for machine in "serial" "waves 1" "waves 2" "waves 4" "coarse 2"; do
    name=$out/$(echo "$machine" | tr ' ' -)
    set -- $machine
    "$ledger" "$1" "$expected.in" "$name" $2
    cmp "$name.out" "$expected.out"
    cmp "$name.end" "$expected.end"
    sh "$here/judge.sh" "$name.trace" "$expected.json"
done
# The judge must notice a step that saw a wrong value, and a last value that is wrong.
for wrong in '/"bank.look"/s/\["see","bank.balance\[3\]",/&1/' '/^{"cells"/s/"bank.balance\[3\]":/&1/'; do
    sed "$wrong" "$name.trace" > "$out/wrong.trace"
    if sh "$here/judge.sh" "$out/wrong.trace" "$expected.json" > "$out/wrong.log" || ! grep -q 'B4: ' "$out/wrong.log"; then echo "ledger: the judge accepts $wrong"; exit 1; fi
done
echo "ledger: declarations, answers, cells and traces are right"
