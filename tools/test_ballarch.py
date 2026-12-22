"""Tests of ballarch.py: each check accepts what is right and rejects a seeded mistake.

What `waits`, `repeat` and `uses` say is also compared with a small machine that runs random programs, and the judge with
a small machine that makes calls and crashes, and whose clock stops now and then.
"""
import contextlib, copy, io, itertools, json, pathlib, random, tempfile, unittest, zlib
from collections import Counter

import ballarch
from ballarch import CHANGES, SEES, Judge, Program

HERE = pathlib.Path(__file__).parent


def step(name, *touches, **more):
    """A touch is written `read stock.left`, and then `all` for the whole kind, `group` for one group or `input` for a value from the input."""
    extra = {"all": {"all": True}, "group": {"all": False}, "input": {"from": "input"}}
    return {"name": name, "touches": [{"access": a, "cells": c, **extra.get(" ".join(x), {})} for a, c, *x in map(str.split, touches)], **more}


def module(name, cells, *steps):
    return {"name": name, "cells": [{"name": f"{name}.{c}", "default": 0, "merge": m, "repeats": m == "max"} for c, m in cells.items()], "steps": list(steps)}


def on(role, host, *touches, module, **more):
    return step(f"{module}.{role}:{host}", *touches, role=role, of=host, **more)


def program(*modules):
    return Program({"modules": copy.deepcopy(list(modules))})


PAY = {"port": "pay", "access": "update", "repeats": False, "keyFor": 1000, "linger": 100, "then": "orders.paid"}
MAIL = {"port": "mail", "access": "update", "repeats": False, "then": "orders.paid"}
LAMP = {"port": "lamp", "access": "set", "repeats": True, "linger": 50, "then": "orders.paid"}
STOCK = module("stock", {"left": "+"}, step("stock.take", "update stock.left"), step("stock.put", "merge stock.left"), step("stock.count", "read stock.left"))
ORDERS = module("orders", {"state": None},
                step("orders.place", "set orders.state", includes=["stock.take"], calls=[PAY, MAIL, LAMP], later=["orders.late"]),
                step("orders.paid", "update orders.state"), step("orders.late", "set orders.state"))
POINTS = module("points", {"points": "+", "best": "max"}, on("reaction", "orders.paid", "merge points.points", module="points"), step("points.best", "merge points.best"))
LIMIT = module("limit", {}, on("guard", "orders.place", module="limit"))
SHOP = program(STOCK, ORDERS, POINTS, LIMIT)


# ---- a machine for random programs --------------------------------------------------------------------------------------

class Refused(Exception):
    pass


def mix(*values):
    return zlib.crc32(repr(values).encode())


KEYS = "a/1", "a/2", "b/1"                                              # of which the first two are one group


class Machine:
    """Runs one step after another. What a step decides is some function of its input and of what it sees, which another version changes."""

    def __init__(self, p, changed=None, cells=()):
        self.p, self.changed, self.cells = p, changed, dict(cells)
        self.lines, self.history = [{"start": {"defaults": dict.fromkeys(p.cells, 0), "cells": dict(cells)}}], [dict(cells)]
        self.log = {s: [] for s in p.steps}                             # what each step did, also as a part of another

    def run(self, name, x):
        self.do, before = [], dict(self.cells)
        try:
            line = {"step": name, "do": self.do, "reply": self.part(name, x)}
        except Refused:
            line, self.cells = {"step": name, "do": self.do, "refused": "no"}, before
        self.history.append(dict(self.cells))
        self.lines += [line, {"commit": len(self.history) - 1}]
        return line

    def peek(self, name, x, at):
        """A step that only reads, on the state after an earlier commit."""
        now, self.cells = self.cells, self.history[at]
        self.run(name, x)
        self.lines[-2:], self.cells = [{**self.lines[-2], "at": at}], now
        self.history.pop()

    def see(self, touch, cell):
        if touch.get("all") is None:
            self.do.append(["see", cell, self.cells.get(cell, 0)])
        else:
            name = touch["cells"] + ("" if touch["all"] else "[a/")
            self.do.append(["all", name, {c: v for c, v in self.cells.items() if v and c.startswith(name) and c.split("[")[0] == touch["cells"]}])
        return sorted(self.do[-1][2].items()) if touch.get("all") is not None else self.do[-1][2]

    def part(self, name, x):
        s = self.p.steps[name]
        code = name, x, s["module"] == self.changed
        for g in self.p.guards[name]:
            self.part(g, x)
        cells, replies = [f"{t['cells']}[{KEYS[mix(code, i) % 3]}]" for i, t in enumerate(s["touches"])], []
        seen = [self.see(t, c) for c, t in zip(cells, s["touches"]) if t["access"] in SEES]
        if s["role"] != "reaction" and mix(code, seen) % 4 == 0:
            raise Refused
        for half in 0, 1:                                               # some changes before the included steps, some after
            for i, (c, t) in list(enumerate(zip(cells, s["touches"])))[half::2]:
                v, op = mix(code, i, *([] if "from" in t else [seen, replies])) % 9, self.p.cells[t["cells"]]["merge"]
                if t["access"] in CHANGES:
                    self.do.append([op if t["access"] == "merge" else "set", c, v])
                    self.cells[c] = v if t["access"] != "merge" else max(self.cells.get(c, 0), v) if op == "max" else self.cells.get(c, 0) + v
            replies += [self.part(other, mix(code, seen, replies) % 5) for other in s["includes"] if not half]
        reply = mix(code, seen, replies, "reply") % 50
        self.log[name].append((x, seen, reply))
        for r in self.p.reactions[name]:
            self.part(r, mix(x, reply) % 5)
        return reply


def random_program(r, modules=4):
    while True:
        made, hosts = [], []
        for m in range(modules):
            name = f"m{m}"
            cells = {f"c{i}": r.choice([None, "+", "max"]) for i in range(r.randint(1, 2))}
            more = lambda a: r.choice(["", "", "", " all", " group"]) if a == "read" else r.choice(["", " input"]) if a in ("set", "merge") else ""
            some = lambda allowed: [f"{a} {name}.{c}{more(a)}" for c in cells for a in [r.choice(allowed)] if r.random() < 0.7]
            steps = [step(f"{name}.s{i}", *(t for t in some(["read", "set", "merge", "update"]) if "merge" not in t or cells[t.split(".")[1].split()[0]]),
                          includes=[h for h in hosts if r.random() < 0.15]) for i in range(3)]
            if hosts and r.random() < 0.6:
                steps.append(on("guard", r.choice(hosts), *some(["read"]), module=name))
            if hosts and r.random() < 0.6:
                steps.append(on("reaction", r.choice(hosts), *some(["update", "set"]), module=name, includes=[f"{name}.s0"] if r.random() < 0.3 else []))
            hosts += [s["name"] for s in steps if "role" not in s]
            made.append(module(name, cells, *steps))
        p = program(*made)
        if not ballarch.broken(p):
            return p


def random_state(r, p):
    return {f"{k}[{i}]": r.randint(1, 9) for k in p.cells for i in KEYS if r.random() < 0.7}


def problems(lines, p=None):
    return Judge(p).read(map(json.dumps, lines)).problems


# ---- judge --------------------------------------------------------------------------------------------------------------

class JudgeCells(unittest.TestCase):
    def test_random_runs_are_accepted_and_one_wrong_value_is_not(self):
        r, wrong_in_refused = random.Random(1), 0
        for _ in range(150):
            p = random_program(r)
            m = Machine(p, cells=random_state(r, p))
            for _ in range(30):
                m.run(r.choice(p.runnable()), r.randrange(5))
                for s in filter(p.only_reads, p.runnable()):
                    m.peek(s, r.randrange(5), r.randrange(len(m.history)))
            judge = Judge(p).read(map(json.dumps, m.lines))
            self.assertEqual([], judge.problems)
            self.assertEqual(m.cells, {c: v[-1][1] for c, v in judge.past.items()})
            lines = copy.deepcopy(m.lines)
            sees = [(line, e) for line in lines if "step" in line for e in line["do"] if e[0] in ("see", "all")]
            if sees:
                line, entry = r.choice(sees)
                if entry[0] == "see":
                    entry[2] += 1
                elif entry[2] and r.random() < 0.5:
                    entry[2].popitem()
                else:
                    entry[2][entry[1] + ("new" if "[" in entry[1] else "[new")] = 1
                wrong_in_refused += "refused" in line
                self.assertEqual(["B4"], [t.split(": ")[1] for t in problems(lines, p)])
        self.assertGreater(wrong_in_refused, 10)

    def test_conformance_program(self):
        """Runs ledger.in, writes a trace, and compares the answers and the replay with the files."""
        files = HERE.parent / "conformance"
        rows = lambda name: [list(map(int, row.split())) for row in (files / name).read_text().splitlines()]
        p = ballarch.load(files / "ledger.json")
        start = {k: c["default"] for k, c in p.cells.items()}
        cells, lines, answers = {f"{k}[{i}]": v for k, v in start.items() for i in range(16)}, [{"start": {"defaults": start, "cells": {}}}], []
        for op, a, b, n in rows("ledger.in"):
            limit, have, give = f"bank.limit[{a}]", f"bank.balance[{a}]", [["+", f"bank.balance[{b}]", n], ["max", f"bank.most[{b}]", n]]
            see = [["see", limit, cells[limit]], ["see", have, cells[have]]]
            status = 0 if op else 1 if n > cells[limit] else 2 if n > cells[have] else 0
            do, reply = [(see if status else see + [["set", have, cells[have] - n]] + give, cells[have] - n), (give, 0), ([["set", limit, n]], 0),
                         (see[1:], cells[have]), ([["set", have, n]], 0)][op]
            answers.append([status, 0 if status else reply])
            lines += [{"step": list(p.steps)[op], "do": do, **({"refused": status} if status else {"reply": reply})}, {"commit": len(lines)}]
            for what, cell, v in [] if status else do:
                cells[cell] = {"see": v, "set": v, "+": cells[cell] + v, "max": max(cells[cell], v)}[what]
        self.assertEqual(rows("ledger.out"), answers)
        self.assertEqual(rows("ledger.end"), [list(cells.values())])
        self.assertEqual([], problems(lines + [{"cells": cells}], p))
        cells["bank.most[3]"] += 1                                      # no step sees this kind
        self.assertIn("the machine ends with bank.most[3] =", problems(lines + [{"cells": cells}], p)[0])
        del cells["bank.most[3]"]
        self.assertIn("the machine ends with bank.most[3] = 0", problems(lines + [{"cells": cells}], p)[0])
        lost = next(i for i, line in enumerate(lines) if "reply" in line)
        self.assertTrue(problems(lines[:lost] + lines[lost + 1:], p))

    def test_other_values(self):
        """The judge cannot compute every operator, so the next step that sees the cell tells the value."""
        start = {"start": {"defaults": {"a.tags": "[]", "a.n": 0}, "cells": {}}}
        merge = {"step": "a.tag", "do": [["union", "a.tags[1]", "[x]"]], "reply": True}
        see = lambda v: {"step": "a.see", "do": [["see", "a.tags[1]", v], ["set", "a.n[1]", 1]], "reply": True}
        self.assertEqual([], problems([start, merge, see("[x]"), see("[x]")]))
        self.assertTrue(problems([start, merge, see("[x]"), see("[y]")]))
        self.assertEqual([], problems([start, merge, merge, see("[x,x]"), see("[x,x]")]))           # also after two merges
        self.assertTrue(problems([start, merge, merge, see("[x,x]"), see("[y]")]))
        self.assertEqual([], problems([start, {**merge, "do": [["xor", "a.n[1]", 5]]}, {"cells": {"a.n[1]": 5, "a.tags[1]": "[]"}}]))
        text = [start, {**merge, "do": [["+", "a.tags[1]", "x"]]}, see("[]"), see("[]")]            # `+` is not computed for text
        self.assertEqual([], problems(text))
        every = lambda v: {"step": "a.all", "do": [["all", "a.n", v]], "reply": 1}
        self.assertEqual([], problems([start, merge, see("[x]"), every({"a.n[1]": 1})]))
        self.assertTrue(problems([start, merge, see("[x]"), every({})]))
        self.assertTrue(problems([start, merge, see("[x]"), every({"a.n[1]": 1, "a.n[2]": 1})]))

    def test_rejects(self):
        r = random.Random(5)
        p = program(module("a", {"n": "+", "top": "max", "x": None}, step("a.add", "merge a.n"), step("a.see", "read a.n"), step("a.put", "set a.x"), step("a.both", "update a.n"),
                           step("a.some", "read a.n group"), step("a.every", "read a.n all")))
        start = {"start": {"defaults": {"a.n": 0, "a.top": 0, "a.x": 0}, "cells": {}}}
        line = lambda name, *do, **more: {"step": name, "do": list(do), "reply": 1, **more}
        self.assertEqual([], problems([start, line("a.both", ["see", "a.n[1]", 0], ["set", "a.n[1]", 1], ["+", "a.n[1]", 2], ["see", "a.n[1]", 3])], p))
        for entry in ["see", "a.n[x/1]", 0], ["all", "a.n[x/", {}]:                                 # who may see more may see less
            self.assertEqual([], problems([start, line("a.some", entry), line("a.every", entry), line("a.every", ["all", "a.n", {}])], p))
        for text, bad in {
            "a.add did not declare `see` for a.n[1]": line("a.add", ["see", "a.n[1]", 0]),
            "a.add did not declare `set` for a.n[1]": line("a.add", ["set", "a.n[1]", 0]),
            "a.add did not declare `max` for a.n[1]": line("a.add", ["max", "a.n[1]", 1]),
            "a.see did not declare `all` for a.n": line("a.see", ["all", "a.n", {}]),
            "a.see did not declare `all` for a.n[x/": line("a.see", ["all", "a.n[x/", {}]),
            "a.some did not declare `all` for a.n": line("a.some", ["all", "a.n", {}]),
            "a.see did not declare `+` for a.n[1]": line("a.see", ["+", "a.n[1]", 1]),
            "a.put did not declare `set` for a.n[1]": line("a.put", ["set", "a.n[1]", 1]),
            "a.put did not declare `later` for 7": line("a.put", ["later", 7]),
            "the manifest has no step a.new": line("a.new", ["see", "a.n[1]", 0]),
            "a.add ran on a snapshot": line("a.add", ["+", "a.n[1]", 1], at=0),
            "a.see ran on commit 3": line("a.see", ["see", "a.n[1]", 0], at=3),
        }.items():
            self.assertEqual([True], [text in found for found in problems([start, bad], p)], text)
        self.assertRaisesRegex(ballarch.BadInput, "line 2 .* there is no such line", problems, [start, {"what": 1}])
        self.assertRaisesRegex(ballarch.BadInput, "line 1 .* begins with a start line", problems, [line("a.add")])
        self.assertIn("commit 1 follows commit 1", problems([start, {"commit": 1}, {"commit": 1}])[0])
        some = [start, line("a.put", *(["set", f"a.n[{c}]", 1] for c in ("x/1", "xx/1"))), line("a.see", ["all", "a.n[x/", {"a.n[x/1]": 1}])]
        self.assertEqual([], problems(some))
        self.assertIn("a.see saw a.n[xx/1] = 0, but the steps before it leave 1", problems(some + [line("a.see", ["all", "a.n", {"a.n[x/1]": 1}])])[0])
        for lines in [], [start, line("a.see", ["see", "b.n[1]", 0])], [start, {"step": "a.add", "do": []}]:
            self.assertRaises(ballarch.BadInput, problems, lines)


def call(id, port, to=None, key=None):
    return ["call", id, {**{k: port[k] for k in ("port", "access", "repeats")}, "to": to, "key": key}]


def place(*calls):
    return {"step": "orders.place", "do": [["set", "orders.state[1]", "open"], *calls], "reply": 1}


def ended(id, outcome, then="orders.paid", **more):
    return [{"end": id, "outcome": outcome}, {"step": then, "do": [["set", "orders.state[1]", outcome]], "reply": 1, **more}]


START = {"start": {"defaults": {"stock.left": 0, "orders.state": 0, "points.points": 0, "points.best": 0}, "cells": {}}, "time": 0}
SENT = lambda *ids, ms=0: [{"send": id, "attempt": 1, "time": ms} for id in ids]
HIT, NO = lambda id: {"effect": id}, lambda id: {"not": id}
C = lambda n, ms=0: {"commit": n, "time": ms}


def restart(state, calls=(), ms=0):
    cells = {"orders.state[1]": state} if state else {}
    return {"start": {**START["start"], "cells": cells, "calls": list(calls)}, "time": ms}


class JudgeCalls(unittest.TestCase):
    pay, mail, lamp = call(1, PAY, key="k"), call(1, MAIL), call(1, LAMP, to="x")

    def accept(self, *lines):
        self.assertEqual([], problems([START, *lines], SHOP))
        self.assertEqual([], problems([START, *lines]))

    def reject(self, rule, *lines, manifest=False):
        found = problems([START, *lines], SHOP)
        self.assertEqual({rule}, {t.split(": ")[1] for t in found}, found)
        self.assertEqual(bool(problems([START, *lines])), not manifest)

    def test_one_outcome(self):
        self.accept(place(self.mail), C(1), *SENT(1), HIT(1), *ended(1, "Done"), C(2))
        self.accept(place(self.mail), C(1), *SENT(1), *ended(1, "NotDone"), C(2))
        self.accept(place(self.mail), C(1), *SENT(1), *ended(1, "Unknown"), C(2), HIT(1))
        self.accept(place(["later", 1]), C(1), *ended(1, "Time", "orders.late"), C(2))
        self.accept(place(self.mail), C(1), *SENT(1), {"step": "stock.count", "at": 1, "do": [], "reply": 0}, *ended(1, "Unknown"))
        self.reject("B6", place(self.mail), *SENT(1), C(1))                                        # left before the commit
        self.reject("B6", {"step": "orders.place", "do": [self.mail], "refused": 1}, C(1), *SENT(1))
        self.reject("B6", place(self.mail), C(1), place(self.mail))                                # one number for two calls
        self.reject("B6", place(self.mail), C(1), *SENT(1), *ended(1, "Unknown"), C(2), *ended(1, "Unknown"))
        self.reject("B6", place(self.mail), C(1), *SENT(1), {"end": 1, "outcome": "Unknown"}, C(2))   # nobody received it
        self.reject("B6", place(self.mail), C(1), *SENT(1), *ended(1, "Timeout"))
        self.reject("B6", place(self.mail), C(1), *SENT(1), *ended(1, "Unknown", "orders.late"), manifest=True)
        self.reject("B6", place(self.mail), C(1), HIT(1))
        self.assertEqual(["line 2: B6: call 1 was sent, and no accepted step made it"], problems([START, *SENT(1)]))
        self.reject("B2", {"step": "orders.late", "do": [self.mail], "reply": 1}, C(1), manifest=True)
        self.reject("B2", place(call(1, {**MAIL, "port": "fax"})), C(1), *SENT(1), manifest=True)
        self.reject("B2", place(call(1, {**MAIL, "repeats": True})), C(1), *SENT(1), manifest=True)

    def test_outcomes_are_true(self):
        other = [place(call(2, MAIL)), C(1), *SENT(2), HIT(2), *ended(2, "Done"), C(2)]             # this target counts
        self.reject("law 6", *other, place(self.mail), C(3), *SENT(1), *ended(1, "Done"), C(4))
        self.reject("law 6", place(self.mail), C(1), *SENT(1), HIT(1), *ended(1, "NotDone"), C(2))
        self.reject("law 6", place(self.mail), C(1), *SENT(1), *ended(1, "NotDone"), C(2), HIT(1))
        self.reject("law 6", place(self.mail), C(1), *ended(1, "Done"), C(2))
        self.assertIn("mail", Judge().read(map(json.dumps, [START, place(self.mail), C(1), *SENT(1), *ended(1, "Done")])).notes[0])

    def test_repeats(self):
        twice = [place(self.mail), C(1), *SENT(1)]
        self.accept(*twice, NO(1), *SENT(1), HIT(1), *ended(1, "Done"), C(2))
        self.accept(*twice, NO(1), *SENT(1), NO(1), *SENT(1))
        self.reject("B5", *twice, *SENT(1), HIT(1), *ended(1, "Done"), C(2))
        self.reject("B5", *twice, NO(1), *SENT(1), *SENT(1))
        self.reject("B5", *twice, HIT(1), HIT(1))
        self.accept(place(self.pay), C(1), *SENT(1, 1), HIT(1), *ended(1, "Done"), C(2))
        self.reject("B5", place(self.pay), C(1), *SENT(1), HIT(1), HIT(1))
        self.accept(place(self.lamp), C(1), *SENT(1, 1), HIT(1), HIT(1), *ended(1, "Done"), C(2))
        self.reject("B5", place(call(1, MAIL, key="k")), C(1), *SENT(1, 1), manifest=True)           # this port keeps no keys
        for access, repeats, allowed in ("read", False, True), ("merge", True, True), ("merge", False, False), ("update", True, False):     # 4.2
            twice = [START, place(call(1, {**MAIL, "access": access, "repeats": repeats})), C(1), *SENT(1, 1)]
            self.assertEqual(allowed, not problems(twice), access)

    def test_key_for(self):
        """The port `pay` has `keyFor` 1000 and `linger` 100. A call of commit time 50 may be sent again until 950."""
        asked = [place(self.pay), C(1, 50), *SENT(1, ms=60)]
        self.accept(*asked, *SENT(1, ms=950))
        self.reject("B5", *asked, *SENT(1, ms=951), manifest=True)
        self.accept(place(self.pay), C(1, 50), *SENT(1, ms=2000))                                  # the first attempt needs no key
        self.accept(*asked, NO(1), *SENT(1, ms=2000))
        self.accept(*asked, *SENT(1, ms=70), NO(1), *SENT(1, ms=950))
        self.reject("B5", *asked, *SENT(1, ms=70), NO(1), *SENT(1, ms=2000), manifest=True)        # `not` says nothing about the first attempt
        self.accept(*asked, *SENT(1, ms=70), NO(1), NO(1), *SENT(1, ms=2000))
        self.accept(*asked, restart("open", [1], 80), *SENT(1, ms=90))
        self.reject("B5", *asked, restart("open", [1], 59), *SENT(1, ms=60))                       # the clock had stopped
        self.reject("B5", place(self.pay), restart("open", [1]), restart("open", [1], 9), restart("open", [1], 8), *SENT(1, 1, ms=8))
        self.reject("B5", *asked, restart("open", [1], 3), restart("open", [1], 8), *SENT(1, ms=9))                      # and stays unknown
        self.accept(*asked, NO(1), restart("open", [1], 3), *SENT(1, ms=4), NO(1), *SENT(1, ms=5))
        self.accept(*asked, restart("open", [1], 3), *ended(1, "Unknown"), C(1, 4), place(call(2, PAY, key="k2")), C(2, 5), *SENT(2, ms=6), *SENT(2, ms=905))

    def test_a_refusal_covers_all_attempts(self):
        no = lambda *lines: [*lines, *ended(1, "NotDone"), C(2, 990)]
        lamp, pay = [place(self.lamp), C(1)], [place(self.pay), C(1), *SENT(1, ms=10)]
        self.accept(*no(*lamp))
        self.accept(*no(*lamp, *SENT(1)))
        self.accept(*no(*lamp, *SENT(1, 1), NO(1)))
        self.reject("section 7", *no(*lamp, *SENT(1, 1)), manifest=True)
        self.reject("section 7", *no(*lamp, *SENT(1, 1, 1), NO(1)), manifest=True)
        self.accept(*no(*pay, *SENT(1, ms=900)))
        self.reject("section 7", *no(*lamp, *SENT(1), restart("open", [1]), *SENT(1)), manifest=True)
        self.reject("section 7", *no(place(self.pay), C(1), *SENT(1, 1, ms=10), restart("open", [1], 3)), manifest=True)       # which attempt was it?
        for more, wrong in ({}, 1), ({"lookup": True}, 0), ({"access": "read"}, 0):
            shop = program(module("a", {}, step("a.ask", calls=[{**LAMP, **more, "then": "a.end"}]), step("a.end")))
            lines = [{"step": "a.ask", "do": [call(1, {**LAMP, **more})], "reply": 1}, C(1), *SENT(1, 1), {"end": 1, "outcome": "NotDone"}, {"step": "a.end", "do": [], "reply": 1}]
            self.assertEqual(wrong, len(problems([{"start": {"defaults": {}, "cells": {}}, "time": 0}, *lines], shop)))

    def test_two_calls_with_one_key_are_one_effect(self):
        two = [place(self.pay), place(call(2, PAY, key="k")), C(1), *SENT(1, 2), HIT(1)]
        self.accept(*two, *ended(1, "Done"), *ended(2, "Done"), C(2))
        self.reject("law 6", *two, *ended(1, "Done"), *ended(2, "NotDone"), C(2))
        self.reject("B5", *two, HIT(2), *ended(1, "Done"), *ended(2, "Done"), C(2))

    def test_one_open_call_for_each_target(self):
        two = [place(call(1, LAMP, to="x"), call(2, LAMP, to="x"), call(3, LAMP, to="y")), C(1)]
        self.accept(*two, *SENT(3, 1), *ended(1, "Unknown"), C(2), *SENT(2, ms=50))
        self.reject("section 7", *two, *SENT(2))                                                   # the later one first
        self.reject("section 7", *two, *SENT(1, 2))                                                # both at once
        self.reject("section 7", *two, *SENT(1), *ended(1, "Unknown"), *SENT(2))                   # its outcome is not final
        again = lambda id: place(call(id, LAMP, to="x"))
        self.accept(again(1), C(1), again(2), *SENT(1), *ended(1, "Done"), C(2), *SENT(2))         # made while the first one is open
        self.reject("section 7", again(1), again(3), C(1), again(2), *SENT(1), *ended(1, "Done"), C(2), *SENT(2))
        self.reject("B6", *two, *SENT(1), *ended(1, "Done"), C(2), *SENT(2), *ended(2, "Done"), C(3), *SENT(1))
        self.reject("B6", place(self.lamp, self.lamp), C(1))                                       # one id for two calls
        self.reject("B6", *two, *SENT(1), *ended(1, "Done"), C(2), *SENT(1), *SENT(2))             # and nothing about their order
        self.accept(again(1), restart(None), again(2), C(1), *SENT(2), {"cells": {"orders.state[1]": "open"}})             # call 1 was never committed
        self.accept(again(1), restart(None), place(call(1, LAMP, to="y")), C(1), again(2), C(2), *SENT(2))                # and its number is free
        self.reject("section 7", again(1), C(1), again(2), restart("open", [1, 2]), *SENT(2))

    def test_linger(self):
        """The port `lamp` has `linger` 50: for so long an attempt without an answer may still arrive."""
        again = lambda id, to="x": place(call(id, LAMP, to=to))
        two = [place(call(1, LAMP, to="x"), call(2, LAMP, to="x")), C(1)]
        silent = lambda ms, outcome="Unknown": [*SENT(1, ms=ms), *ended(1, outcome), C(3, ms)]
        self.accept(*two, *silent(100), *SENT(2, ms=150))
        self.reject("section 7", *two, *silent(100), *SENT(2, ms=149), manifest=True)
        self.reject("section 7", *two, *SENT(1), *silent(100), *SENT(2, ms=149), manifest=True)    # the last attempt counts
        self.reject("section 7", *two, *SENT(1), *silent(20, "Done"), *SENT(2, ms=49), manifest=True)         # it answers one of two
        self.accept(*two, *SENT(1), *silent(20, "Done"), *SENT(2, ms=50))
        self.reject("section 7", *two, *SENT(1, ms=100), *SENT(1, ms=110), NO(1), *ended(1, "Unknown"), C(3, 110), *SENT(2, ms=149), manifest=True)
        self.accept(*two, *SENT(1, ms=100), *SENT(1, ms=110), NO(1), *ended(1, "Done"), C(3, 110), *SENT(2, ms=110))
        self.accept(*two, *SENT(1, ms=100), NO(1), *ended(1, "Unknown"), C(3, 100), *SENT(2, ms=101))         # it was answered
        self.accept(*two, *silent(100, "Done"), *SENT(2, ms=101))
        self.accept(*two, *ended(1, "Unknown"), C(3), *SENT(2))                                    # never sent
        self.accept(*two, *SENT(1), *SENT(1, ms=10))                                               # nothing overtakes itself
        self.accept(again(1), C(1), again(2, "y"), C(2), *silent(100), *SENT(2, ms=100))           # another target
        late = [again(1), C(1), *SENT(1, ms=10), again(2), C(2, 20), *ended(1, "Unknown"), C(3, 20)]          # made after the silent attempt
        self.reject("section 7", *late, *SENT(2, ms=59), manifest=True)
        self.accept(*late, *SENT(2, ms=60))
        for ended_before in [*two, *silent(100)], [*two, *SENT(1, ms=100), restart("open", [1, 2], 7), *ended(1, "Unknown"), C(1, 7)]:
            self.reject("section 7", *ended_before, restart("Unknown", [2], 7), *SENT(2, ms=56), manifest=True)          # the clock had stopped
            self.accept(*ended_before, restart("Unknown", [2], 7), *SENT(2, ms=57))
        self.reject("section 7", *two, *silent(100), restart("Unknown", [2], 120), *SENT(2, ms=149), manifest=True)
        self.accept(*two, *silent(100), restart("Unknown", [2], 120), *SENT(2, ms=150))

    def test_effects_keep_the_order_of_the_calls(self):
        done = lambda *effects: [C(1), *SENT(1, 1), HIT(1), *ended(1, "Done"), C(2), *SENT(2, ms=50), *map(HIT, effects)]
        two = lambda port, a="x", b="x": place(call(1, port, to=a), call(2, port, to=b))
        self.accept(two(LAMP), *done(1, 1, 2, 2))
        self.reject("section 7", two(LAMP), *done(1, 2, 1))                                        # a late request overtook a newer one
        self.reject("section 7", two(LAMP), *done(1), restart("Done", [2], 60), HIT(2), HIT(1))
        self.accept(two(LAMP, "x", "y"), *done(1, 2, 1))
        self.assertEqual([], problems([START, two({**LAMP, "access": "merge"}), *done(1, 2, 1)]))  # any order gives the same total

    def test_the_clock(self):
        old = lambda *lines: [{k: v for k, v in line.items() if k != "time"} for line in lines]
        for port, c in ("lamp", self.lamp), ("pay", self.pay):
            for lines in old(START, place(c), C(1), *SENT(1, 1)), [START, place(c), *old(C(1)), *SENT(1)], [START, *old(START), place(c), C(1), *SENT(1)]:
                notes = Judge(SHOP).read(map(json.dumps, lines)).notes
                self.assertEqual([f"not checked: `keyFor` and `linger` of {port}, because a start, commit or send line has no `time`"], notes)
        self.assertEqual([], Judge(SHOP).read(map(json.dumps, old(START, place(self.mail), C(1), *SENT(1)))).notes)
        for line in C(2, 4), *SENT(1, ms=4):
            self.assertRaisesRegex(ballarch.BadInput, "line 4 .* the time goes back from 5", problems, [START, place(self.mail), C(1, 5), line])

    def test_a_failed_receiver_runs_again_with_the_same_outcome(self):
        failed = [place(self.mail), C(1), *SENT(1), {"end": 1, "outcome": "Unknown"}, {"step": "orders.paid", "do": [], "fault": "bug"}, C(2)]
        self.accept(*failed, *ended(1, "Unknown"), C(3))
        self.reject("B6", *failed, *ended(1, "NotDone"), C(3))
        self.reject("B8", *failed[:-2], {"step": "orders.paid", "do": [], "refused": "no"})

    def test_notes(self):
        notes = lambda *lines: Judge(SHOP).read(map(json.dumps, [START, *lines])).notes
        done = [place(self.mail), C(1), *SENT(1), *ended(1, "Done"), C(2)]
        self.assertEqual(["not checked: whether Done is true for mail, because its target writes no effect lines"], notes(*done))
        self.assertEqual([], notes(*done[:3], HIT(1), *done[3:]))
        self.assertEqual([], notes(place(call(1, {**MAIL, "access": "read"})), *done[1:]))         # a read has no effect

    def test_answers_to_keys(self):
        first = {**place(), "key": "ann 1"}
        again = {"step": "orders.place", "key": "ann 1", "do": [], "reply": 1}
        self.accept(first, C(1), again, {**again, "key": "ann 2"})
        self.reject("B5", first, C(1), {**again, "reply": 2})
        self.reject("B5", first, C(1), first)
        for wrong in {**first, "reply": 2}, {**again, "reply": 2}:                                  # one mistake is one problem
            self.assertEqual(1, len(problems([START, first, C(1), wrong, again])))
        failed = {"step": "orders.place", "key": "ann 1", "do": [], "fault": "bug"}                 # a fault is no answer
        self.accept(failed, C(1), first)
        self.reject("B5", first, C(1), failed)

    def test_dropped_answers(self):
        first, forget = {**place(), "key": "ann 1"}, {"forget": ["orders.place", "ann 1"]}
        again, other = {**first, "do": []}, {"step": "orders.late", "do": [["set", "orders.state[1]", "late"]], "reply": 1}
        self.accept(first, C(1), again, forget, C(2), first, C(3), again)
        self.reject("B5", first, C(1), {"forget": ["orders.place", "ann 2"]}, C(2), first)
        self.reject("B5", first, C(1), forget, C(2), first, C(3), first)
        for maybe in first, again:                                      # nobody can tell whether the crash came before the commit
            self.accept(first, C(1), forget, restart("open"), maybe)
        self.reject("B5", first, C(1), forget, other, restart("open"), first)                       # here one can: before,
        self.accept(first, C(1), forget, other, restart("late"), first)                             # and after

    def test_restart(self):
        run = [place(self.mail), C(1), *SENT(1), HIT(1), *ended(1, "Done")]
        self.accept(*run, restart("open", [1]), *ended(1, "Unknown"), C(1))                           # crashed before the write
        self.accept(*run, restart("Done", []))                                                       # crashed after it
        self.accept(*run, C(2), restart("Done", []))
        self.reject("B9", *run, restart("open", []))                                                 # half of a commit
        self.reject("B9", *run, C(2), restart("open", [1]))                                          # a commit is lost
        self.reject("B9", *run, restart(None, []))
        self.reject("B5", *run, restart("open", [1]), *SENT(1))                                      # may have been sent before
        self.reject("B6", *run, restart("Done", []), *ended(1, "Done"), C(1))
        lost = [*run[:-1], {"step": "orders.paid", "do": [], "fault": "bug"}, restart("open", [1])]     # was the outcome kept?
        self.accept(*lost, *ended(1, "Done"), C(1))
        self.accept(*lost, *ended(1, "Unknown"), C(1))
        self.accept(place(self.mail), restart(None))        # the call was never committed
        old = [restart("open", [7]), *SENT(7), NO(7), *SENT(7), HIT(7), *ended(7, "Done"), C(1), restart("Done", [])]
        judge = Judge(SHOP).read(map(json.dumps, old))
        self.assertEqual(([], ["not checked: the calls 7, which are older than the trace"]), (judge.problems, judge.notes))
        volatile = program({"name": "a", "cells": [{"name": "a.n", "default": 0, "durable": False}], "steps": [step("a.put", "set a.n")]})
        begin = {"start": {"defaults": {"a.n": 0}, "cells": {}, "calls": []}}
        put = {"step": "a.put", "do": [["set", "a.n[1]", 1]], "reply": 1}
        self.assertEqual([], problems([begin, put, C(1), begin], volatile))
        self.assertEqual(1, len(problems([begin, put, C(1), begin])))


class Shop:
    """A machine and the targets of its calls, on a pretended clock in milliseconds. It crashes now and then. `bug` is what it does wrong."""

    def __init__(self, r, bug=None):
        self.r, self.bug, self.ms, self.missed, self.stops, self.lines, self.under_way, self.settled = r, bug, 0, 0, 0, [], [], {}
        self.disk = self.before = {"cells": {"stock.left[1]": 9}, "calls": {}, "answers": {}, "next": 1}
        self.start()

    @property
    def clock(self):
        """The time of the machine. `ms` is that of the world."""
        return self.ms - self.missed

    def start(self):
        disk = self.before if self.bug == "a commit is lost" else self.disk
        last = next((line["time"] for line in reversed(self.lines) if "time" in line), 0)
        self.ms += self.r.choice([0, 30, 300])
        if last and self.r.random() < 0.4:
            self.missed, self.stops = self.ms - self.r.randrange(last), self.stops + 1
            for c in disk["calls"].values() if self.bug != "a stopped clock is trusted" else ():
                c["since"] = None
        self.now, self.history = copy.deepcopy(disk), [disk["cells"]]
        for c in self.now["calls"].values():                            # nobody knows whether it was sent, or just now
            c["silent"] = True
        self.quiet = dict.fromkeys("mxy", self.clock + 50) if self.bug != "a restart forgets what is on its way" else {}
        calls = [] if self.bug == "calls are lost" else list(disk["calls"])
        self.lines.append({"start": {**START["start"], "cells": disk["cells"], "calls": calls}, "time": self.clock})

    def commit(self):
        crash = self.r.choice(["before", "after"] + [None] * 30)
        if crash != "before":
            self.before, self.disk = self.disk, copy.deepcopy(self.now)
        if crash:
            return self.start()
        self.history.append(self.disk["cells"])
        self.lines.append({"commit": len(self.history) - 1, "time": self.clock})

    def turn(self):
        self.ms += self.r.choice([0, 3, 20, 60])
        self.arrive()
        act = self.r.choice(["place"] * 3 + ["count", "forget"] + ["send"] * 9)
        if act == "send":
            for id in sorted(self.now["calls"], reverse=self.bug == "a later call leaves first"):
                if self.send(id, self.now["calls"][id]):
                    return
        elif act == "place":
            for _ in range(self.r.randint(1, 3)):
                self.place(str(self.r.randrange(60)))
            if self.bug == "calls leave before the commit" and self.now["calls"]:
                self.send(*list(self.now["calls"].items())[-1])
            self.commit()
        elif act == "forget" and self.now["answers"]:
            key = self.r.choice(sorted(self.now["answers"]))
            del self.now["answers"][key]
            self.lines += [{"forget": ["orders.place", key]}] * (self.bug != "an answer is dropped in silence")
            self.commit()
        else:
            at = self.r.randrange(len(self.history))
            v = self.history[at - (self.bug == "a reader is late")]["stock.left[1]"]
            self.lines.append({"step": "stock.count", "at": at, "do": [["see", "stock.left[1]", v]], "reply": v})

    def place(self, key):
        cells, left = self.now["cells"], self.now["cells"]["stock.left[1]"]
        line = {"step": "orders.place", "key": key, "do": []}
        if key in self.now["answers"] and self.bug != "a key runs again":
            line.update(self.now["answers"][key], **({"reply": "again"} if self.bug == "a key gets another answer" else {}))
            return self.lines.append(line)
        line["do"].append(["see", "stock.left[1]", left])
        if left < 1:
            line["refused"] = "sold out"
            line["do"] += [["set", "stock.left[1]", 9]]                 # a refused step changes nothing
        else:
            line["do"] += [["set", "stock.left[1]", left - 1], ["set", f"orders.state[{key}]", "open"]]
            cells.update({"stock.left[1]": left - 1, f"orders.state[{key}]": "open"})
            for port, to in (PAY, None), (MAIL, "m"), (LAMP, "x"), (LAMP, "x"), (LAMP, "y"), (None, None):
                if self.r.random() < 0.5:
                    id = self.now["next"]                               # a crash frees the numbers that were not committed
                    self.now["next"] += 1
                    c = {"port": port, "to": to, "key": f"pay {key}" if port == PAY else None}
                    line["do"].append(call(id, **c) if port else ["later", id])
                    self.now["calls"][id] = {**c, "order": key, "since": self.clock, "silent": False, "outcome": None}
            line["reply"] = key
        self.now["answers"][key] = {k: line[k] for k in ("reply", "refused") if k in line}
        self.lines.append(line)

    def send(self, id, c):
        """One attempt, or the end of the call. False: the call has to wait."""
        port, ahead = c["port"], [i for i, x in self.now["calls"].items() if x["to"] == c["to"] and not x["outcome"]]
        if not port or c["outcome"]:
            return self.end(id, c["outcome"] or "Time")
        if c["to"] and (ahead[0] != id and self.bug != "a later call leaves first" or self.clock < self.quiet.get(c["to"], 0) and self.bug != "linger is ignored"):
            return False
        within = c["key"] and c["since"] is not None and self.clock + port["linger"] <= c["since"] + port["keyFor"]
        may = port["repeats"] or within or self.bug == "a call repeats" and port == MAIL
        if c["silent"] and not may and not (self.bug == "keyFor is ignored" and c["key"]):
            return self.end(id, "Unknown")
        self.lines.append({"send": id, "attempt": 1, "time": self.clock})
        if self.r.random() < 0.05:
            self.under_way.append((self.ms + 40, id, c))
            return self.start() or True
        before, c["silent"], what = c["silent"], True, self.r.choice(["Done", "answer lost", "request lost", "late", "busy", "NotDone"])
        what = self.settled.get(c["key"], what)
        self.under_way += [(self.ms + (40 if what == "late" else 0), id, c)] * (what in ("Done", "answer lost", "late"))
        self.arrive()
        self.ms += 5
        if what == "NotDone" and c["key"]:
            self.settled[c["key"]] = what                               # the target remembers what it refused
        if what == "busy":
            self.lines.append({"not": id})
            c["silent"] = before and self.bug != "a silent attempt is forgotten"
        elif what == "Done" or what == "NotDone" and (not before or c["key"] or self.bug == "a refusal covers every attempt"):
            return self.end(id, what)
        else:
            self.quiet[c["to"]] = self.clock + 45
            if self.bug == "silence is NotDone":
                return self.end(id, "NotDone")
        return True

    def arrive(self):
        """Requests reach their targets. A target does what one key asks for once."""
        for due in [x for x in self.under_way if x[0] <= self.ms]:
            self.under_way.remove(due)
            _, id, c = due
            if c["key"] not in self.settled or self.bug == "a target forgets keys":
                self.settled.update({c["key"]: "Done"} if c["key"] else {})
                self.lines.append({"effect": id})

    def end(self, id, outcome):
        c, points = self.now["calls"][id], self.now["cells"].get("points.points[1]", 0)
        self.lines.append({"end": id, "outcome": outcome})
        cell = f"orders.state[{c['order']}]"
        if outcome == "Time":
            self.lines.append({"step": "orders.late", "do": [["set", cell, "late"]], "reply": 1})
            self.now["cells"][cell] = "late"
        elif self.r.random() < 0.1:
            self.lines.append({"step": "orders.paid", "do": [["see", cell, self.now["cells"][cell]]], "fault": "bug"})
            c["outcome"] = outcome
            return self.commit() or True
        else:
            self.lines.append({"step": "orders.paid", "do": [["see", cell, self.now["cells"][cell]], ["set", cell, outcome], ["+", "points.points[1]", 1]], "reply": 1})
            self.now["cells"].update({cell: outcome, "points.points[1]": points + 1})
        if self.bug != "a call ends twice" or self.r.random() < 0.5:
            del self.now["calls"][id]
        return self.commit() or True


class JudgeMachine(unittest.TestCase):
    def test_a_right_machine_is_accepted_and_each_bug_is_found(self):
        seen = Counter()

        def run(seed, bug=None):
            shop = Shop(random.Random(seed), bug)
            for _ in range(150):
                shop.turn()
            seen["stops"] += shop.stops
            return shop.lines, Judge(SHOP).read(map(json.dumps, shop.lines + [{"cells": shop.now["cells"]}]))
        for seed in range(50):
            lines, judge = run(seed)
            self.assertEqual(([], []), (judge.problems, judge.notes), seed)
            seen.update(judge.seen)
            seen.update(line.get("outcome") or (sorted(line)[-1] if "step" in line else "") for line in lines)
            seen["same answer"] += sum("key" in line and not line["do"] for line in lines)
        self.assertGreater(min(seen.values()), 40, seen)
        for bug, rules in {
            "calls leave before the commit": {"B6"}, "a call repeats": {"B5"}, "keyFor is ignored": {"B5"}, "a target forgets keys": {"B5", "law 6"},
            "silence is NotDone": {"law 6"}, "a later call leaves first": {"section 7"}, "linger is ignored": {"section 7"}, "a call ends twice": {"B6", "B9"},
            "a key runs again": {"B5"}, "a key gets another answer": {"B5"}, "a commit is lost": {"B9", "B5"}, "calls are lost": {"B9"}, "a reader is late": {"B4"},
            "a stopped clock is trusted": {"B5"}, "a restart forgets what is on its way": {"section 7"}, "a silent attempt is forgotten": {"law 6", "section 7"},
            "a refusal covers every attempt": {"law 6", "section 7"}, "an answer is dropped in silence": {"B5"},
        }.items():
            found = [run(seed, bug)[1].problems for seed in range(20)]
            self.assertGreater(sum(map(bool, found)), 5, bug)
            self.assertEqual(rules, {p[0].split(": ")[1] for p in found if p}, bug)


# ---- manifests ----------------------------------------------------------------------------------------------------------

class Rules(unittest.TestCase):
    def test_accepts_the_shop_and_rejects_broken_rules(self):
        self.assertEqual([], ballarch.broken(SHOP))
        a = module("a", {"x": None, "n": "+"}, step("a.s", "set a.x"), step("a.ask", later=["a.s", "a.got"]), step("a.plain", "set a.x"), step("a.see", "read a.x"), step("a.got", "read a.x"))
        for text, others in {
            "modules name each other: b, c": [module("b", {}, step("b.s", includes=["c.s"]), step("b.t")), module("c", {}, step("c.s"), step("c.t", includes=["b.t"]))],
            "steps contain each other: b.s, b.t": [module("b", {}, step("b.s", includes=["b.t"]), step("b.t", includes=["b.s"]))],
            "b.s touches a.x": [module("b", {}, step("b.s", "read a.x"))],
            "b.s merges into b.x": [module("b", {"x": None}, step("b.s", "merge b.x"))],
            "may only read and refuse": [module("b", {"x": None}, on("guard", "a.ask", "set b.x", module="b"))],
            "a.s receives an outcome or a timer, so b.guard:a.s must not": [module("b", {"x": None}, on("guard", "a.s", "read b.x", module="b"))],
            "b.end receives an outcome or a timer, so b.guard:a.s must not": [module("b", {"x": None}, step("b.end", includes=["a.s"]), step("b.ask", later=["b.end"]), on("guard", "a.s", "read b.x", module="b"))],
            "b.reaction:a.ask is a reaction, so b.guard:a.plain must not": [module("b", {"x": None}, on("guard", "a.plain", "read b.x", module="b"), on("reaction", "a.ask", module="b", includes=["a.plain"]))],
            "may change cells and make calls only in steps of b": [module("b", {"x": None}, on("reaction", "a.ask", module="b", includes=["a.s"]))],
            "b.reaction:a.s is a reaction, so it may change cells and make calls only in steps of b": [module("b", {}, on("reaction", "a.s", module="b", includes=["a.ask"]))],
            "a.see only reads, so it may run without a commit, and b.reaction:a.see cannot react": [module("b", {"x": None}, on("reaction", "a.see", "set b.x", module="b"))],
            "b.go continues with a.got, which is not a step of b": [module("b", {}, step("b.go", later=["a.got"]))],
            "both touch b.x": [module("b", {"x": None}, on("reaction", "a.s", "set b.x", module="b"), {**on("reaction", "a.s", "set b.x", module="b"), "name": "b.r2"})],
            "both touch port mail": [module("b", {}, step("b.got"), *({**on("reaction", "a.s", module="b"), "name": f"b.r{i}", "calls": [{**MAIL, "access": "set", "then": "b.got"}]} for i in (1, 2)))],
        }.items():
            self.assertIn(True, [text in found for found in ballarch.broken(program(a, *others))], text)
        self.assertEqual([], ballarch.broken(program(a, module("b", {"x": None}, on("guard", "a.plain", "read b.x", module="b"), step("b.s", includes=["a.s"])))))
        b = module("b", {"n": "+"}, step("b.add", "merge b.n"), on("reaction", "a.s", module="b", includes=["b.add"]), on("reaction", "a.got", "merge b.n", module="b"))
        self.assertEqual([], ballarch.broken(program(a, b, module("c", {"x": None}, on("reaction", "b.add", "set c.x", module="c")))))       # the change of c is not one of b
        free = [on("reaction", "a.s", "merge b.n", module="b"), {**on("reaction", "a.s", "merge b.n", module="b"), "name": "b.r2"}]
        self.assertEqual([], ballarch.broken(program(a, module("b", {"n": "+"}, *free))))
        for bad in step("b.s", "read b.y"), step("b.s", includes=["b.t"]), step("b.s", later=["b.t"]):
            self.assertRaises(ballarch.BadInput, program, module("b", {"x": None}, bad))

    def test_circle(self):
        self.assertEqual(["b", "c", "e"], ballarch.circle({("a", "b"), ("b", "c"), ("c", "b"), ("c", "d"), ("d", "e"), ("e", "e")}))
        self.assertEqual([], ballarch.circle({("a", "b"), ("b", "c"), ("a", "c")}))

    def test_what_a_change_can_reach(self):
        """Runs a program twice, with other code in one module: a step out of reach must do the same."""
        r, same, other = random.Random(2), 0, 0
        for _ in range(300):
            p = random_program(r)
            for changed in p.modules:
                near = ballarch.reach(p, changed)
                old, new = Machine(p), Machine(p, changed)
                for _ in range(20):
                    s, x = r.choice(p.runnable()), r.randrange(5)
                    old.run(s, x), new.run(s, x)
                for s in p.steps:
                    if p.steps[s]["module"] != changed and s not in near:
                        self.assertEqual(old.log[s], new.log[s])
                        same += bool(old.log[s])
                    elif p.steps[s]["module"] != changed:
                        other += old.log[s] != new.log[s]
        self.assertGreater(min(same, other), 500)

    def test_reach_of_the_shop(self):
        self.assertEqual({}, ballarch.reach(SHOP, "points"))
        self.assertEqual("is guarded by limit.guard:orders.place", ballarch.reach(SHOP, "limit")["orders.place"])


class Waits(unittest.TestCase):
    def test_matrix(self):
        names = "read set merge update".split()
        rows = [[ballarch.relation(a, b) for b in names] for a in names]
        self.assertEqual([["free", "order", "order", "order"], ["wait", "order", "order", "wait"], ["wait", "order", "free", "wait"], ["wait", "order", "order", "wait"]], rows)

    def test_worst_first(self):
        table = ballarch.waits(SHOP)
        self.assertEqual([("stock.left", True), ("orders.state", True)], [(k, bool(serial)) for k, serial, _ in table[:2]])
        on = {k: on for k, _, on in table}
        self.assertEqual(["stock.take", "stock.put", "orders.place"], on["stock.left"]["orders.place"])      # through the included step
        self.assertEqual({}, on["points.points"])
        p = program(module("a", {"n": "+"}, step("a.add", "merge a.n"), step("a.see", "read a.n"), step("a.mail", "read a.n", calls=[{**MAIL, "then": "a.add"}])))
        self.assertEqual([("a.n", [], {"a.mail": ["a.add"]})], ballarch.waits(p))                   # who calls needs a commit, and no snapshot

    def test_steps_without_a_wait_decide_the_same_and_free_steps_swap(self):
        r, count = random.Random(3), [0, 0, 0]
        for _ in range(400):
            p = random_program(r)
            waits = {(b, a) for _, _, on in ballarch.waits(p) for b in on for a in on[b]}
            swap = lambda a, b: all(ballarch.relation(x, p.footprint(b).get(k, x)) == "free" for k, x in p.footprint(a).items() if k in p.footprint(b))
            busy = [s for s in p.runnable() if not p.only_reads(s)]
            for _ in range(40):
                a, b, x, y, cells = r.choice(busy), r.choice(busy), r.randrange(5), r.randrange(5), random_state(r, p)
                alone, after, swapped = Machine(p, None, cells), Machine(p, None, cells), Machine(p, None, cells)
                after.run(a, x)
                same = alone.run(b, y) == after.run(b, y)
                swapped.run(b, y), swapped.run(a, x)
                if (b, a) not in waits:
                    self.assertTrue(same)
                    count[0] += 1
                    if swap(a, b):
                        self.assertEqual(after.cells, swapped.cells)
                        count[1] += 1
                count[2] += not same
        self.assertGreater(min(count), 100)


class Repeat(unittest.TestCase):
    def test_random_programs(self):
        r, count = random.Random(4), {"now yes": 0, "late yes": 0, "late if": 0, "differs": 0, "sees": 0}
        for _ in range(600):
            p = random_program(r)
            for s in p.runnable():
                now, late, why = ballarch.repeatable(p, s)
                x, m = r.randrange(5), Machine(p, None, random_state(r, p))
                first = m.run(s, x)
                once = dict(m.cells)
                m.run(s, x)
                if now == "yes":
                    self.assertEqual(once, m.cells)
                    count["now yes"] += 1
                count["differs"] += once != m.cells
                m = Machine(p, None, once)
                harmless = {k: {"read", "merge"} if a == "merge" else {"read"} for k, a in p.footprint(s).items()}
                for other in r.choices(p.runnable(), k=5):              # what the condition of "if" allows in between
                    if late == "yes" or all(a in harmless.get(k, a) for k, a in p.footprint(other).items()):
                        m.run(other, r.randrange(5))
                before, sees = dict(m.cells), "whether it refuses" in why[0]
                m.run(s, x)
                if late in ("yes", "if") and not (sees and "refused" in first):     # else it refused because of what it saw
                    self.assertEqual(before, m.cells)
                    count["sees"] += sees
                    count["late " + late] += bool(p.footprint(s).keys() - {k for k, a in p.footprint(s).items() if a == "read"})
        self.assertGreater(min(count.values()), 20, count)

    def test_reasons(self):
        p = program(module("a", {"x": None, "n": "+", "top": "max"}, step("a.ask", later=["a.put"]), step("a.put", "set a.x"), step("a.top", "merge a.top"),
                           step("a.add", "merge a.n"), step("a.copy", "read a.n", "set a.x"), step("a.see", "read a.x"), step("a.two", "read a.x", "set a.x"), step("a.given", "read a.n", "set a.x input"), step("a.part", "read a.n", includes=["a.given"])))
        self.assertEqual({"a.ask": "no no", "a.put": "yes if", "a.top": "yes yes", "a.add": "no no", "a.copy": "yes no", "a.see": "yes yes", "a.two": "no no", "a.given": "yes if", "a.part": "yes no"},
                         {s: " ".join(ballarch.repeatable(p, s)[:2]) for s in p.steps})


class Cuts(unittest.TestCase):
    def test_shop(self):
        self.assertEqual([{frozenset(["stock", "orders"]), frozenset(["points"])}], list(map(set, ballarch.divisions(SHOP))))
        cut = lambda text: ballarch.objections(SHOP, [frozenset(x.split(",")) for x in text.split("/")])
        self.assertEqual([], cut("stock,orders,limit/points"))
        self.assertEqual([], cut("stock,orders/points,limit"))                                      # the guard holds no cells
        self.assertIn("orders.place needs orders, stock in one commit, through stock.take", cut("stock/orders,limit,points")[0])
        mail = module("mail", {}, step("mail.send", calls=[{**MAIL, "then": "mail.sent"}]), step("mail.sent"))      # a call is held like a cell
        p = program(module("a", {"n": "+"}, step("a.add", "merge a.n", includes=["mail.send"])), mail)
        self.assertEqual([{frozenset(["a", "mail"])}], list(map(set, ballarch.divisions(p))))
        p = program(module("a", {"x": None}, step("a.s", "set a.x"), on("reaction", "b.s", "set a.x", module="a")), module("b", {"x": None}, step("b.s", "set b.x"), on("reaction", "a.s", "set b.x", module="b")))
        self.assertIn("Reactions go both ways between {a} {b}", ballarch.objections(p, [frozenset("a"), frozenset("b")])[0])

    def test_a_port_that_two_parts_call(self):
        """It counts as one target, and so as a part joined to both."""
        asks = lambda m, port="mail": step(f"{m}.ask", f"set {m}.x", calls=[{**MAIL, "port": port, "then": f"{m}.got"}])
        a = module("a", {"x": None}, asks("a"), step("a.got", "set a.x"))
        b = lambda *steps: module("b", {"x": None}, asks("b"), step("b.got", "set b.x"), *steps)
        cut = lambda p: ballarch.objections(p, [frozenset("a"), frozenset("b")])
        reacts = on("reaction", "a.ask", "set b.x", module="b")
        self.assertEqual([], cut(program(a, b())))
        self.assertIn("Reactions and calls form a loop through {a} {b} {port mail}, so an effect", cut(program(a, b(reacts)))[0])
        self.assertEqual([{frozenset("ab")}], list(map(set, ballarch.divisions(program(a, b(reacts))))))
        p = program(a, module("b", {"x": None}, asks("b", "fax"), step("b.got", "set b.x"), reacts))
        self.assertEqual([], cut(p))
        for port, told in ({}, False), ({"access": "set"}, True), ({"access": "read"}, False):
            p = program(a, b())
            p.ports["mail"].update(port)
            with contextlib.redirect_stdout(io.StringIO()) as said:
                ballarch.show_cuts(p)
            self.assertEqual((True, told), ("one target that they share" in said.getvalue(), "declare it `update`" in said.getvalue()), port)

    def test_a_port_that_reads_what_another_changes(self):
        asks = lambda m, port: module(m, {"x": None}, step(f"{m}.ask", f"set {m}.x", calls=[{**MAIL, "port": port, "then": f"{m}.got"}]), step(f"{m}.got", f"set {m}.x"))
        for one, two, told in ("set", "read", True), ("read", "update", True), ("read", "read", False), ("set", "merge", False):
            p = program(asks("a", "mail"), asks("b", "fax"))
            p.ports["mail"]["access"], p.ports["fax"]["access"] = one, two
            with contextlib.redirect_stdout(io.StringIO()) as said:
                ballarch.show_cuts(p)
            self.assertEqual(told, "they are one target of {a} {b}, and this division may not be allowed" in said.getvalue(), (one, two))

    def test_an_outcome_without_cells_is_an_event(self):
        """A step that receives an outcome or a timer belongs to the part that asked, so a reaction to it is an arrow from there."""
        adds = lambda m, *hosts: module(m, {"n": "+"}, *(on("reaction", h, f"merge {m}.n", module=m) for h in hosts))
        for asks in {"calls": [{**MAIL, "then": "pay.done"}]}, {"later": ["pay.done"]}:
            pay = module("pay", {}, step("pay.go", **asks), step("pay.done"))
            p = program(pay, adds("a", "pay.done"), adds("b", "pay.done", "b0.follow"), module("b0", {"n": "+"}, on("reaction", "a.reaction:pay.done", "merge b0.n", module="b0") | {"name": "b0.follow"}))
            self.assertIn("Reactions and calls form a loop", ballarch.objections(p, [frozenset(x) for x in (["pay"], ["a"], ["b"], ["b0"])])[0])
            run = module("h", {}, step("h.run", includes=["pay.done"]))
            p = program(pay, run, adds("a", "pay.done"), adds("b", "a.reaction:pay.done", "h.run"))
            self.assertIn("Reactions and calls form a loop", ballarch.objections(p, [frozenset(x) for x in (["pay"], ["h"], ["a"], ["b"])])[0])
            p = program(pay, module("a", {"x": None}, step("a.end", "set a.x")), module("h", {}, step("h.run", later=["h.end"]), step("h.end", includes=["a.end"])))
            self.assertIn("h.end needs a, h in one commit", ballarch.objections(p, [frozenset(x) for x in (["pay"], ["h"], ["a"])])[0])

    def test_against_all_partitions(self):
        """Compares with the premise of law 7, written another way and tried on every partition."""
        def partitions(items):
            if not items:
                yield []
                return
            for rest in partitions(items[1:]):
                yield [[items[0]]] + rest
                yield from (rest[:i] + [[items[0]] + rest[i]] + rest[i + 1:] for i in range(len(rest)))

        r, loops = random.Random(6), 0
        for _ in range(120):
            names, made, arrows, ties = [f"m{i}" for i in range(6)], [], set(), []
            for i, name in enumerate(names):
                called = [port for port in ("p", "q") if r.random() < 0.15]
                steps = [step(f"{name}.s", f"set {name}.x", calls=[{**MAIL, "port": port, "then": f"{name}.t"} for port in called]), step(f"{name}.t", *[f"set {name}.x"] * (not called or r.random() < 0.5))]
                arrows |= {(name, port) for port in called}
                for other in names[:i]:
                    if r.random() < 0.3:
                        steps.append(on("reaction", f"{other}.{r.choice('st')}", f"set {name}.x", module=name))
                        arrows.add((other, name))
                    elif r.random() < 0.1:
                        ties.append({other, name})
                        steps[1].setdefault("includes", []).append(f"{other}.t") if r.random() < 0.5 else steps.append(on("guard", f"{other}.t", f"read {name}.x", module=name))
                made.append(module(name, {"x": None}, *steps))
            p, good = program(*made), []
            for parts in partitions(names):
                where = {m: i for i, part in enumerate([*parts, "p", "q"]) for m in part}
                across = {(where[a], where[b]) for a, b in arrows if where[a] != where[b]}
                pairs, colors = {tuple(sorted(x)) for x in across}, list(range(len(parts) + 2))
                for a, b in pairs:
                    colors = [colors[a] if c == colors[b] else c for c in colors]
                fine = all(len({where[m] for m in t}) == 1 for t in ties) and len(pairs) == len(across) == len(parts) + 2 - len(set(colors))
                self.assertEqual(fine, not ballarch.objections(p, [frozenset(x) for x in parts]), parts)
                good += [frozenset(map(frozenset, parts))] * fine
            most = max(map(len, good))
            self.assertEqual({d for d in good if len(d) == most}, set(ballarch.divisions(p)))
            loops += len(ballarch.divisions(p)) > 1
        self.assertGreater(loops, 10)


class Diff(unittest.TestCase):
    def test_breaks(self):
        self.assertEqual(([], []), ballarch.compare(SHOP, SHOP))
        old = {"modules": copy.deepcopy([STOCK, ORDERS, POINTS, LIMIT])}
        old["modules"][1]["steps"][1]["input"], old["modules"][0]["steps"][2]["reply"] = "Paid", "Int"

        def change(edit):
            new = copy.deepcopy(old)
            edit(*new["modules"])
            for m in new["modules"]:
                m["steps"] = [s for s in m["steps"] if s]
            return ballarch.compare(Program(old), Program(new))
        cell, steps, port = (lambda **v: lambda s, o, p, l: s["cells"][0].update(v)), (lambda i: lambda s, o, p, l: o["steps"][i]), (lambda **v: lambda s, o, p, l: o["steps"][0]["calls"][0].update(v))
        for text, edit in {
            "stock.left: value was None, is Long": cell(value="Long"), "stock.left: key was None, is Long": cell(key="Long"),
            "stock.left: default was 0, is 5": cell(default=5), "stock.left: durable was True, is False": cell(durable=False),
            "stock.left: merge was +, is max": cell(merge="max"),
            "points.points is gone, and its stored values": lambda s, o, p, l: (p["cells"].pop(0), p["steps"].pop(0)),
            "orders.late is gone, and open calls or timers of orders.place": lambda s, o, p, l: (o["steps"].pop(2), o["steps"][0].update(later=[])),
            "orders.late: guards was none, is limit.guard:orders.late": lambda s, o, p, l: (o["steps"][0].update(later=[]), l["steps"].append(on("guard", "orders.late", module="limit"))),
            "port pay: keyFor was 1000, is 10": port(keyFor=10), "port pay: access was update, is set": port(access="set"), "port pay: repeats was False, is True": port(repeats=True),
            "port pay: linger was 100, is 9": port(linger=9), "orders.paid: input was Paid, is Text": lambda s, o, p, l: o["steps"][1].update(input="Text"),
            "port pay is gone": lambda s, o, p, l: o["steps"][0]["calls"].pop(0),
        }.items():
            self.assertEqual([True], [text in found for found in change(edit)[0]], text)
        breaks, notes = change(lambda s, o, p, l: (s["cells"].append({"name": "stock.min"}), s["steps"].append(step("stock.check", "read stock.min")), p["steps"].pop(1),
                                                   s["steps"][1].update(touches=[{"cells": "stock.left", "access": "update"}]), s["steps"][2].update(reply="Long", input="Item"),
                                                   o["steps"][1].pop("input")))                     # types are optional, so one that is missing says nothing
        self.assertEqual(([], ["stock.put: footprint was merge stock.left, is update stock.left", "stock.count: reply was Int, is Long",
                               "points.best is gone; an answer that was kept for a key is not found under another name"]), (breaks, notes))


class CommandLine(unittest.TestCase):
    def run_tool(self, *arguments):
        with contextlib.redirect_stdout(io.StringIO()) as out, contextlib.redirect_stderr(out):
            try:
                return ballarch.main(list(map(str, arguments))), out.getvalue()
            except SystemExit as e:                                     # wrong arguments
                return e.code, out.getvalue()

    def test_exit_codes(self):
        with tempfile.TemporaryDirectory() as folder:
            path = lambda name, text: (pathlib.Path(folder, name).write_text(text), pathlib.Path(folder, name))[1]
            shop, less = path("shop", json.dumps({"modules": [STOCK, ORDERS, POINTS, LIMIT]})), path("less", json.dumps({"modules": [STOCK, ORDERS, LIMIT]}))
            bad = path("bad", json.dumps({"modules": [module("a", {}, step("a.s", includes=["a.s"]))]}))
            good, wrong = ([START, place(), C(1), {"step": "stock.count", "do": [["see", "stock.left[1]", v]], "reply": v}] for v in (0, 1))
            asked = [START, place(call(1, MAIL)), C(1)]
            good, wrong, open_call, ended_call = (path(n, "\n".join(map(json.dumps, x))) for n, x in (("good", good), ("wrong", wrong), ("open", asked), ("ended", [*asked, *SENT(1), *ended(1, "Done"), C(2)])))
            for code, *arguments in [
                (0, "judge", good), (0, "judge", good, "--manifest", shop), (1, "judge", wrong), (2, "judge", shop), (2, "judge", folder + "/none"),
                (2, "judge", good, "--manifest", less), (0, "judge", open_call), (0, "judge", ended_call),
                (0, "uses", shop), (0, "uses", shop, "--of", "stock"), (2, "uses", shop, "--of", "x"), (1, "uses", bad),
                (0, "waits", shop), (0, "repeat", shop), (0, "cuts", shop), (0, "cuts", shop, "--parts", "stock,orders,limit/points"), (1, "cuts", shop, "--parts", "stock/orders,limit,points"),
                (2, "cuts", shop, "--parts", "stock/orders"), (0, "diff", less, shop), (1, "diff", shop, less), (2, "diff", shop), (2, "waits", good), (2,),
            ]:
                self.assertEqual(code, self.run_tool(*arguments)[0], arguments)
            self.assertEqual("line 4: B4: stock.count saw stock.left[1] = 1, but the steps before it leave 0\n"
                             "not checked: footprints, `keyFor` and `linger`, because there is no --manifest\n"
                             "2 steps, 1 commits, 0 calls, 0 open, 0 restarts: rejected, problems: 1\n", self.run_tool("judge", wrong)[1])
            self.assertIn("1 calls, 1 open, 0 restarts: accepted", self.run_tool("judge", open_call)[1])
            many = lambda n: path("many", "\n".join(map(json.dumps, [START] + [{"step": "stock.count", "do": [["see", "stock.left[1]", 1]], "reply": 1}] * n)))
            self.assertIn("line 11: B4: stock.count saw stock.left[1] = 1, but the steps before it leave 0\nand 2 more; the first", self.run_tool("judge", many(12))[1])
            self.assertNotIn("more", self.run_tool("judge", many(10))[1])
            self.assertEqual("The Ball cannot be divided: {bank}\n", self.run_tool("cuts", HERE.parent / "conformance/ledger.json")[1])
            mail = path("mail", json.dumps({"modules": [module(m, {}, step(f"{m}.ask", calls=[{**MAIL, "then": f"{m}.got"}]), step(f"{m}.got")) for m in "ab"]}))
            self.assertEqual("allowed by law 7: {a} {b}\n  {a} {b} call port mail. A manifest does not name targets, so this counts as one target that they share\n", self.run_tool("cuts", mail)[1])
            self.assertEqual("look at: orders.paid: footprint was update orders.state, is update orders.state, merge points.points\n"
                             "Nothing that a manifest shows breaks B10.\n", self.run_tool("diff", less, shop)[1])
            self.assertIn("B8: steps contain each other: a.s\n", self.run_tool("uses", bad)[1])
            self.assertNotIn("hold.", self.run_tool("uses", bad)[1])
            self.assertIn("breaks B10: points.points is gone, and its stored values with it", self.run_tool("diff", shop, less)[1])

    def test_what_is_printed(self):
        log = module("log", {"lines": "+", "sent": None}, on("reaction", "orders.paid", "merge log.lines", module="log"), step("log.all", "read log.lines all"),
                     step("log.mail", "merge log.lines", "update log.sent", includes=["log.all"], later=["log.mailed"]), step("log.mailed"),
                     step("log.close", "read log.lines group", "set log.sent input"))
        with tempfile.TemporaryDirectory() as folder:
            path = pathlib.Path(folder, "shop")
            path.write_text(json.dumps({"modules": [STOCK, ORDERS, log, LIMIT]}))
            text = "".join(f"-- {c}\n{self.run_tool(*c.replace(' ', f' {path} ', 1).split())[1]}" for c in ("uses ", "uses --of limit", "waits ", "repeat ", "cuts ", "cuts --parts stock/orders,limit,log"))
        self.assertEqual(PRINTED.split("\n")[1:-1], [line.rstrip() for line in text.splitlines()])


PRINTED = """
-- uses
stock: named by orders; a change of its code can reach 9 of 9 steps of other modules
orders: named by limit, log; a change of its code can reach 8 of 9 steps of other modules
  names stock: orders.place includes stock.take
log: named by none; a change of its code can reach 0 of 7 steps of other modules
  names orders: reaction on orders.paid
limit: named by none; a change of its code can reach 10 of 11 steps of other modules
  names orders: guard on orders.place
B7 and B8 hold.
With --of MODULE: which steps a change of that module can reach, and why.
-- uses --of limit
limit: named by none; a change of its code can reach 10 of 11 steps of other modules
  names orders: guard on orders.place
  orders.place is guarded by limit.guard:orders.place
  stock.take gets its input from orders.place
  orders.paid gets its input from orders.place
  orders.late gets its input from orders.place
  stock.count sees stock.left, which stock.take changes
  log.reaction:orders.paid gets its input from orders.paid
  log.all sees log.lines, which log.reaction:orders.paid changes
  log.close sees log.lines, which log.reaction:orders.paid changes
  log.mail includes log.all
  log.mailed gets its input from log.mail
  out of reach: stock.put
B7 and B8 hold.
-- waits
stock.left: one step at a time per cell; seen and changed by stock.take, orders.place
  stock.take waits for stock.take, stock.put, orders.place
  orders.place waits for stock.take, stock.put, orders.place
log.lines: one step at a time per cell; seen and changed by log.mail
  log.mail waits for orders.paid, log.mail, whatever the key
  log.close waits for orders.paid, log.mail, whatever the key in one group
orders.state: one step at a time per cell; seen and changed by orders.paid
  orders.paid waits for orders.place, orders.paid, orders.late
log.sent: one step at a time per cell; seen and changed by log.mail
  log.mail waits for log.mail, log.close
These only read, so they may run on a snapshot and wait for nobody: stock.count, log.all, log.mailed
If one step at a time is too slow: use `merge` where no condition is checked, or divide the cell into shares (section 5).
-- repeat
Again with the same input, also the same time and new ids, and without a key. Now: directly after the first run. Late: after runs of others.
stock.take    now no   late no   it updates stock.left
stock.put     now no   late no   it merges into stock.left with +
stock.count   now yes  late yes  it changes nothing
orders.place  now no   late no   it calls lamp; it calls mail; it calls pay; it sets a timer for orders.late; it updates stock.left
orders.paid   now no   late no   it updates orders.state; it merges into log.lines with +
orders.late   now yes  late if   nothing else changed orders.state since
log.all       now yes  late yes  it changes nothing
log.mail      now no   late no   it sets a timer for log.mailed; it may merge and read one cell of log.lines; it updates log.sent
log.mailed    now yes  late yes  it changes nothing
log.close     now yes  late if   whether it refuses does not depend on log.lines; nothing else changed log.sent since
With a key every step may run again.
call to pay (update), if any attempt got no answer: send again only with a key, up to 0.9 s after the commit of the call, and not after a crash that stopped the clock
call to mail (update), if any attempt got no answer: do not send again
call to lamp (set), if any attempt got no answer: send again
-- cuts
orders, stock stay together: orders.place needs them in one commit
allowed by law 7: {log} {orders, stock}
  {orders, stock} sends to {log}, once and in order, for: log.reaction:orders.paid
  without cells and calls, so it goes where it is used: limit
-- cuts --parts stock/orders,limit,log
orders.place needs orders, stock in one commit, through stock.take. A cut here needs a call, and a step for its outcome
not allowed by law 7: {limit, log, orders} {stock}
"""


if __name__ == "__main__":
    unittest.main()
