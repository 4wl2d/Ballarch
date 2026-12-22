#!/bin/sh
# usage: purity.sh "CC FLAGS" DIR. B3: the decisions of a module compile to code that calls nothing and owns no data, and
# their source neither goes around the handles nor reads a device. A lint for mistakes, not a proof.
here=$(cd "$(dirname "$0")/.." && pwd) cc=$1 dir=$2
mkdir -p "$dir"
pure() { # NAME MODULE KEEPS FLAGS SOURCE
    $cc -Wno-error -fno-stack-protector $4 "-DMODULE=\"$here/$2\"" "-DKEEPS=$3" -c "$here/test/purity.c" -o "$dir/$1.o" 2> "$dir/$1.log" || { cat "$dir/$1.log"; exit 2; }
    found=$(nm "$dir/$1.o" | awk 'NF == 2 && $1 == "U" && $2 !~ /^_?mem(cpy|set|move)$/ { print "calls " $2 }
                                  NF == 3 && $2 ~ /[BbDdCSs]/ && $3 !~ /^(ltmp|l_|EH_|\$)/ { print "owns " $3 }')
    lint "$here/$5"
}
lint() { found=$found$(grep -nE 'volatile|asm|[.>] *ba_' "$1" | sed 's/^/line /'); }
for m in "bank bank.h pay give limit look reset" "feeder firmware/feeder.h sampled tick report turn turned dose dosed"; do
    set -- $m; name=$1 file=$2 keeps=; shift 2
    for s in "$@"; do keeps="$keeps KEEP($s)"; done
    pure "$name" "$file" "$keeps" "" "$file"
    if [ -n "$found" ]; then echo "purity: $file: $found"; exit 1; fi
    echo "purity: the $# decisions of $file call nothing and own nothing"
done
for bad in 1 2; do
    pure "bad$bad" bank.h "" "-DBAD=$bad" bank.h
    [ -n "$found" ] || { echo "purity: wrong decision $bad passes"; exit 1; }
    echo "purity: finds a wrong decision: $found"
done
for bad in "reads a device" "looks into the handle"; do
    found=
    grep "$bad" "$here/test/purity.c" > "$dir/bad.h"
    lint "$dir/bad.h"
    [ -n "$found" ] || { echo "purity: a decision that $bad passes"; exit 1; }
    echo "purity: finds a decision that $bad"
done
