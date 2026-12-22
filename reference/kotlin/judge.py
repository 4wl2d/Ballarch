#!/usr/bin/env python3
"""Gives every trace that the tests wrote to the judge, with the manifest of the program that wrote it.

The tests put NAME.json and NAME.1.jsonl, NAME.2.jsonl … into build/traces and examples/build/traces.
Run `./gradlew test` first.
"""
import contextlib, io, pathlib, sys

here = pathlib.Path(__file__).resolve().parent
sys.path.insert(0, str(here.parent.parent / "tools"))
import ballarch  # noqa: E402

judged, rejected = 0, 0
for manifest in sorted(here.glob("**/build/traces/*.json")):
    for trace in sorted(manifest.parent.glob(manifest.stem + ".*.jsonl")):
        said = io.StringIO()
        with contextlib.redirect_stdout(said), contextlib.redirect_stderr(said):
            code = ballarch.main(["judge", str(trace), "--manifest", str(manifest)])
        judged += 1
        if code:
            rejected += 1
            print(f"{trace.relative_to(here)}:\n{said.getvalue()}")
print(f"{judged} traces, {rejected} rejected")
sys.exit(rejected > 0 or judged == 0)
