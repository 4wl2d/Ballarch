#!/bin/sh
# usage: judge.sh TRACE MANIFEST. Shows what the judge says and fails unless it accepts the trace.
python3 "$(dirname "$0")/../../../tools/ballarch.py" judge "$1" --manifest "$2" > "$1.verdict" && tail -1 "$1.verdict" | grep -q 'accepted$'
accepted=$?
cat "$1.verdict"
exit $accepted
