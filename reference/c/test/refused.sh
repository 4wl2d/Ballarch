#!/bin/sh
# usage: refused.sh "CC FLAGS" DIR. Every case of refused.c must be refused for the reason that stands next to it.
export LC_ALL=C # plain quotes in the messages of gcc
here=$(dirname "$0") cc=$1 dir=$2 n=1
mkdir -p "$dir"
$cc -DCASE=0 -c "$here/refused.c" -o "$dir/0.o" || { echo "refused: the right program does not compile"; exit 1; }
while grep -q "CASE == $n " "$here/refused.c"; do
    what=$(sed -n "s|.*CASE == $n // ||p" "$here/refused.c")
    want=$(sed -n "/CASE == $n \/\//,/\/\/!/s|.*//! ||p" "$here/refused.c")
    if $cc -DCASE=$n -c "$here/refused.c" -o "$dir/$n.o" 2> "$dir/$n.log"; then echo "refused: case $n compiles: $what"; exit 1; fi
    grep error "$dir/$n.log" | grep -qE "$want" || { echo "refused: case $n fails for another reason: $what"; cat "$dir/$n.log"; exit 1; }
    n=$((n + 1))
done
[ $n -gt 1 ] && echo "refused: $((n - 1)) wrong programs do not compile, each for its own reason"
