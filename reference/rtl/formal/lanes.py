#!/usr/bin/env python3
"""Proves with z3 that an edge of ballarch_ledger equals its steps run one after another, for 1 to 8 lanes at 32 bits.

LANE and `edge` have the names and expressions of rtl/ballarch_ledger.sv, transcribed by hand; SERIAL is one step
of conformance/ledger.py. For each number of lanes L there are two parts:

  plus, largest   For free words, the tree of the function `merged` equals adding its operands to the old value one by
           one, and adding the operand of a lane whose merge does not count, which is 0, changes nothing.
  others   For free registers, free steps and a free account x: the registers after an edge with L lanes = those after an
           edge with L - 1 lanes, then step L - 1 of the serial program if lane L - 1 is taken; its answer is the same;
           and it stalls only if an earlier lane changes what it sees. Here merges are applied one by one, which the
           first part allows. `add` and `max` stay undefined, because this part holds for any operator.

With no lane the registers stay. So an edge equals its steps in lane order, and a run equals the serial program.
The window that feeds the lanes is not part of the model. Then every mutant must be refuted.

Usage: lanes.py    (z3 must be on the PATH)
"""
import subprocess, sys

HEAD = """
(define-sort Word () (_ BitVec 32)) (define-sort Mask () (_ BitVec 16)) (define-sort Account () (_ BitVec 4))
(define-sort Op () (_ BitVec 3)) (define-fun PAY () Op #b000) (define-fun GIVE () Op #b001)
(define-fun LIMIT () Op #b010) (define-fun LOOK () Op #b011) (define-fun RESET () Op #b100)
(define-fun zero () Word #x00000000)"""

TREE = """
(define-fun plus ((x Word) (y Word)) Word (bvadd x y))
(define-fun largest ((x Word) (y Word)) Word (ite (bvugt x y) x y))
(define-fun node ((x Word) (y Word)) Word ({op} x y)) (declare-const old Word) (declare-const on Bool)"""

LANES = """
(define-fun bit ((on Bool) (i Account)) Mask (ite on (bvshl #x0001 (concat #x000 i)) #x0000))
(define-fun has ((m Mask) (i Account)) Bool (distinct (bvand m (bit true i)) #x0000))
(define-fun verdict ((op Op) (n Word) (limit Word) (balance Word)) (_ BitVec 2)
  (ite (bvugt op RESET) #b11 (ite (distinct op PAY) #b00 (ite (bvugt n limit) #b01 (ite (bvugt n balance) #b10 #b00)))))
(declare-fun add (Word Word) Word) (declare-fun max (Word Word) Word)
(define-fun lasts ((merges Bool) (replaced Bool)) Bool (and merges (not replaced)))
(declare-const balance_q (Array Account Word)) (declare-const limit_q (Array Account Word))
(declare-const most_q (Array Account Word)) (declare-const x Account) (declare-const take_ Bool)
(define-fun changed0 () Word zero)"""

LANE = """
(declare-const op{k} Op) (declare-const a{k} Account) (declare-const b{k} Account)
(declare-const n{k} Word) (declare-const present{k} Bool)
(define-fun updates{k} () Mask (bit (= op{k} PAY) a{k}))
(define-fun merges{k} () Mask (bit (or (= op{k} PAY) (= op{k} GIVE)) b{k}))
(define-fun limits{k} () Mask (bit (= op{k} LIMIT) a{k}))
(define-fun looks{k} () Mask (bit (= op{k} LOOK) a{k}))
(define-fun resets{k} () Mask (bit (= op{k} RESET) a{k}))
(define-fun sees{k} () Word (concat updates{k} (bvor updates{k} looks{k})))
(define-fun changes{k} () Word (concat limits{k} (bvor updates{k} merges{k} resets{k})))
(define-fun take{k} () Bool (and take{before} present{k} (= (bvand sees{k} changed{k}) zero)))
(define-fun changed{next} () Word (bvor changed{k} changes{k}))
(define-fun rest{k} () Word (bvsub (select balance_q a{k}) n{k}))
(define-fun put{k} () Word (ite (= op{k} RESET) n{k} rest{k}))
(define-fun status{k} () (_ BitVec 2) (verdict op{k} n{k} (select limit_q a{k}) (select balance_q a{k})))
(define-fun reply{k} () Word
  (ite (= op{k} LOOK) (select balance_q a{k}) (ite (and (= op{k} PAY) (= status{k} #b00)) rest{k} zero)))
(define-fun commit{k} () Bool (and take{k} (= status{k} #b00)))"""

SERIAL = """
(define-fun seen () Word (balance{k} a{k}))
(define-fun status () (_ BitVec 2) (verdict op{k} n{k} (limit{k} a{k}) seen))
(define-fun run () Bool (and take{k} (= status #b00)))
(define-fun reply () Word (ite (= op{k} LOOK) seen (ite (and (= op{k} PAY) (= status #b00)) (bvsub seen n{k}) zero)))
(define-fun paid () Word (ite (and run (= x a{k}) (= op{k} PAY)) (bvsub (balance{k} x) n{k})
                         (ite (and run (= x a{k}) (= op{k} RESET)) n{k} (balance{k} x))))
(define-fun credited () Bool (and run (or (= op{k} PAY) (= op{k} GIVE)) (= x b{k})))"""

GOALS = {
    "answer": "(=> take{k} (and (= status{k} status) (= reply{k} reply)))",
    "balance": "(= (balance{L} x) (ite credited (add paid n{k}) paid))",
    "limit": "(= (limit{L} x) (ite (and run (= op{k} LIMIT) (= x a{k})) n{k} (limit{k} x)))",
    "most": "(= (most{L} x) (ite credited (max (most{k} x) n{k}) (most{k} x)))",
    "stall": """(= take{k} (and take{before} present{k}
        (not (and (or (= op{k} PAY) (= op{k} LOOK)) (or false {balance_waits})))
        (not (and (= op{k} PAY) (or false {limit_waits})))))""",
}
BALANCE_WAIT = """(and (= op{j} PAY) (or (= a{j} a{k}) (= b{j} a{k}))) (and (= op{j} GIVE) (= b{j} a{k}))
          (and (= op{j} RESET) (= a{j} a{k})) """
LIMIT_WAIT = "(and (= op{j} LIMIT) (= a{j} a{k})) "

MUTANTS = {  # name: (goal that fails, lanes, text, replacement)
    "never waits": ("answer", 2, "(= (bvand sees{k} changed{k}) zero)", "true"),
    "misses an update": ("answer", 2, "(bvor updates{k} merges{k} ", "(bvor merges{k} "),
    "misses a merge": ("answer", 2, "(bvor updates{k} merges{k} ", "(bvor updates{k} "),
    "misses a limit": ("answer", 2, "(concat limits{k} ", "(concat #x0000 "),
    "misses a reset": ("answer", 2, " merges{k} resets{k})", " merges{k})"),
    "look does not wait": ("answer", 2, "(bvor updates{k} looks{k})", "updates{k}"),
    "look waits for a limit": ("stall", 2, "(concat updates{k} ", "(concat (bvor updates{k} looks{k}) "),
    "waits on any change": ("stall", 2, "(bvand sees{k} ", "(bvand (bvor sees{k} changes{k}) "),
    "passes a stall": ("stall", 3, "(and take{before} present{k} ", "(and take_ present{k} "),
    "refused steps commit": ("balance", 1, "(and take{k} (= status{k} #b00))", "take{k}"),
    "a merge outlives a set": ("balance", 2, "(and merges (not replaced))", "merges"),
    "limits the payee": ("limit", 1, "(= op{k} LIMIT) a{k}", "(= op{k} LIMIT) b{k}"),
    "credits the payer": ("most", 1, "(= op{k} GIVE)) b{k}", "(= op{k} GIVE)) a{k}"),
    "one merge per edge": ("plus", 2, "({op} x y)", "(ite (= y zero) x y)"),
}


def latest(old, lanes, mask, value):
    for i in range(lanes):
        old = f"(ite (and commit{i} (has {mask.format(i)} x)) {value}{i} {old})"
    return old


def merged(old, operands):
    node = [old] + [None] * (len(operands) - 1) + operands
    for i in reversed(range(len(operands))):
        node[i] = f"(node {node[2 * i]} {node[2 * i + 1]})"
    return node[0]


def one_by_one(op, old, operands):
    for merges, n in operands:
        old = f"(let ((old {old})) (ite {merges} ({op} old {n}) old))"
    return old


def tree(lanes, op, old, new):
    words = [f"n{i}" for i in range(lanes)]
    chain = one_by_one(op, "old", [("true", n) for n in words])
    text = TREE.replace(old, new).format(op=op) + "".join(f"\n(declare-const {n} Word)" for n in words)
    return text, f"(and (= {merged('old', words)} {chain}) (= (node old (ite on n0 zero)) (ite on ({op} old n0) old)))"


def edge(lanes, goal, old, new):
    text, k = LANES.replace(old, new), lanes - 1
    for i in range(lanes):
        text += LANE.replace(old, new).format(k=i, next=i + 1, before=i - 1 if i else "_")
    for n in (k, lanes):
        merges = [(f"(and commit{i} (has merges{i} x))", f"n{i}") for i in range(n)]
        sets = [f"(and commit{i} (has resets{i} x))" for i in range(n)]
        lasting = [(f"(lasts {on} (or false {' '.join(sets[i + 1:])}))", n) for i, (on, n) in enumerate(merges)]
        kept = latest("(select balance_q x)", n, "(bvor resets{0} updates{0})", "put")
        for name, value in (("balance", one_by_one("add", kept, lasting)),
                            ("most", one_by_one("max", "(select most_q x)", merges)),
                            ("limit", latest("(select limit_q x)", n, "limits{0}", "n"))):
            text += f"\n(define-fun {name}{n} ((x Account)) Word {value})"
    waits = {name: "".join(wait.format(j=j, k=k) for j in range(k))
             for name, wait in (("balance_waits", BALANCE_WAIT), ("limit_waits", LIMIT_WAIT))}
    return text + SERIAL.format(k=k), GOALS[goal].format(L=lanes, k=k, before=k - 1 if k else "_", **waits)


def z3(lanes, goal, old="", new=""):
    text, claim = edge(lanes, goal, old, new) if goal in GOALS else tree(lanes, goal, old, new)
    text = f"{HEAD}{text}\n(assert (not {claim}))\n(check-sat)\n"
    return subprocess.run(["z3", "-T:300", "-in"], input=text, capture_output=True, text=True).stdout.strip()


def main():
    failed = False
    for lanes in range(1, 9):
        results = {goal: z3(lanes, goal) for goal in ("plus", "largest", *GOALS)}
        failed |= set(results.values()) != {"unsat"}
        print(f"{lanes} lanes:", "proved" if set(results.values()) == {"unsat"} else results, flush=True)
    for name, (goal, lanes, old, new) in MUTANTS.items():
        result = z3(lanes, goal, old, new)
        failed |= result != "sat"
        print(f"mutant '{name}', {lanes} lanes, {goal}:", "refuted" if result == "sat" else result, flush=True)
    sys.exit(failed)


if __name__ == "__main__":
    main()
