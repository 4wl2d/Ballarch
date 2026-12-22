#!/usr/bin/env python3
"""Laws 1 and 2 for whole runs of a machine that overlaps steps.

A step decides at one moment, on the values of that moment, and changes each cell at some later moment of its own. The machine
may interleave these moments in every way that the matrix of 4.1 allows. For every program in the scope, every interleaving
must show every step the values of the serial run and end in its cells. Usage: machine.py [STEPS CELLS], by default 3 2.

Values are terms, so the result holds for every decision and every commuting merge operator: a set or an update writes
"what step i makes of its view, or the old value if it leaves the cell alone"; merged operands are kept as a bag.
"""
import itertools, sys

SEES, CHANGES = {"read", "update"}, {"set", "merge", "update"}
FREE, ORDER, WAIT = "free", "order", "wait"
NAMES = {}
name = lambda term: NAMES.setdefault(term, len(NAMES))      # equal terms, and only those, get the same number
LATER = ("read", "set", "merge", "update")
MATRIX = {(a, b): kind for a, row in {
    "read":   (FREE, ORDER, ORDER, ORDER),
    "set":    (WAIT, ORDER, ORDER, WAIT),
    "merge":  (WAIT, ORDER, FREE,  WAIT),
    "update": (WAIT, ORDER, ORDER, WAIT)}.items() for b, kind in zip(LATER, row)}


def constraints(program, matrix, see_before_change=True, see_the_change=True):
    """Pairs (x, y) of moments, x before y. A moment is (step, None) for the decision or (step, cell) for a change."""
    for i, accesses in enumerate(program):
        yield from (((i, None), (i, c)) for c, a in enumerate(accesses) if a in CHANGES)
        for j in range(i + 1, len(program)):
            for c, (a, b) in enumerate(zip(accesses, program[j])):
                kind = matrix.get((a, b), FREE)
                if kind == WAIT:                            # the earlier change is there when the later step decides
                    yield (i, c if see_the_change else None), (j, None)
                if kind != FREE and b in CHANGES:           # what the earlier step does with the cell comes first
                    if a in CHANGES: yield (i, c), (j, c)
                    if a in SEES and see_before_change: yield (i, None), (j, c)


def happen(moment, program, state, keep_old=True, commutes=True, now=None):
    values, views = state
    i, c = moment
    if c is None:
        view = tuple(v for v, a in zip(values, program[i]) if a in SEES) + (now,)
        return values, views[:i] + (view,) + views[i + 1:]
    base, merged = values[c]
    if program[i][c] == "merge":
        merged += name((i, c, views[i])),
        new = base, tuple(sorted(merged)) if commutes else merged
    else:
        new = name((i, c, views[i], values[c] if keep_old else None)), ()
    return values[:c] + (new,) + values[c + 1:], views


def start(program):
    return tuple((c, ()) for c in range(len(program[0]))), (None,) * len(program)


def serial(program, clock=False, **values):
    state = start(program)
    moments = [(i, c) for i, accesses in enumerate(program) for c in [None] + [c for c, a in enumerate(accesses) if a in CHANGES]]
    for now, m in enumerate(moments):
        state = happen(m, program, state, now=now if clock else None, **values)
    return state


def overlapped(program, matrix=MATRIX, rule={}, clock=False, **values):
    """The final states of all interleavings. With a clock, a decision depends on when it is made."""
    needs = {(i, c): set() for i, accesses in enumerate(program)
             for c in [None] + [c for c, a in enumerate(accesses) if a in CHANGES]}
    for x, y in constraints(program, matrix, **rule):
        needs[y].add(x)
    todo, seen, ends = [(frozenset(), start(program))], set(), set()
    while todo:
        done, state = todo.pop()
        if len(done) == len(needs): ends.add(state)
        for m in needs:
            if m not in done and needs[m] <= done:
                following = done | {m}, happen(m, program, state, now=len(done) if clock else None, **values)
                if following not in seen:
                    seen.add(following)
                    todo.append(following)
    return ends


def earliest(program):
    """Law 2: every step decides one round after the last step that it waits for."""
    waits = lambda i, j: any(MATRIX.get(pair) == WAIT for pair in zip(program[i], program[j]))
    round_of = []
    for j in range(len(program)):
        round_of.append(1 + max((round_of[i] for i in range(j) if waits(i, j)), default=0))
    return round_of


def in_rounds(program):
    """What the steps see if each decides in its earliest round, on the changes of the rounds before."""
    round_of = earliest(program)
    views = (None,) * len(program)
    for _, j in sorted((r, j) for j, r in enumerate(round_of)):
        values, _ = start(program)
        for i in range(j):                                  # what j sees: the earlier changes of these cells, in commit order
            for c, (a, b) in enumerate(zip(program[i], program[j])):
                if a in CHANGES and b in SEES:
                    assert round_of[i] < round_of[j]
                    values, _ = happen((i, c), program, (values, views))
        _, views = happen((j, None), program, (values, views))
    return views


def one_copy(program):
    """The fewest rounds for a serial result if a cell has one value: a round decides, and then its changes happen in order."""
    for last in range(1, len(program) + 1):
        for round_of in itertools.product(range(last), repeat=len(program)):
            state = start(program)
            for r in range(last):
                now = [i for i in range(len(program)) if round_of[i] == r]
                for m in [(i, None) for i in now] + [(i, c) for i in now for c, a in enumerate(program[i]) if a in CHANGES]:
                    state = happen(m, program, state)
            if state == serial(program): return last


def programs(steps, cells):
    """Every footprint of every step. Cells can be renamed, so each set of columns is taken once."""
    columns = itertools.product(("none",) + LATER, repeat=steps)
    return [tuple(zip(*p)) for p in itertools.combinations_with_replacement(columns, cells)]


def check(name, ok):
    print(("ok    " if ok else "WRONG ") + "machine  " + name, flush=True)
    return ok


def main(steps=3, cells=2):
    scope = programs(steps, cells)
    size = f"all {len(scope)} programs of {steps} steps on {cells} cells"
    def wrong(matrix=MATRIX, rule={}, **how):
        return any(overlapped(p, matrix, rule, keep_old=False, **how) != {serial(p, keep_old=False, **how)} for p in programs(2, 1))
    weaker = {WAIT: ORDER, ORDER: FREE}
    entries = [e for e in MATRIX if MATRIX[e] != FREE]
    chain = [("set", "none"), ("read", "read"), ("none", "set"), ("none", "read")]
    good = [
        check(f"checked: law 1: {size}: every overlapped run is serial", all(overlapped(p) == {serial(p)} for p in scope)),
        check(f"checked: law 2: {size}: deciding in as many rounds as the longest chain of waits is serial",
              all(in_rounds(p) == serial(p)[1] for p in scope)),
        check(f"witness: each of the {len(entries)} waits and orders is needed: one step weaker gives a run that is not serial",
              all(wrong(matrix={**MATRIX, e: weaker[MATRIX[e]]}) for e in entries)),
        check("witness: an order among changes only is too weak: a step would see the change of a later step",
              wrong(rule={"see_before_change": False})),
        check("witness: a wait for the decision only is too weak: the later step has to see the change",
              wrong(rule={"see_the_change": False})),
        check("witness: law 1 needs a merge operator that commutes", wrong(commutes=False)),
        check("witness: law 1 needs B3: a decision that looks at a clock", wrong(clock=True)),
        check(f"witness: law 2 needs several values of a cell: set p; read p and q; set q; read q: {max(earliest(chain))} rounds, "
              f"with one value {one_copy(chain)}", one_copy(chain) > max(earliest(chain)))]
    raise SystemExit(not all(good))


if __name__ == "__main__":
    main(*map(int, sys.argv[1:]))
