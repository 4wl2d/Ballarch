#!/usr/bin/env python3
"""Law 7: every way to divide up to four parts, every divided run of a few steps.

A step runs in one part and has a reaction in every part that its own part points to, and the reactions have reactions in the
same way. Undivided, all of this is one commit. Divided, each part that has to react gets one message. What a part holds is
the list of what ran in it, which is the strictest reading: nothing in it commutes. A cut is right if for every divided run
there is one undivided run of the same steps that gives every part the same list. A target of calls is a part, too: section 7
promises that calls to it leave in commit order. It answers, so something does go back to the part that called: see (4).

Proof for any size. Take a finished divided run, and call the order in which steps ran or were delivered in a part its list.
(1) Two neighbors P -> Q agree: every step in both lists came to Q through P, because reactions go one way and a second way
    from its part to Q would close a cycle; Q gets them once and in the order of P.
(2) One order fits all lists, by induction on the number of parts. Parts without an undirected cycle include a part Q with at
    most one neighbor P. Let L be an order that fits all other lists. A step in Q and in L is also in P, since Q has no other
    neighbor, so by (1) the list of Q and L order their common steps equally. Two total orders that agree on what they share
    fit into one: a cycle in their union would change between them only at shared steps, and so would be a cycle among those.
(3) Run the steps undivided in that order. A step and a reaction see only their own part, their input and the message, so by
    induction along the order every part goes through the same values, and every step gives the same reply.
(4) An outcome is the input of a step of the part that called. In the order of (2) this step comes after the step that called,
    and so after all steps whose calls arrived at the target before. So the undivided machine can have sent the calls in this
    order and got the same answers. It may have to keep an outcome while other steps run, which section 7 allows.
A run with messages still on the way is the beginning of a finished run, so each part then has the beginning of its history.
"""
import itertools


def undivided(homes, edges, parts, order, halves=1, looks_back=False, cascade=False):
    lists = [()] * parts

    def react(part, i, first):
        for a, b in edges:
            if a == part and (first or cascade):
                for h in range(halves):
                    lists[b] += ((i, h) + ((lists[a],) if looks_back else ()),)
                    react(b, i, False)
    for i in order:
        lists[homes[i]] += (i,)
        react(homes[i], i, True)
    return tuple(lists)


def divided(homes, edges, parts, channel=lambda edge, i: edge, in_order=True, times=(1,), halves=1, looks_back=False,
            cascade=False, targets=()):
    """The lists at the end of every divided run. Steps start in the order of their numbers; homes covers all other orders.
    A part in `targets` answers each call: ("end", target, step) goes back to the part that called."""
    todo = [(((),) * parts, (), 0)]
    seen, ends = set(todo), set()

    def ran(part, i, entry, lists, mail, first):
        """Every state after a part got an entry of step i: its messages join the mail, each once or as `times` says."""
        lists = lists[:part] + (lists[part] + (entry,),) + lists[part + 1:]
        targets = [e for e in edges if e[0] == part and (first or cascade)]
        for n in itertools.product(times, repeat=len(targets)):
            sent = tuple((channel(e, i), e, (i, h)) for e, copies in zip(targets, n) for h in range(halves) for _ in range(copies))
            yield lists, mail + sent
    while todo:
        lists, mail, i = todo.pop()
        following = [f + (i + 1,) for f in ran(homes[i], i, i, lists, mail, True)] if i < len(homes) else []
        for k, (ch, (a, b), what) in enumerate(mail):
            if in_order and any(m[0] == ch for m in mail[:k]): continue
            rest = mail[:k] + mail[k + 1:]
            if a in targets:
                following.append((lists[:b] + (lists[b] + (what,),) + lists[b + 1:], rest, i))
                continue
            entry = what + ((lists[a],) if looks_back else ())
            back = (((b, a), (b, a), ("end", b, what[0])),) if b in targets else ()
            following += [(l, m + back, i) for l, m in ran(b, what[0], entry, lists, rest, False)]
        if not following: ends.add(lists)
        for f in following:
            if f not in seen:
                seen.add(f)
                todo.append(f)
    return ends


def wrong_runs(edges, parts, steps, homes=None, orders=itertools.permutations, halves=1, looks_back=False, cascade=False,
               again=False, **flaw):
    """(homes, lists) of the divided runs without an undivided equivalent. `again`: a repeat directly after the first changes nothing."""
    same = dict(halves=halves, looks_back=looks_back, cascade=cascade)
    for home in [homes] if homes else itertools.product(range(parts), repeat=steps):
        possible = {undivided(home, edges, parts, o, **same) for o in orders(range(steps))}
        for lists in divided(home, edges, parts, **same, **flaw):
            if again: lists = tuple(tuple(entry for entry, _ in itertools.groupby(entries)) for entries in lists)
            if lists not in possible: yield home, lists


def one_order(lists, targets):
    """Is there an undivided run that gives these lists? It is an order of steps, arrivals at targets and outcomes that fits
    every list, with every call after its step, every outcome after its call, and the calls to a target in commit order."""
    arrows = set()
    for part, entries in enumerate(lists):
        if part in targets:
            steps, here, ends = zip(*((("step", i), ("at", part, i), ("end", part, i)) for i, _ in entries)) if entries else ((),) * 3
            arrows |= set(zip(steps, here)) | set(zip(here, ends)) | set(zip(steps, steps[1:]))
        else: here = [("step", e) if type(e) is int else e if e[0] == "end" else ("step", e[0]) for e in entries]
        arrows |= set(zip(here, here[1:]))
    while arrows:                                          # take away what nothing comes before, until a circle is left
        rest = {(x, y) for x, y in arrows if any(x == z for _, z in arrows)}
        if rest == arrows: return False
        arrows = rest
    return True


def wrong_calls(edges, parts, steps, cascade=False):
    """The divided runs without an undivided equivalent if every part without arrows of its own is a target of calls."""
    targets = {b for _, b in edges} - {a for a, _ in edges}
    for home in itertools.product(sorted(set(range(parts)) - targets), repeat=steps):
        for lists in divided(home, edges, parts, cascade=cascade, targets=targets):
            if not one_order(lists, targets): yield home, lists


def premise(edges, parts):
    """No undirected cycle, and no two parts that point at each other (which is such a cycle of length two)."""
    group = list(range(parts))
    for a, b in edges:
        if group[a] == group[b]: return False
        group = [group[a] if g == group[b] else g for g in group]
    return True


def graphs(parts):
    """Every graph of parts, one per shape."""
    pairs, shapes = list(itertools.permutations(range(parts), 2)), {}
    for bits in range(2 ** len(pairs)):
        edges = [e for k, e in enumerate(pairs) if bits >> k & 1]
        shape = min(tuple(sorted((p[a], p[b]) for a, b in edges)) for p in itertools.permutations(range(parts)))
        shapes[shape] = None
    return list(shapes)


def check(name, ok):
    print(("ok    " if ok else "WRONG ") + "law7     " + name, flush=True)
    return ok


def main():
    good = []
    for parts in 2, 3, 4:
        shapes = graphs(parts)
        holds, fails = [g for g in shapes if premise(g, parts)], [g for g in shapes if not premise(g, parts)]
        good.append(check(f"checked: {parts} parts: with the {len(holds)} graphs of the premise every run of 4 steps is possible "
                          "undivided", not any(True for g in holds for _ in wrong_runs(g, parts, 4, cascade=True))))
        good.append(check(f"witness: {parts} parts: with each other graph ({len(fails)}) some run of {parts} steps is not",
                          all(any(True for _ in wrong_runs(g, parts, parts)) for g in fails)))
    called = [g for g in graphs(3) if {b for _, b in g} - {a for a, _ in g}]
    holds, fails = [g for g in called if premise(g, 3)], [g for g in called if not premise(g, 3)]
    good.append(check(f"checked: 3 parts, and those without arrows of their own are targets that answer: with the {len(holds)} graphs "
                      "of the premise every run of 4 steps is possible undivided",
                      not any(True for g in holds for _ in wrong_calls(g, 3, 4, cascade=True))))
    good.append(check(f"witness: 3 parts with such targets: with each other graph ({len(fails)}) some run of 2 steps is not",
                      all(any(True for _ in wrong_calls(g, 3, 2)) for g in fails)))
    good.append(check("checked: a target that one part sets: a call may be sent again before the next one leaves",
                      not any(True for _ in wrong_runs([(0, 1)], 2, 3, (0, 0, 0), times=(1, 2), again=True))))
    two, both, triangle, shared = [(0, 1)], [(0, 1), (0, 2)], [(0, 1), (0, 2), (1, 2)], [(0, 2), (1, 2)]
    after = lambda a, b: lambda steps: (o for o in itertools.permutations(steps) if o.index(a) < o.index(b))
    for name, edges, homes, flaw in [
            ("messages arrive in any order", two, (0, 0), dict(in_order=False)),
            ("one queue per reaction instead of one per pair of parts", two, (0, 0), dict(channel=lambda edge, i: i % 2)),
            ("a message arrives twice", two, (0, 0), dict(times=(1, 2))), ("a message is lost", two, (0, 0), dict(times=(0, 1))),
            ("what one step causes in one part arrives as two messages", two, (0, 1), dict(halves=2)),
            ("a reaction reads a cell of the first part", two, (0, 0), dict(looks_back=True)),
            ("parts 0 and 1 call one target, 2, and 1 reacts to 0", triangle, (0, 1), {}),
            ("the same with one queue for all messages", triangle, (0, 1), dict(channel=lambda edge, i: 0)),
            ("parts 0 and 1 set one target, 2, and part 0 sends its call again", shared, (0, 1), dict(times=(1, 2), again=True)),
            ("a caller goes from part 0 to part 1 before the message", two, (0, 1), dict(orders=after(0, 1))),
            ("a caller goes from part 1 to part 2, which has not got the message", both, (0, 1, 2), dict(orders=after(1, 2)))]:
        _, lists = next(wrong_runs(edges, max(map(max, edges)) + 1, len(homes), homes, **flaw), (None, None))
        good.append(check(f"witness: {name}: steps in parts {homes}, lists {lists}", bool(lists)))
    raise SystemExit(not all(good))


if __name__ == "__main__":
    main()
