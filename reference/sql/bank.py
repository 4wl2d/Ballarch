#!/usr/bin/env python3
"""The conformance program on SQLite. Run it to check the answers and the final cells; name a file to get the trace."""
import contextlib, pathlib, sqlite3, sys, tempfile
from machine import Kind, Machine, Step, refuse

BALANCE, LIMIT, MOST = Kind("bank.balance", 1000, "+"), Kind("bank.limit", 500), Kind("bank.most", 0, "max")
STATUS = {None: 0, "limit": 1, "funds": 2}                              # of a refusal, in ledger.out
FILES = pathlib.Path(__file__).resolve().parents[2] / "conformance"


def pay(run, a, b, n):
    limit, source, target, most = run.cells
    if n > limit.v: refuse("limit")
    if n > source.v: refuse("funds")
    source.v -= n
    reply = source.v
    target.merge(n)
    most.merge(n)
    return reply


def give(run, b, n):
    for cell in run.cells: cell.merge(n)
    return 0


def set_to(run, a, n):
    run.cells[0].v = n
    return 0


def look(run, a):
    return run.cells[0].v


PAY = Step("bank.pay", lambda a, b, n: [(LIMIT, "read", a), (BALANCE, "update", a), (BALANCE, "merge", b), (MOST, "merge", b)], pay)
GIVE = Step("bank.give", lambda b, n: [(BALANCE, "merge", b), (MOST, "merge", b)], give)
SET_LIMIT = Step("bank.limit", lambda a, n: [(LIMIT, "set", a)], set_to)
LOOK = Step("bank.look", lambda a: [(BALANCE, "read", a)], look)
RESET = Step("bank.reset", lambda a, n: [(BALANCE, "set", a)], set_to)
KINDS = [BALANCE, LIMIT, MOST]


def ledger():
    """The steps of ledger.in, as arguments for submit."""
    for line in (FILES / "ledger.in").read_text().splitlines():
        op, a, b, n = map(int, line.split())
        yield [(PAY, a, b, n), (GIVE, b, n), (SET_LIMIT, a, n), (LOOK, a), (RESET, a, n)][op]


def line(answer):
    return f"{STATUS[answer.refused]} {answer.reply or 0}"


def cells(db):
    """All cells in the order of ledger.end."""
    return " ".join(str(dict(db.execute(f'SELECT key, v FROM "{kind.name}"')).get(a, kind.default)) for kind in KINDS for a in range(16))


def main():
    with tempfile.TemporaryDirectory() as folder:
        machine = Machine(folder + "/bank.db", KINDS, trace=len(sys.argv) > 1)
        answers = [future.result() for future in [machine.submit(*step) for step in ledger()]]
        machine.close()
        with contextlib.closing(sqlite3.connect(folder + "/bank.db")) as db:
            end, trace = cells(db), [row[0] + "\n" for row in db.execute("SELECT line FROM trace ORDER BY id")]
    if [line(a) for a in answers] != (FILES / "ledger.out").read_text().splitlines(): sys.exit("answers differ from ledger.out")
    if end != (FILES / "ledger.end").read_text().strip(): sys.exit("cells differ from ledger.end")
    if len(sys.argv) > 1: pathlib.Path(sys.argv[1]).write_text("".join(trace))
    print(f"sql: {len(answers)} steps, answers and cells as expected")


if __name__ == "__main__":
    main()
