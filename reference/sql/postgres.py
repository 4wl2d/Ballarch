#!/usr/bin/env python3
"""Prints the statements for PostgreSQL that the same footprints lead to. They have NOT been run: this reference runs on SQLite."""
from bank import GIVE, LOOK, PAY, RESET, SET_LIMIT
MERGE = {"+": "{} + {}", "max": "greatest({}, {})", "min": "least({}, {})", "or": "{} | {}"}
LOCK = {"read": "FOR SHARE", "update": "FOR UPDATE"}


def statements(step, *input):
    cells = {}
    for kind, access, key in step.footprint(*input):
        cells[kind, key] = access if cells.get((kind, key), access) == access else "update"
    cells = sorted(cells.items(), key=lambda c: (c[0][0].name, c[0][1]))
    yield "BEGIN;"
    for (kind, key), access in cells:
        if access in LOCK:
            yield f'INSERT INTO "{kind.name}" (key, v) VALUES ({key}, {kind.default}) ON CONFLICT DO NOTHING;'
            yield f'SELECT v FROM "{kind.name}" WHERE key = {key} {LOCK[access]};'
    yield "-- decide here; after a refusal, skip the writes"
    for (kind, key), access in cells:
        if access in ("set", "update"):
            yield f'INSERT INTO "{kind.name}" (key, v) VALUES ({key}, :value) ON CONFLICT (key) DO UPDATE SET v = excluded.v;'
        elif access == "merge":
            merge = MERGE[kind.merge]
            yield (f'INSERT INTO "{kind.name}" AS cell (key, v) VALUES ({key}, {merge.format(kind.default, ":x")}) '
                   f'ON CONFLICT (key) DO UPDATE SET v = {merge.format("cell.v", ":x")};')
    yield "COMMIT;"


if __name__ == "__main__":
    print("""-- NOT RUN. The isolation level is Read Committed, and the locks do the ordering.
-- A row that does not exist cannot be locked, so each row to be seen is created first. The order is sorted by table and key.
-- A merge locks its row after the decision, outside that order. Two steps can therefore deadlock: pay(3, 4) and pay(4, 3).
-- PostgreSQL aborts one of them with SQLSTATE 40P01; run the step again. Or lock the rows to merge in the sorted pass, too.
-- A sum that does not fit into bigint fails with SQLSTATE 22003 and does not wrap, as section 4 asks. A numeric column has room for it.
-- The other way: BEGIN ISOLATION LEVEL SERIALIZABLE, no FOR SHARE, no FOR UPDATE, no insert before a SELECT, and run the
-- step again whenever a statement or COMMIT fails with SQLSTATE 40001 or 40P01.""")
    for step, *input in (PAY, 3, 4, 30), (PAY, 3, 3, 30), (GIVE, 4, 30), (SET_LIMIT, 3, 90), (LOOK, 3), (RESET, 3, 90):
        print(f"\n-- {step.name}({', '.join(map(str, input))})", *statements(step, *input), sep="\n")
