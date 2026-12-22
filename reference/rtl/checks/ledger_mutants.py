#!/usr/bin/env python3
"""Writes the seeded bugs of ballarch_ledger to build/, one copy of the source per bug, and prints a line per bug
for checks/mutant.sh: its name, the bench, a message that the failure must contain, and the files.
"""
import pathlib, sys

WAITS = "(sees[32*i +: 32] & changed) == 32'd0"
WRONG, CELLS, SLOW = "but the serial program", "the cells differ from the serial program", "but the waits need"

MUTANTS = {  # name: (message, replacements)
    "NEVER_WAITS": (WRONG, {" && " + WAITS: ""}),
    "MISSES_UPDATE": (WRONG, {"updates[16*k +: 16] | merges[16*k +: 16] |": "merges[16*k +: 16] |"}),
    "MISSES_MERGE": (WRONG, {" | merges[16*k +: 16] |": " |"}),
    "MISSES_LIMIT": (WRONG, {"{limits[16*k +: 16],": "{16'd0,"}),
    "MISSES_RESET": (WRONG, {" | resets[16*k +: 16]}": "}"}),
    "LOOK_DOES_NOT_WAIT": (WRONG, {" | looks[16*k +: 16]}": "}"}),
    "LOOK_WAITS_FOR_LIMIT": (SLOW, {"{updates[16*k +: 16],": "{updates[16*k +: 16] | looks[16*k +: 16],"}),
    "PASSES_A_STALL": ("a gap between the answers", {"take[i] = running;": f"take[i] = go && present[i] && {WAITS};"}),
    "WAITS_ON_ANY_CHANGE": (SLOW, {"(sees[32*i +: 32] & changed)":
                                   "((sees[32*i +: 32] | changes[32*i +: 32]) & changed)"}),
    "FIRST_SET_WINS": (CELLS, {"if (write[i]) latest": "if (write[i] && latest == old) latest"}),
    "MERGE_OUTLIVES_SET": (CELLS, {"(set_balance >> (k + 1)) != '0": "1'b0"}),
    "SET_DROPS_LATER_MERGE": (CELLS, {"(set_balance >> (k + 1))": "set_balance"}),
    "SET_CLEARS_MOST": (CELLS, {"most_q[32*c +: 32], operand": "most_q[32*c +: 32], lasting"}),
    "ONE_MERGE_PER_EDGE": (CELLS, {"sum ? x + y": "sum && i == 0 ? x + y"}),
    "REFUSED_COMMITS": (CELLS, {"take[k] && verdict == ACCEPTED": "take[k]"}),
    "OLD_REPLY": (WRONG, {"verdict == ACCEPTED) ? rest": "verdict == ACCEPTED) ? balance"}),
    "BEFORE_THE_EDGE": (CELLS, {"{most_q, limit_q, balance_q}": "{most_d, limit_d, balance_d}"}),
    "FORGETS_ANSWERS": ("an answer changed before it was taken", {"out_ready || !out_valid[0]": "1'b1"}),
    "WAITS_FOR_A_BATCH": ("stuck after", {"running = go;": "running = go && present[LANES-1];"}),
    "WINDOW_OVERFLOWS": (WRONG, {"SLOTS - 1 - k": "SLOTS - k"}),
    "RESET_KEEPS_STEPS": (WRONG, {"fill_q <= '0;": "", "] fill_q, fill_d": "] fill_q = '0, fill_d"}),
    "RESET_KEEPS_CELLS": ("reset left something behind", {"most_q <= '0;": "",
                                                          "limit_q, most_q;": "limit_q, most_q = '0;"}),
}

here = pathlib.Path(__file__).parent.parent
(here / "build").mkdir(exist_ok=True)
source = (here / "rtl/ballarch_ledger.sv").read_text()
for name, (message, replacements) in MUTANTS.items():
    text = source
    for old, new in replacements.items():
        if text.count(old) != 1:
            sys.exit(f"{name}: {old!r} occurs {text.count(old)} times")
        text = text.replace(old, new)
    (here / f"build/ledger_{name}.sv").write_text(text)
    print(f"{name} tb_ledger '{message}' build/ledger_{name}.sv tb/tb_ledger.sv")
