#!/usr/bin/env python3
"""Checks a run of a Ballarch program from its trace, and a program from its manifest.

  judge TRACE [--manifest M]   replays a run: what steps saw and did, keys, restarts and calls (section 10)
  uses M [--of MODULE]         who names whom, broken rules B7 and B8, and what a change of a module can reach
  waits M                      which steps wait for which, and on what, the worst first (4.1)
  repeat M                     which steps and calls may run again, and why (4.2)
  cuts M [--parts a,b/c]       how the Ball can be divided, or whether one division is allowed (law 7)
  diff OLD NEW                 what breaks stored values and open calls (B10), and what else to look at

Exit code 0: no rule is broken. 1: a rule is broken. 2: the input cannot be read.
Both formats are in conformance/README.md. A manifest names kinds of cells and no keys, so what is said about a kind
is the worst case: two steps, or two parts of one step, meet in one cell.
"""
import argparse, json, operator, sys
from collections import Counter, defaultdict
from itertools import combinations, permutations

SEES, CHANGES = {"read", "update"}, {"set", "merge", "update"}
CELL = {"key": None, "value": None, "default": None, "durable": True, "merge": None, "repeats": False}
STEP = {"role": "plain", "of": None, "input": None, "reply": None, "touches": [], "includes": [], "calls": [], "later": []}
PORT = {"repeats": False, "keyFor": 0, "linger": 0}


class BadInput(Exception):
    pass


def named(items):
    return ", ".join(map(str, items)) or "none"


def closure(start, following):
    """All that can be reached from `start`, nearest first, as {item: why}. `following` gives (item, why) pairs."""
    found, queue = dict.fromkeys(start, ""), list(start)
    for item in queue:
        for other, why in following(item):
            if other not in found:
                found[other] = why
                queue.append(other)
    return found


class Program:
    """What a manifest declares, by name. A field that the manifest leaves out has the value in CELL, STEP or PORT."""

    def __init__(self, manifest):
        modules = manifest["modules"]
        self.modules = [m["name"] for m in modules]
        self.cells = {c["name"]: {**CELL, **c, "module": m["name"]} for m in modules for c in m["cells"]}
        self.steps = {s["name"]: {**STEP, **s, "module": m["name"], "calls": [{**PORT, **c} for c in s.get("calls", [])]} for m in modules for s in m["steps"]}
        self.ports = {c["port"]: c for s in self.steps.values() for c in s["calls"]}
        self.guards, self.reactions, self.includers, self.seers = (defaultdict(list) for _ in range(4))
        self.asker = {}                                                 # a step that receives an outcome or a timer: who asked
        for name, s in self.steps.items():
            s["names"] = s["includes"] + [s["of"]] * (s["role"] != "plain")
            s["then"] = [c["then"] for c in s["calls"]] + s["later"]
            kinds = [t["cells"] for t in s["touches"]]
            unknown = [x for x in s["names"] + s["then"] if x not in self.steps] + [k for k in kinds if k not in self.cells]
            if unknown:
                raise BadInput(f"{name} names {named(unknown)}, which the manifest does not declare")
            for t in s["touches"]:
                if t["access"] in SEES:
                    self.seers[t["cells"]].append(name)
            for other in s["includes"]:
                self.includers[other].append(name)
            if s["role"] != "plain":
                (self.guards if s["role"] == "guard" else self.reactions)[s["of"]].append(name)
            self.asker.update(dict.fromkeys(s["then"], name))

    def parts(self, step):
        return self.steps[step]["includes"] + self.guards[step] + self.reactions[step]

    def whole(self, step, reactions=True):
        """The step and all that can run as a part of it, as declared; if asked, without the reactions."""
        return [self.steps[s] for s in closure([step], lambda s: ((x, s) for x in self.parts(s) if reactions or x not in self.reactions[s]))]

    def accesses(self, step):
        """{kind: all accesses} of the step with its parts."""
        found = defaultdict(set)
        for t in (t for s in self.whole(step) for t in s["touches"]):
            found[t["cells"]].add(t["access"])
        return found

    def footprint(self, step):
        """{kind: access} of the step with its parts. Different accesses combine to `update` (section 4)."""
        return {k: min(a) if len(a) == 1 else "update" for k, a in self.accesses(step).items()}

    def guarded(self, step):
        """The guards that can refuse the step or a part of it."""
        return [g for s in self.whole(step) for g in self.guards[s["name"]]]

    def asks(self, step):
        whole = self.whole(step)
        return sorted({f"it calls {c['port']}" for s in whole for c in s["calls"]} | {f"it sets a timer for {t}" for s in whole for t in s["later"]})

    def only_reads(self, step):
        return not self.asks(step) and set(self.footprint(step).values()) <= {"read"}

    def runnable(self):
        """Guards and reactions run only as parts of their host."""
        return [s for s in self.steps if self.steps[s]["role"] == "plain"]

    def uses(self):
        """{(module, module that it names): [how]}"""
        found = defaultdict(list)
        for name, s in self.steps.items():
            for other in dict.fromkeys(s["names"]):
                if s["module"] != self.steps[other]["module"]:
                    how = f"{name} includes" if other in s["includes"] else f"{s['role']} on"
                    found[s["module"], self.steps[other]["module"]].append(f"{how} {other}")
        return found


# ---- uses ---------------------------------------------------------------------------------------------------------------

def circle(arrows):
    """The names that lead back to themselves along the arrows."""
    following = defaultdict(list)
    for a, b in arrows:
        following[a].append((b, a))
    return sorted(a for a in list(following) if a in closure([b for b, _ in following[a]], lambda s: following.get(s, ())))


def broken(p):
    """The rules for access and modules that a manifest shows to be broken."""
    found = []

    def need(holds, text):
        found.extend([] if holds else [text])
    for text, arrows in ("B7: modules name", set(p.uses())), ("B8: steps contain", {(s, x) for s in p.steps for x in p.parts(s)}):
        need(not circle(arrows), f"{text} each other: {named(circle(arrows))}")
    for name, s in p.steps.items():
        for kind, access in ((p.cells[t["cells"]], t["access"]) for t in s["touches"]):
            need(kind["module"] == s["module"], f"B7: {name} touches {kind['name']}, which belongs to {kind['module']}")
            need(kind["merge"] or access != "merge", f"section 4: {name} merges into {kind['name']}, which has no operator")
        own = p.whole(name, reactions=False)                            # what a reaction changes is no change of the step (section 6)
        changes = {x["module"] for x in own if x["then"] or any(t["access"] in CHANGES for t in x["touches"])}
        need(s["role"] != "guard" or p.only_reads(name), f"B8: {name} is a guard, so it may only read and refuse")
        need(s["role"] != "reaction" or changes <= {s["module"]}, f"B8: {name} is a reaction, so it may change cells and make calls only in steps of {s['module']}")
        must = "receives an outcome or a timer" if name in p.asker else "is a reaction" if s["role"] == "reaction" else ""
        need(not must or not p.guarded(name), f"B8: {name} {must}, so {named(p.guarded(name))} must not be able to refuse it")
        need(changes or name in p.asker or not p.reactions[name], f"B8: {name} only reads, so it may run without a commit, and {named(p.reactions[name])} cannot react to it")
        for x in s["then"]:
            need(p.steps[x]["module"] == s["module"], f"B8: {name} continues with {x}, which is not a step of {s['module']}")
        for a, b in combinations(p.reactions[name], 2):
            one, two = ({**p.footprint(r), **{f"port {c['port']}": c["access"] for s in p.whole(r) for c in s["calls"]}} for r in (a, b))
            for k in one.keys() & two.keys():
                need(relation(one[k], two[k]) == "free", f"B8: {a} and {b} both touch {k}, so their order would matter")
    return found


def reach(p, module):
    """{step of another module: why a change of this module's code can reach it}, if the same requests come in the same order.

    By B2 and B3 a step depends on its parts, its input and the values it sees, so every other step does what it did.
    """
    def follow(s):
        yield from ((x, f"includes {s}") for x in p.includers[s])
        if p.steps[s]["role"] == "guard":
            yield p.steps[s]["of"], f"is guarded by {s}"
        yield from ((x, f"gets its input from {s}") for x in p.parts(s) + p.steps[s]["then"])
        for k in (t["cells"] for t in p.steps[s]["touches"] if t["access"] in CHANGES):
            yield from ((x, f"sees {k}, which {s} changes") for x in p.seers[k])
    return {s: why for s, why in closure([s for s in p.steps if p.steps[s]["module"] == module], follow).items() if why}


def show_uses(p, of=None):
    if of and of not in p.modules:
        raise BadInput(f"there is no module {of}")
    uses, wrong = p.uses(), broken(p)
    for m in [of] if of else p.modules:
        near, others = reach(p, m), [s for s in p.steps if p.steps[s]["module"] != m]
        print(f"{m}: named by {named(sorted(a for a, b in uses if b == m))}; a change of its code can reach {len(near)} of {len(others)} steps of other modules")
        print("".join(f"  names {b}: {named(how)}\n" for (a, b), how in uses.items() if a == m), end="")
        if of:
            print("".join(f"  {s} {why}\n" for s, why in near.items()) + f"  out of reach: {named(s for s in others if s not in near)}")
    print("\n".join(wrong) or "B7 and B8 hold.")
    if not of:
        print("With --of MODULE: which steps a change of that module can reach, and why.")
    return wrong


# ---- waits --------------------------------------------------------------------------------------------------------------

def relation(earlier, later):
    """The matrix of 4.1."""
    if earlier in CHANGES and later in SEES:
        return "wait"
    return "free" if earlier == later and earlier in ("read", "merge") else "order"


def waits(p):
    """[(kind, steps with `update`, {step: the steps that it waits for})], the worst first.

    A step that only reads may run on a snapshot (section 5), so it waits for nobody.
    """
    found, steps = [], {s: p.footprint(s) for s in p.runnable() if not p.only_reads(s)}
    for kind in p.cells:
        busy = {s: f[kind] for s, f in steps.items() if kind in f}
        on = {b: [a for a in busy if relation(busy[a], busy[b]) == "wait"] for b in busy}
        found.append((kind, [s for s in busy if busy[s] == "update"], {b: a for b, a in on.items() if a}))
    return sorted(found, key=lambda f: (not f[1], -sum(map(len, f[2].values()))))


def show_waits(p):
    table = waits(p)
    for kind, serial, on in (row for row in table if row[2]):
        print(f"{kind}:" + (f" one step at a time per cell; seen and changed by {named(serial)}" if serial else ""))
        for step, others in on.items():
            wide = [t["all"] for s in p.whole(step) for t in s["touches"] if t["cells"] == kind and t.get("all") is not None]
            print(f"  {step} waits for {named(others)}" + (f", whatever the key{'' if any(wide) else ' in one group'}" if wide else ""))
    for text, items in (("Nobody waits for a change of", [kind for kind, _, on in table if not on]),
                        ("These only read, so they may run on a snapshot and wait for nobody", list(filter(p.only_reads, p.runnable())))):
        print(f"{text}: {named(items)}\n" * bool(items), end="")
    if any(serial for _, serial, _ in table):
        print("If one step at a time is too slow: use `merge` where no condition is checked, or divide the cell into shares (section 5).")


# ---- repeat -------------------------------------------------------------------------------------------------------------

def repeatable(p, step):
    """(now, late, why) for a second run with the same input, by 4.2. Late is "if" when it depends on what ran in between."""
    never, footprint = p.asks(step), p.footprint(step)
    for kind, declared in p.accesses(step).items():
        if footprint[kind] == "update":
            never.append(f"it updates {kind}" if "update" in declared else f"it may {' and '.join(sorted(declared))} one cell of {kind}")
        elif footprint[kind] == "merge" and not p.cells[kind]["repeats"]:
            never.append(f"it merges into {kind} with {p.cells[kind]['merge']}")
    if never:
        return "no", "no", never
    seen, given, blended = ([k for k, a in footprint.items() if a == wanted] for wanted in ("read", "set", "merge"))
    if len(seen) == len(footprint):
        return "yes", "yes", ["it changes nothing"]
    # What a part gets as its input may come from a cell that another part sees, so only the changes of the step itself count.
    if seen and not all(s["name"] == step and t.get("from") == "input" for s in p.whole(step) for t in s["touches"] if t["access"] in CHANGES):
        return "yes", "no", [f"what it changes may depend on {named(seen)}"]
    when = [f"whether it refuses does not depend on {named(seen)}"] * bool(seen) + [f"nothing else changed {k} since" for k in given]
    for k in blended:                                                   # a merge undoes a `set` that came after its first run
        others = [s for s in p.runnable() if p.footprint(s).get(k) in ("set", "update")]
        when += [f"none of {named(others)} changed {k} since"] if others else []
    return ("yes", "if", when) if when else ("yes", "yes", ["the same merge twice is like once"])


def may_resend(call):
    """4.2 for a call or a port, without a key. The order per target keeps later calls of a `set` behind it."""
    return call["access"] in ("read", "set") or call["access"] == "merge" and call["repeats"]


def show_repeat(p):
    print("Again with the same input, also the same time and new ids, and without a key. Now: directly after the first run. Late: after runs of others.")
    width = max(map(len, p.runnable()), default=0)
    for s in p.runnable():
        now, late, why = repeatable(p, s)
        print(f"{s:{width}}  now {now:3}  late {late:3}  {'; '.join(why)}")
    print("With a key every step may run again.")
    for name, port in p.ports.items():
        until = f"up to {(port['keyFor'] - port['linger']) / 1000:g} s after the commit of the call, and not after a crash that stopped the clock"
        again = "send again" if may_resend(port) else f"send again only with a key, {until}" if port["keyFor"] > port["linger"] else "do not send again"
        print(f"call to {name} ({port['access']}), if any attempt got no answer: {again}")


# ---- cuts ---------------------------------------------------------------------------------------------------------------

def together(p, step):
    """{module: part of the step} for all modules whose cells or calls the step holds, reactions apart. They need one commit."""
    return {s["module"]: s["name"] for s in reversed(p.whole(step, reactions=False)) if s["touches"] or s["then"] or s["name"] in p.asker}


def joined(parts, sets):
    """The parts, after those that share one of the sets have become one."""
    for s in sets:
        parts = [x for x in parts if not x & s] + [frozenset().union(*(x for x in parts if x & s))]
    return frozenset(parts) - {frozenset()}


def messages(p, parts):
    """{(part, part): [reactions]} for the reactions that would have to cross, and {(part, port): [steps]} for the calls. A target
    counts as a part. A manifest names no targets, so each port stands for one; a `read` port of the same thing does not show."""
    found = defaultdict(list)
    for s, c, a in ((s, c, a) for s in p.steps.values() for c in s["calls"] for a in parts if s["module"] in a):
        found[a, frozenset([f"port {c['port']}"])].append(s["name"])
    for host, reaction in ((host, r) for host in p.steps for r in p.reactions[host]):
        for a, b in permutations(parts, 2):
            if a & together(p, host).keys() and b & together(p, reaction).keys():
                found[a, b].append(reaction)
    return found


def loop(arrows):
    """The parts on loops of arrows, whatever way they point, or []: take parts away that have one neighbor."""
    for a, b in arrows:
        if (b, a) in arrows:
            return [a, b]
    pairs = {frozenset(x) for x in arrows}
    while True:
        neighbors = Counter(x for pair in pairs for x in pair)
        rest = {pair for pair in pairs if all(neighbors[x] > 1 for x in pair)}
        if rest == pairs:
            return list(neighbors)
        pairs = rest


def divisions(p, limit=2000):
    """The divisions with the most parts that law 7 allows, or [] if there are too many ways to try.

    A loop goes away only if two of its parts become one, so each pair is tried. Every round has one part less, so the
    first round with a result has the most parts.
    """
    holders = {m for s in p.steps for m in together(p, s)} | {c["module"] for c in p.cells.values()}
    level = {joined([frozenset([m]) for m in holders], [together(p, s).keys() for s in p.steps])}
    while len(level) <= limit:
        good = [d for d in level if not loop(messages(p, d))]
        if good:
            return good
        level = {joined(d, [a | b]) for d in level for a, b in combinations([x for x in loop(messages(p, d)) if x in d], 2)}
    return []


def objections(p, parts):
    """Why law 7 does not apply to a division, or []."""
    found = []
    for s, held in ((s, together(p, s)) for s in p.steps):
        if sum(bool(x & held.keys()) for x in parts) > 1:
            found.append(f"{s} needs {named(sorted(held))} in one commit, through {named(x for x in held.values() if x != s)}. A cut here needs a call, and a step for its outcome")
    around = loop(messages(p, parts))
    if around:
        found.append(f"Reactions {'go both ways between' if len(around) == 2 else 'and calls form a loop through'} {label(around)}, so an effect could arrive before its cause")
    return found


def label(parts):
    return " ".join(sorted("{" + named(sorted(x)) + "}" for x in parts))


def show_cuts(p, chosen=None):
    parts = [frozenset(x.split(",")) for x in (chosen or "").split("/")]
    if chosen and sorted(m for x in parts for m in x) != sorted(p.modules):
        raise BadInput(f"--parts has to name each module once: {named(p.modules)}")
    wrong = objections(p, parts) if chosen else []
    found = [parts] if chosen else sorted(divisions(p), key=label)
    for text in wrong or [f"{named(sorted(together(p, s)))} stay together: {s} needs them in one commit" for s in p.steps if len(together(p, s)) > 1]:
        print(text)
    for d in found:
        print(f"{'not allowed' if wrong else 'allowed'} by law 7: {label(d)}" if len(d) > 1 else f"The Ball cannot be divided: {label(d)}")
        sent = messages(p, d)
        for (a, b), how in sent.items():
            if b in d and not wrong:
                print(f"  {label([a])} sends to {label([b])}, once and in order, for: {named(how)}")
        access = {x: p.ports[next(iter(x)).split(" ", 1)[1]]["access"] for _, x in sent if x not in d}
        for port in access:
            callers = [a for a, b in sent if b == port]
            if len(callers) > 1:
                fit = access[port] != "set"
                print(f"  {label(callers)} call {named(port)}. A manifest does not name targets, so this counts as one target that they share"
                      + ("" if fit else ". If they do, declare it `update`: a `set` that is sent again may undo a newer one of the other part (section 7)"))
        for (a, x), (b, y) in permutations([(a, x) for a, x in sent if x in access], 2):
            if a != b and access[x] == "read" != access[y]:
                print(f"  If {named(x)} reads what {named(y)} changes, they are one target of {label([a, b])}, and this division may not be allowed")
        free = [m for m in p.modules if not any(m in x for x in d)]
        if free:
            print(f"  without cells and calls, so it goes where it is used: {named(free)}")
    if not found:
        print("Reactions form too many loops to list the divisions; check one with --parts.")
    return wrong


# ---- diff ---------------------------------------------------------------------------------------------------------------

def compare(old, new):
    """(breaks, notes) between two versions, by B10: stored values, open calls and kept keys outlive the code."""
    breaks, notes = [], []

    def same(found, what, was, now, fields):
        found.extend(f"{what}: {f} was {was[f]}, is {now[f]}" for f in fields if was[f] != now[f])
    for k, c in ((k, c) for k, c in old.cells.items() if c["durable"]):
        if k in new.cells:                                              # the default matters: a cell that has it may not be stored
            same(breaks, k, c, new.cells[k], ["key", "value", "default", "durable"] + (["merge", "repeats"] if c["merge"] else []))
        else:
            breaks.append(f"{k} is gone, and its stored values with it")
    for name, port in old.ports.items():
        if name in new.ports:
            same(breaks, f"port {name}", port, new.ports[name], ["access", *PORT])
        else:
            breaks.append(f"port {name} is gone, and open calls name it")
    for name in old.steps:
        if name in new.steps:                                           # open calls keep the input of the step that they end with
            was, now = ({**p.steps[name], "guards": named(p.guarded(name)), "footprint": named(f"{a} {k}" for k, a in p.footprint(name).items())} for p in (old, new))
            same(breaks if name in old.asker else notes, name, was, now, ["guards"] + [f for f in ("input", "reply") if was[f] and now[f]])
            same(notes, name, was, now, ["footprint"])
        elif name in old.asker:
            breaks.append(f"{name} is gone, and open calls or timers of {old.asker[name]} name it")
        elif old.steps[name]["role"] == "plain":
            notes.append(f"{name} is gone; an answer that was kept for a key is not found under another name")
    return breaks, notes


def show_diff(old, new):
    breaks, notes = compare(old, new)
    print("\n".join([f"breaks B10: {x}" for x in breaks] + [f"look at: {x}" for x in notes] + ["Nothing that a manifest shows breaks B10."] * (not breaks)))
    return breaks


# ---- judge --------------------------------------------------------------------------------------------------------------

UNKNOWN = "a value that the judge cannot compute"
OPERATORS = {"+": operator.add, "max": max, "min": min, "or": operator.or_}


def merged(op, old, operand):
    """Integers have no limit. For another type or operator, the next step that sees the cell tells the result."""
    return OPERATORS[op](old, operand) if op in OPERATORS and type(old) is type(operand) is int else UNKNOWN


def agree(a, b):
    return a == b or UNKNOWN in (a, b)


def kind_of(cell):
    return cell.split("[")[0]


def hidden(cell):
    """Calls and answers kept for keys are cells of the Ball as well, so they commit and crash like the others."""
    return cell.startswith(("call ", "key "))


def covered(p, step):
    """What the footprint of a step allows in its `do`, as (what, kind or port, ...), and the steps that receive its outcomes."""
    found = {("later",)} if any(s["later"] for s in p.whole(step)) else set()
    for s in p.whole(step):
        for t in s["touches"]:
            merge = p.cells[t["cells"]]["merge"]
            allows = {"read": ["see"], "set": ["set"], "merge": [merge], "update": ["see", "set", merge]}[t["access"]]
            allows += ["group"] * (t.get("all") is not None) + ["all"] * bool(t.get("all"))
            found.update((what, t["cells"]) for what in allows)
        for c in s["calls"]:
            found |= {("call", c["port"], c["access"], c["repeats"]), ("then", c["port"], c["then"])}
        found.update(("then", None, then) for then in s["later"])
    return found


class Judge:
    """Replays a trace line by line and collects the broken rules in `problems`."""

    def __init__(self, program=None):
        self.program, self.problems, self.notes, self.seen = program, [], [], Counter()
        self.covered = {s: covered(program, s) for s in program.steps} if program else {}
        self.ports = defaultdict(lambda: PORT if program else {"keyFor": float("inf"), "linger": 0, "lookup": True}, program.ports if program else {})
        self.line, self.last, self.past, self.work = 0, 0, None, {}     # past: {cell: [(commit, value)]}; work: after the last commit
        self.receiving = None                                           # the call whose outcome the next step receives
        self.time, self.stopped, self.timeless = None, False, False     # the clock; whether it went back; whether a line has no time
        self.made, self.born, self.older = {}, {}, set()                # all calls; when each was committed; those older than the trace
        self.sent, self.tries = set(), defaultdict(list)                # the calls that were sent; when, for each attempt that was not answered with `not`
        self.lanes, self.silent = defaultdict(list), {}                 # per target: calls in commit order; the last attempt without an answer
        self.effects, self.doubtful, self.newest = Counter(), [], {}    # newest: per target, the latest call whose effect happened

    def need(self, rule, holds, otherwise):
        if not holds:
            self.problems.append(f"line {self.line}: {rule}: {otherwise}")

    def unchecked(self, what):
        self.notes += [f"not checked: {what}"] * (f"not checked: {what}" not in self.notes)

    def read(self, lines):
        for self.line, text in enumerate(lines, 1):
            try:
                line = json.loads(text)
                kind = next((k for k in ("start", "step", "commit", "send", "not", "end", "effect", "forget", "cells") if k in line), None)
                if not kind or (self.past is None and kind != "start"):
                    raise ValueError("a trace begins with a start line" if kind else "there is no such line")
                self.seen[kind] += 1
                if kind in ("start", "commit", "send"):
                    before, self.time = self.time, line.get("time")
                    self.timeless = self.timeless or self.time is None
                    self.stopped = not self.timeless and before is not None and self.time < before
                    if self.stopped and kind != "start":
                        raise ValueError(f"the time goes back from {before} without a restart")
                if kind not in ("send", "not", "end", "effect") or line[kind] not in self.older:
                    getattr(self, "on_" + kind)(line)
            except (KeyError, ValueError, TypeError, AttributeError) as e:
                raise BadInput(f"line {self.line} is not in the format of conformance/README.md: {type(e).__name__} {e}: {text.strip()[:200]}")
        if self.past is None:
            raise BadInput("the trace is empty")
        counted = {port for port, _ in self.effects}
        self.problems += [text for port, text in self.doubtful if port in counted]
        for port in sorted({port for port, _ in self.doubtful} - counted):
            self.unchecked(f"whether Done is true for {port}, because its target writes no effect lines")
        return self

    def default(self, cell):
        return None if hidden(cell) else self.defaults[kind_of(cell)]

    def value(self, cell, at=None):
        """The newest value, or the one after commit `at`."""
        if at is None and cell in self.work:
            return self.work[cell]
        return next((v for n, v in reversed(self.past.get(cell, ())) if at is None or n <= at), self.default(cell))

    # Steps

    def on_step(self, line):
        name, at, mine = line["step"], line.get("at"), {}               # mine: what the step has changed so far
        self.need("B4", at is None or 0 <= at <= self.last, f"{name} ran on commit {at}, and the last one is {self.last}")
        self.need("B2", not self.program or name in self.covered, f"the manifest has no step {name}")
        for what, cell, *rest in line["do"]:
            v = rest[0] if rest else {}
            group = what == "all" and "[" in cell
            entry = (what, v["port"], v["access"], v["repeats"]) if what == "call" else (what,) if what == "later" else ("group" if group else what, kind_of(cell))
            self.need("B2", entry in self.covered.get(name, [entry]), f"{name} did not declare `{what}` for {v if what == 'call' else cell}")
            self.need("section 5", at is None or what in ("see", "all"), f"{name} ran on a snapshot, and it changes something")
            if what in ("call", "later"):
                self.need("B6", not mine.get(f"call {cell}") and not self.value(f"call {cell}"), f"{name} made call {cell}, which exists")
                mine[f"call {cell}"] = {"id": cell, "port": None, "to": None, "key": None, **v, "by": name, "outcome": None, "closed": False}
                continue
            if what == "all":                                           # the cells that it does not list have the default
                begin = cell if group else cell + "["
                v = {**{c: self.default(c) for c in {**self.past, **self.work, **mine} if c.startswith(begin)}, **v}
            for c, value in v.items() if what == "all" else [(cell, v)]:
                now = mine[c] if c in mine else self.value(c, at)
                if what in ("see", "all"):
                    self.need("B4", agree(now, value), f"{name} saw {c} = {value}, but the steps before it leave {now}")
                if what == "set" or (what in ("see", "all") and now == UNKNOWN):
                    mine[c] = value
                elif what not in ("see", "all"):
                    mine[c] = merged(what, now, value)
        if not {"reply", "refused", "fault"} & line.keys():
            raise ValueError("a step ends with reply, refused or fault")
        if at is None:
            self.receive(name, line)
            self.keep(name, line, mine)

    def keep(self, name, line, mine):
        """An accepted step changes the cells. A step with a key also keeps its answer; after a fault there is none."""
        if "reply" in line:
            self.work.update(mine)
            for n, c in enumerate(c for cell, c in mine.items() if cell.startswith("call ")):
                c["place"] = self.line, n                               # in commit order
                self.made[c["id"]] = c
                self.lanes[c["port"], c["to"]].append(c["id"])
        if "key" in line:
            cell, answer = f"key {name} {line['key']}", {k: line[k] for k in ("reply", "refused") if k in line}
            first = self.value(cell)
            self.need("B5", not first or line["do"] or answer == first, f"{name} got the key {line['key']} again, and answered {answer}, not {first}")
            self.need("B5", not first or not line["do"], f"{name} got the key {line['key']} again, and ran again, and no `forget` line says that its answer was dropped")
            self.work[cell] = first or answer

    def on_forget(self, line):
        """The machine dropped the answer to a key: a change like others, final with the next commit."""
        self.work["key {} {}".format(*line["forget"])] = None

    def on_commit(self, line):
        self.no_receiver()
        self.need("B4", line["commit"] > self.last, f"commit {line['commit']} follows commit {self.last}")
        self.last = line["commit"]
        self.commit(self.work)

    def commit(self, values):
        for cell, v in values.items():
            self.past.setdefault(cell, []).append((self.last, v))
            if cell.startswith("call "):
                self.born.setdefault(v["id"], self.time)
        self.work = {}

    def on_cells(self, line):
        """Finds a wrong last value, and a wrong merge into a cell that no step sees."""
        for c in {**self.past, **self.work, **line["cells"]}:
            value = line["cells"].get(c, self.default(c))
            self.need("B4", hidden(c) or agree(self.value(c), value), f"the machine ends with {c} = {value}, but the steps leave {self.value(c)}")

    # Calls

    def call(self, id, doing):
        """The record of a call that something happens to; None if the trace does not show who made it."""
        c = self.value(f"call {id}")
        self.need("B6", c, f"call {id} {doing}, and no accepted step made it")
        self.need("B6", not c or self.value(f"call {id}", self.last), f"call {id} {doing} before the step that made it was committed")
        self.need("B6", not c or not c["closed"], f"call {id} {doing} after it had ended")
        return c

    def is_open(self, id):
        """No outcome is committed. The step that made the call may still wait for its commit."""
        return bool(self.value(f"call {id}")) and not (self.value(f"call {id}", self.last) or {"outcome": None})["outcome"]

    def within(self, c, times):
        """Attempts at these times arrive while the target knows the key of the call: `linger` still fits into `keyFor`."""
        port, made = self.ports[c["port"]], self.born.get(c["id"])      # None: before a crash that stopped the clock
        return c["key"] is not None and port["keyFor"] > 0 and (self.timeless or made is not None and max(times) + port["linger"] <= made + port["keyFor"])

    def on_send(self, line):
        """A call may be sent if each attempt so far was answered with `not` or a repeat is allowed, and if its target is free."""
        id, now = line["send"], self.time
        c = self.call(id, "was sent")
        if not c or c["closed"]:
            return
        port, target = self.ports[c["port"]], (c["port"], c["to"])
        if self.program and self.timeless and (port["keyFor"] or port["linger"]):
            self.unchecked(f"`keyFor` and `linger` of {c['port']}, because a start, commit or send line has no `time`")
        again = not self.tries[id] or may_resend(c) or self.within(c, [now])
        self.need("B5", again, f"call {id} to {c['port']} was sent again. An attempt before got no answer, and the port does not allow a repeat now")
        self.sent.add(id)
        self.tries[id].append(now)
        if c["to"] is None:
            return
        lane = self.lanes[target]
        for other in [x for x in lane if not self.is_open(x)]:          # Done and NotDone answer one attempt. The trace does not say which: the last
            lane.remove(other)
            silent = self.tries[other][:None if self.value(f"call {other}")["outcome"] == "Unknown" else -1]
            if silent:
                self.silent[target] = silent[-1]
        earlier = lane[:lane.index(id)] if id in lane else []
        self.need("section 7", not earlier, f"call {id} left while an earlier call to the same target was open: {named(earlier)}")
        last = self.silent.get(target, float("-inf"))
        self.need("section 7", self.timeless or now - last >= port["linger"], f"call {id} left at {now}. An attempt before it, which counts as sent at {last}, may arrive for {port['linger']} ms")

    def on_not(self, line):
        """The target answered that an attempt had no effect, so it counts as never sent. The trace does not say which: the last."""
        del self.tries[line["not"]][-1:]

    def on_effect(self, line):
        id = line["effect"]
        c = self.value(f"call {id}")
        self.need("B6", id in self.sent, f"the effect of call {id} happened before it was sent")
        if c:
            effect = c["port"], c["key"] or id                          # calls with one key are one effect
            self.effects[effect] += 1
            self.need("B5", self.effects[effect] == 1 or may_resend(c), f"the effect of {effect[0]} {effect[1]} happened {self.effects[effect]} times")
            self.need("law 6", c["outcome"] != "NotDone", f"call {id} ended with NotDone, and then its effect happened")
            if c["to"] is not None and c["access"] in ("set", "update"):
                last = self.newest.setdefault((c["port"], c["to"]), c)
                self.need("section 7", last["place"] <= c["place"], f"the effect of call {id} happened after that of call {last['id']}, a later one to the same target")
                self.newest[c["port"], c["to"]] = max(last, c, key=lambda c: c["place"])

    def on_end(self, line):
        self.no_receiver()
        id, outcome = line["end"], line["outcome"]
        c = self.call(id, "ended")
        if not c:
            return
        happened = self.effects[c["port"], c["key"] or id]
        self.need("B6", outcome in (("Done", "NotDone", "Unknown") if c["port"] else ("Time",)), f"call {id} ended with {outcome}, which is not an outcome")
        self.need("B6", c["outcome"] in (None, outcome), f"call {id} ended with {outcome}, and before that with {c['outcome']}")
        self.need("law 6", outcome != "Done" or id in self.sent, f"call {id} ended with Done, and it was never sent")
        self.need("law 6", outcome != "NotDone" or not happened, f"call {id} ended with NotDone, and its effect had happened")
        sure = len(self.tries[id]) < 2 or c["access"] == "read" or self.ports[c["port"]].get("lookup") or self.within(c, self.tries[id])
        self.need("section 7", outcome != "NotDone" or sure, f"call {id} ended with NotDone. More than one attempt was open, and neither `lookup` nor the key covers them all")
        if outcome == "Done" and not happened and c["access"] != "read":
            self.doubtful.append((c["port"], f"line {self.line}: law 6: call {id} ended with Done, and its effect had not happened"))
        self.work[f"call {id}"] = {**c, "outcome": outcome}
        self.receiving = id

    def no_receiver(self):
        self.need("B6", self.receiving is None, f"call {self.receiving} ended, and no step received the outcome")
        self.receiving = None

    def receive(self, step, line):
        """The first step after the end of a call receives its outcome. After a fault the call stays open."""
        id, self.receiving = self.receiving, None
        if id is None:
            return
        c = self.value(f"call {id}")
        self.need("B6", ("then", c["port"], step) in self.covered.get(c["by"], [("then", c["port"], step)]), f"call {id} ended, and {step} ran, which does not receive it")
        self.need("B8", "refused" not in line, f"{step} refused the outcome of call {id}")
        if "reply" in line:
            self.work[f"call {id}"] = {**c, "closed": True}

    # Restarts

    def on_start(self, line):
        start = line["start"]
        defaults, cells, calls = start["defaults"], start["cells"], start.get("calls", [])
        other = [k for k, v in defaults.items() if self.program and self.program.cells.get(k, {}).get("default", UNKNOWN) != v]
        if other:
            raise BadInput(f"line {self.line}: the manifest does not declare {named(other)} with this default, so it belongs to another program")
        if self.past is None and calls:
            self.older = set(calls)
            self.unchecked(f"the calls {named(calls)}, which are older than the trace")
        carried = self.restart(cells, calls) if self.past is not None else {}
        self.defaults, self.last, self.past, self.receiving = defaults, 0, {}, None
        self.commit({**cells, **carried})
        if self.stopped:                                                # nobody knows for how long: no key counts, and attempts count as sent now
            self.born = dict.fromkeys(self.born)
            self.tries.update({id: [self.time] * len(times) for id, times in self.tries.items()})
            self.silent = dict.fromkeys(self.silent, self.time)

    def restart(self, cells, calls):
        """After a crash the durable cells and the open calls must be those of the last commit line, or those after all steps
        before the crash: it may have come between the durable write and the commit line. Returns the calls and answers that are kept."""
        names = {**self.past, **self.work}

        def misfit(at):
            shown = [c for c in {**names, **cells} if not hidden(c) and self.durable(c) and not agree(self.value(c, at), cells.get(c, self.default(c)))]
            still = {c for c in names if c.startswith("call ") and self.value(c, at) and not self.value(c, at)["closed"]}
            return shown + sorted(still ^ {f"call {id}" for id in calls if id not in self.older})
        before, after = misfit(self.last), misfit(None)
        self.need("B9", not before or not after, f"the restart shows {named(before)} neither as the last commit nor as all steps before the crash left them")
        # If both fit, nobody can tell whether an outcome or an answer that changed no cell was kept or dropped, so it does not count.
        kept = {c: self.value(c, None if before else self.last) for c in names if hidden(c) and (after or self.value(c))}
        for lane in self.lanes.values():                                # without the calls that were never committed
            lane[:] = [id for id in lane if kept.get(f"call {id}")]
        return {c: v for c, v in kept.items() if v}

    def durable(self, cell):
        return self.program.cells[kind_of(cell)]["durable"] if self.program else True


def show_judge(judge):
    n, wrong = judge.seen, judge.problems
    more = [f"and {len(wrong) - 10} more; the first problem may be the cause of the others"] if len(wrong) > 10 else []
    if not judge.program:
        judge.unchecked("footprints, `keyFor` and `linger`, because there is no --manifest")
    total = f"{n['step']} steps, {n['commit']} commits, {len(judge.made)} calls, {sum(map(judge.is_open, judge.made))} open, {n['start'] - 1} restarts: "
    print("\n".join(wrong[:10] + more + judge.notes + [total + (f"rejected, problems: {len(wrong)}" if wrong else "accepted")]))
    return wrong


# ---- command line -------------------------------------------------------------------------------------------------------

def load(path):
    try:
        with open(path) as f:
            return Program(json.load(f))
    except (KeyError, TypeError, ValueError) as e:
        raise BadInput(f"{path} is not a manifest: {type(e).__name__} {e}")


def main(argv=None):
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    commands = parser.add_subparsers(dest="command", required=True, metavar="COMMAND")
    for name, arguments in {"judge": ["trace", "--manifest"], "uses": ["manifest", "--of"], "waits": ["manifest"], "repeat": ["manifest"],
                            "cuts": ["manifest", "--parts"], "diff": ["old", "new"]}.items():
        command = commands.add_parser(name)
        for argument in arguments:
            command.add_argument(argument)
    a = parser.parse_args(argv)
    try:
        if a.command == "judge":
            with open(a.trace) as f:
                return 1 if show_judge(Judge(load(a.manifest) if a.manifest else None).read(f)) else 0
        if a.command == "diff":
            return 1 if show_diff(load(a.old), load(a.new)) else 0
        show = {"uses": lambda p: show_uses(p, a.of), "waits": show_waits, "repeat": show_repeat, "cuts": lambda p: show_cuts(p, a.parts)}
        return 1 if show[a.command](load(a.manifest)) else 0
    except (BadInput, OSError) as e:
        print(e, file=sys.stderr)
        return 2


if __name__ == "__main__":
    sys.exit(main())
