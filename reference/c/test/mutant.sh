#!/bin/sh
# usage: mutant.sh "CC FLAGS" DIR NAME. Applies one line of mutants.txt to a copy; the named test must fail with that text.
here=$(cd "$(dirname "$0")/.." && pwd) cc=$1 dir=$2/$3
IFS='|' read -r name file run want edit << EOF_LINE
$(grep "^$3|" "$here/test/mutants.txt")
EOF_LINE
rm -rf "$dir" && mkdir -p "$dir/c" && cp -R "$here"/*.h "$here"/*.c "$here/include" "$here/firmware" "$here/test" "$dir/c" && cd "$dir/c" || exit 2
sed -E "$edit" "$here/$file" > "$file"
if cmp -s "$here/$file" "$file"; then echo "mutant $name: the edit finds nothing to change"; exit 1; fi
case $run in
    ledger) $cc -w ledger.c -o t -pthread && { ./t waves "$here/../../conformance/ledger.in" t 4; cmp t.out "$here/../../conformance/ledger.out" && cmp t.end "$here/../../conformance/ledger.end"; } > log 2>&1 ;;
    race) $cc -w -g -fsanitize=thread ledger.c -o t -pthread || exit 2
        status=0 try=0 # the threads do not meet in every run
        while [ $status -eq 0 ] && [ $try -lt 20 ]; do
            try=$((try + 1))
            TSAN_OPTIONS=symbolize=0:halt_on_error=1:abort_on_error=0:exitcode=1 ./t waves "$here/../../conformance/ledger.in" t 4 > log 2>&1
            status=$?
        done
        (exit $status) ;;
    alias) $cc -w test/alias.c -o t -pthread && ./t > log 2>&1 ;;
    judge*) $cc -w firmware/explore.c -o t && ./t manifest > manifest && # the judge must see it in the run that explore finds
        ./t ${run#judge} "$(./t ${run#judge} | sed -n 's/^counterexample in run \([0-9]*\):.*/\1/p')" | grep '^{' > trace
        sh "$here/test/judge.sh" trace manifest > log 2>&1 ;;
    *) $cc -w firmware/explore.c -o t && ./t ${run#explore} > log 2>&1 ;;
esac
status=$?
if [ $status -ne 1 ] || ! grep -q "$want" log; then echo "mutant $name: exit $status, not caught by $run with '$want'"; tail -3 log; exit 1; fi
echo "caught $name: $(grep "$want" log | head -1)"
