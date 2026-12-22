#!/usr/bin/env python3
"""How many steps ballarch_ledger takes per clock edge, from its equations and without a simulator.

Runs conformance/ledger.in and parts of it with p_take and the *_d equations of rtl/ballarch_ledger.sv, checks the
answers and the final cells, and prints steps per edge. The window is always full and every answer is taken at once.
The last column is a machine that also stalls when two steps merge into or set one cell, as a lock per cell would.

With --count LANES... it prints only the edges for the whole file, in the words of tb/tb_ledger.sv, to compare them.
"""
import pathlib, random, sys

PAY, GIVE, LIMIT, LOOK, RESET = range(5)
COUNT = [int(x) for x in sys.argv[2:]] if "--count" in sys.argv else []
LANES = COUNT or [1, 2, 4, 8]
files = pathlib.Path(__file__).resolve().parents[3] / "conformance"
rows = lambda name: [tuple(map(int, line.split())) for line in (files / name).read_text().splitlines()]


def run(steps, lanes, locks=False):
    balance, limit, most = [1000] * 16, [500] * 16, [0] * 16
    answers, edges = [], 0
    while len(answers) < len(steps):
        changed, seen, writes = 0, 0, []
        for op, a, b, n in steps[len(answers):len(answers) + lanes]:
            pays, credits = op == PAY, op in (PAY, GIVE)
            sees = ((pays or op == LOOK) << a) | (pays << a + 16)                      # {limit, balance}
            changes = ((pays or op == RESET) << a) | (credits << b) | ((op == LIMIT) << a + 16)
            if sees & changed or locks and changes & (changed | seen):
                break
            changed, seen = changed | changes, seen | sees
            status = 0 if not pays else 1 if n > limit[a] else 2 if n > balance[a] else 0
            writes.append((op, a, b, n, status, balance[a] - n))
            answers.append((status, balance[a] if op == LOOK else balance[a] - n if pays and not status else 0))
        lasting = [0] * 16                                                             # all lanes have decided
        for op, a, b, n, status, rest in writes:
            if op == PAY and not status:
                balance[a] = rest
            if op == RESET:                                                            # drops the merges before it
                balance[a], lasting[a] = n, 0
            if op == LIMIT:
                limit[a] = n
            if op in (PAY, GIVE) and not status:
                lasting[b] += n
                most[b] = max(most[b], n)
        balance = [kept + merged for kept, merged in zip(balance, lasting)]            # merges go on top
        edges += 1
    return answers, balance + limit + most, edges


ledger = rows("ledger.in")
for lanes in LANES:
    answers, cells, edges = run(ledger, lanes)
    if answers != rows("ledger.out") or [tuple(cells)] != rows("ledger.end"):
        sys.exit(f"{lanes} lanes: not the serial result")
    if COUNT:
        print(f"{lanes} lanes: {len(ledger)} steps in {edges} edges")
if not COUNT:
    r = random.Random(1)
    parts = {
        "ledger.in, all": ledger,
        "  mixed (lines 1-1024)": ledger[:1024],
        "  all pay account 5 (1025-1536)": ledger[1024:1536],
        "  account 5 pays all (1537-2048)": ledger[1536:2048],
        "10,000 random pays, 16 accounts": [(PAY, r.randrange(16), r.randrange(16), 1) for _ in range(10000)],
        "10,000 gives to one account": [(GIVE, 0, 5, 1)] * 10000,
    }
    print(f"{'steps per edge, by lanes':34}" + "".join(f"{lanes:6}" for lanes in LANES) + "   4 with locks")
    for name, steps in parts.items():
        rates = [len(steps) / run(steps, lanes)[2] for lanes in LANES] + [len(steps) / run(steps, 4, True)[2]]
        print(f"{name:34}" + "".join(f"{x:6.2f}" for x in rates[:-1]) + f"{rates[-1]:11.2f}")
