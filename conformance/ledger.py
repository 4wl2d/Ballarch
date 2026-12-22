#!/usr/bin/env python3
"""Defines the conformance program and writes its input, its expected answers and its manifest.

Run without arguments to check that the files here are up to date, with --write to write them.
"""
import json, pathlib, random, sys

PAY, GIVE, LIMIT, LOOK, RESET = range(5)
OK, OVER_LIMIT, NO_FUNDS = 0, 1, 2
ACCOUNTS = 16

CELLS = [("balance", 1000, "+"), ("limit", 500, None), ("most", 0, "max")]
STEPS = [
    ("pay", [("limit", "read"), ("balance", "update"), ("balance", "merge"), ("most", "merge")]),
    ("give", [("balance", "merge"), ("most", "merge")]),
    ("limit", [("limit", "set")]),
    ("look", [("balance", "read")]),
    ("reset", [("balance", "set")]),
]


def run(steps):
    """The meaning of the program: one step after another."""
    balance, limit, most = [1000] * ACCOUNTS, [500] * ACCOUNTS, [0] * ACCOUNTS
    answers = []
    for op, a, b, n in steps:
        status, reply = OK, 0
        if op == PAY:                        # read limit[a], update balance[a], merge balance[b], merge most[b]
            if n > limit[a]:
                status = OVER_LIMIT
            elif n > balance[a]:
                status = NO_FUNDS
            else:
                balance[a] -= n
                reply = balance[a]
                balance[b] += n
                most[b] = max(most[b], n)
        elif op == GIVE:                     # merge balance[b], merge most[b]
            balance[b] += n
            most[b] = max(most[b], n)
        elif op == LIMIT:                    # set limit[a]
            limit[a] = n
        elif op == LOOK:                     # read balance[a]
            reply = balance[a]
        elif op == RESET:                    # set balance[a]
            balance[a] = n
        answers.append((status, reply))
    return answers, balance + limit + most


def workload():
    r = random.Random(3)
    acc = lambda: r.randrange(ACCOUNTS)
    amount = lambda: r.choice([0, 1, r.randrange(100), r.randrange(100), r.randrange(700)])
    steps = []

    def mixed(count, ops, accounts=ACCOUNTS):
        for _ in range(count):
            op = r.choice(ops)
            steps.append((op, r.randrange(accounts) if op != GIVE else 0, r.randrange(accounts) if op in (PAY, GIVE) else 0,
                          0 if op == LOOK else r.randrange(2000) if op == RESET else amount()))
    mixed(1024, [PAY] * 6 + [GIVE, LIMIT, LOOK, RESET])
    for i in range(512): steps.append((PAY, acc(), 5, amount() % 50))        # everybody pays one account
    for i in range(512): steps.append((PAY, 5, acc(), amount() % 200))       # one account pays everybody
    for i in range(256): steps.append((PAY, *[acc()] * 2, amount()))         # both accounts are the same
    for i in range(512): steps.append((PAY, i % 16, (i + 1) % 16, amount())) # each step needs the one before it
    for i in range(256): steps.append((LIMIT, 7, 0, amount()) if i % 2 else (PAY, 7, acc(), amount() % 90))
    mixed(256, [PAY, GIVE, LOOK, RESET], accounts=2)                         # every pair of accesses, close together
    mixed(768, [PAY] * 3 + [GIVE, LIMIT, LOOK, RESET])
    return steps


def pairs(steps):
    """The pairs (access of a step, access of the next step on the same balance) that occur."""
    last, found = {}, set()
    for op, a, b, _ in steps:
        now = {PAY: {b: "merge", a: "update"}, GIVE: {b: "merge"}, LIMIT: {}, LOOK: {a: "read"}, RESET: {a: "set"}}[op]
        found |= {(last[cell], access) for cell, access in now.items() if cell in last}
        last.update(now)
    return found


def manifest():
    cells = [{"name": f"bank.{n}", "key": "account", "value": "uint32", "default": d, "durable": True, "merge": m, "repeats": m == "max"} for n, d, m in CELLS]
    steps = [{"name": f"bank.{n}", "role": "plain", "of": None, "touches": [{"cells": f"bank.{k}", "access": a} for k, a in t],
              "includes": [], "calls": [], "later": []} for n, t in STEPS]
    row = lambda rows: ",\n  ".join(map(json.dumps, rows))
    return f'{{"modules":[{{"name":"bank","uses":[],\n "cells":[\n  {row(cells)}],\n "steps":[\n  {row(steps)}]}}]}}\n'


def main():
    here = pathlib.Path(__file__).parent
    steps = workload()
    answers, cells = run(steps)
    lines = lambda rows: "".join(" ".join(map(str, r)) + "\n" for r in rows)
    files = {"ledger.in": lines(steps), "ledger.out": lines(answers), "ledger.end": lines([cells]), "ledger.json": manifest()}
    for name, text in files.items():
        if "--write" in sys.argv:
            (here / name).write_text(text)
        elif (here / name).read_text() != text:
            sys.exit(f"{name} is out of date; run with --write")
    assert len(pairs(steps)) == 16
    count = [sum(a[0] == s for a in answers) for s in (OK, OVER_LIMIT, NO_FUNDS)]
    print(f"ledger: {len(steps)} steps, {count[0]} accepted, {count[1]} over the limit, {count[2]} without funds")


if __name__ == "__main__":
    main()
