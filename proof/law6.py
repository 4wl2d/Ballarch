#!/usr/bin/env python3
"""Law 6: every reachable state of the call protocol of section 7, for a small world.

One target and one or two calls to it, committed at time 0. The machine can crash between any two moves. The network can lose,
delay and reorder; it delivers an attempt only while `linger` lasts. The target applies a request, refuses it for good, or says
"not this time". It recognizes a key until `key_for`; after that it may or may not. Every "may" of section 7 is a choice.
Answers can come late, and after a restart nobody can tell which attempt they are for.
Usage: law6.py [large]
"""
import gc, sys
from typing import NamedTuple

SENT, SILENT, ANSWERED = "sent", "silent", "answered"      # what the machine knows about an attempt
DONE, NOT_DONE, UNKNOWN = "Done", "NotDone", "Unknown"
OTHERS = 9                                                 # in the effects: somebody else changed the target
UNNAMED, UNHEARD = -1, -2                                  # attempts from before a restart; attempts whose answer nobody hears
ALL = "all"                                                # instead of the number of an attempt


class Port(NamedTuple):
    access: str                                            # read, set, max (a merge that may run again) or update
    key_for: int = 0
    linger: int = None                                     # None: for ever
    lookup: bool = False


class Call(NamedTuple):
    # durable
    marked: bool = False                                   # "about to send"
    kept: str = None                                       # the outcome, if the receiving step failed
    outcome: str = None                                    # the outcome, in one commit with the receiving step
    received: int = 0                                      # how often the receiving step has committed
    # lost in a crash
    tries: tuple = ()                                      # (what is known, when it was sent)
    known: str = None
    halted: bool = False                                   # the receiving step failed and waits for the next start
    # the world
    made: int = 0                                          # attempts so far
    requests: tuple = ()                                   # on the way: (attempt, when it was sent)
    answers: tuple = ()                                    # on the way back: (attempt, answer)
    memory: str = None                                     # the answer that the target keeps for the key
    fenced: bool = False                                   # the target has told lookup that the call will not happen


class State(NamedTuple):
    calls: tuple
    committed: bool = False
    now: int = 0
    behind: int = 0                                        # how much the clock of the machine has missed
    crashes: int = 0
    fails: int = 0
    effects: tuple = ()


class Scope(NamedTuple):
    attempts: tuple = (3,)                                 # for each call
    crashes: int = 2
    deadline: int = 2
    clock_stops: bool = False                              # in a crash


def moves(s, port, scope, flaw):
    """Every next state with the name of the move. A flaw is a wrong machine, or a premise that does not hold."""
    def put(i, c, **more):
        return s._replace(calls=s.calls[:i] + (c,) + s.calls[i + 1:], **more)

    def restarted(c, clock):
        """Every call that may have been sent counts as one attempt without an answer, sent just now or when the machine knows."""
        sent = c.marked or flaw == "no mark"
        if flaw == "a restart forgets the attempts of closed calls" and c.outcome: sent = False
        if flaw == "a restart forgets that a set may have been sent": sent = False
        if flaw == "after a restart an attempt counts from the first mark": clock = 0
        tries = ((SILENT, clock),) if sent else ()
        if flaw == "knows when it sent": tries = tuple((SILENT, at) for _, at in c.tries) or tries
        return c._replace(tries=tries, known=c.kept, halted=False, answers=(),
                          requests=tuple(sorted((min(a, UNNAMED), at) for a, at in c.requests)))

    if not s.committed: yield "commit", s._replace(committed=True)
    elif s.now - s.behind <= scope.deadline: yield "tick", s._replace(now=s.now + 1)
    if s.committed and (s.crashes < scope.crashes or any(c.halted for c in s.calls)):
        for lost in (0, 1) if scope.clock_stops else (0,):
            yield "crash", s._replace(crashes=min(s.crashes + 1, scope.crashes), now=s.now + lost, behind=s.behind + lost,
                                      calls=tuple(restarted(c, s.now - s.behind) for c in s.calls))
    if flaw == "the clock is set back while the machine runs" and not s.behind: yield "set back", s._replace(now=s.now + 1, behind=1)
    if flaw == "the clock jumps ahead" and not s.behind: yield "jump", s._replace(behind=-1)
    if flaw == "others set the target too" and s.committed and OTHERS not in s.effects:
        yield "others", s._replace(effects=s.effects + (OTHERS,))
    for i, c in enumerate(s.calls):
        yield from world(s, i, c, port, flaw, put)
        if flaw == "the cells do not survive a crash" and s.crashes: continue
        if not c.outcome and (s.committed or flaw == "send before the commit"):
            yield from machine(s, i, c, port, scope, flaw, put)


def world(s, i, c, port, flaw, put):
    for r in sorted(set(c.requests)):
        attempt, at = r
        rest = list(c.requests)
        rest.remove(r)
        if flaw == "an attempt arrives twice" and attempt != UNHEARD: rest.append((UNHEARD, at))
        gone = c._replace(requests=tuple(sorted(rest)))

        def reply(answer, effect=(), **memory):
            listening = attempt != UNHEARD and not c.known and not c.outcome and (attempt, answer) not in c.answers
            if attempt == UNNAMED and answer == "not this time": listening = False      # it would change nothing
            answers = gone.answers + ((attempt, answer),) * listening
            return put(i, gone._replace(answers=answers, **memory), effects=s.effects + effect)

        yield "lose", put(i, gone)
        if port.linger is not None and s.now >= at + port.linger and flaw != "an attempt arrives after linger": continue
        yield "not this time", reply("not this time")
        if c.fenced:
            yield "refuse", reply("never")
            continue
        if flaw == "the target refuses before it looks at the key": yield "refuse", reply("never")
        if c.memory: yield "answer again", reply(c.memory)
        if not c.memory or s.now >= port.key_for:
            memory = lambda answer: answer if port.key_for else None
            yield f"effect {i}", reply("happened", () if port.access == "read" else (i,), memory=memory("happened"))
            yield "refuse", reply("never", memory=memory("never"))


def machine(s, i, c, port, scope, flaw, put):
    clock = s.now - s.behind
    repeatable = port.access != "update"
    if c.known:                                            # run the receiving step
        if flaw == "outcome and receiving step in two commits":
            if c.halted: yield "close", put(i, c._replace(outcome=c.known))
            else: yield "receive", put(i, c._replace(received=c.received + 1, halted=True))
        elif not c.halted:
            yield f"receive {c.known}", put(i, c._replace(outcome=c.known, received=c.received + 1, known=None, answers=()))
            if not s.fails: yield "receiving step fails", put(i, c._replace(kept=c.known, halted=True), fails=1)
        return

    def within_key(at):                                    # sent early enough to arrive while the target recognizes the key
        if s.behind and flaw not in ("keyFor by a clock that stopped", "the clock is set back while the machine runs"): return False
        end = port.key_for + (flaw == "keyFor counts from a later call with the same key")
        return at + (0 if flaw == "a key is used until keyFor ends" else port.linger or 0) <= end > at

    def finished(b):                                       # calls to one target leave one at a time
        kept = b.outcome or b.kept or flaw == "the next call leaves before the outcome is kept" and b.known
        over = all(clock >= at + (port.linger or 0) for what, at in b.tries if what != ANSWERED)
        return kept and (over or flaw == "the next call does not wait for linger") or flaw == "no order"

    learn = lambda a, what: tuple((what if a in (b, ALL) else was, at) for b, (was, at) in enumerate(c.tries))
    all_answered = lambda tries: all(what == ANSWERED for what, _ in tries)
    for a, answer in c.answers:
        rest = tuple(x for x in c.answers if x != (a, answer))
        if a == UNNAMED and flaw == "after a restart an answer counts for the last attempt": a = len(c.tries) - 1
        if answer == "happened" and flaw == "a late answer ends the wait": a = ALL
        others = [t for b, t in enumerate(c.tries) if b != a]
        heard = c._replace(tries=learn(a, ANSWERED), answers=rest)
        if answer == "happened": heard = heard._replace(known=DONE, answers=())
        if answer == "never":
            if all_answered(others) or all(within_key(at) for _, at in c.tries) or flaw == "a refusal covers only its attempt":
                heard = heard._replace(known=NOT_DONE, answers=())
            else: heard = heard._replace(tries=learn(a, SILENT))
        yield f"hear {answer}", put(i, heard)
    for a, (what, _) in enumerate(c.tries):
        if what == SENT:
            if flaw != "no timeout": yield "silence", put(i, c._replace(tries=learn(a, SILENT)))
            return
    harmless = all_answered(c.tries)                       # every answer so far was "not this time"
    may = harmless or repeatable or within_key(clock) or flaw == "send again anyway" \
        or flaw == "not this time allows another attempt after a silent one" and c.tries[-1][0] == ANSWERED
    if may and clock < scope.deadline and c.made < scope.attempts[i] and all(map(finished, s.calls[:i])):
        if not c.marked and flaw != "no mark": yield "mark", put(i, c._replace(marked=True))
        if c.marked or flaw in ("no mark", "mark after sending"):
            yield f"{'send' if harmless else 'repeat'} {i}", put(i, c._replace(
                tries=c.tries + ((SENT, clock),), made=c.made + 1, requests=tuple(sorted(c.requests + ((len(c.tries), s.now),)))))
    # The machine may stop at any time, so "no attempt is left" is always possible.
    safe = harmless or port.access == "read" or flaw == "silence counts as NotDone"
    yield "give up", put(i, c._replace(known=NOT_DONE if safe else UNKNOWN, answers=()))
    if port.lookup and not harmless:
        tries = learn(ALL, ANSWERED) if flaw == "an answer of lookup ends the wait" else c.tries
        if i in s.effects: yield "look up", put(i, c._replace(known=DONE, answers=(), tries=tries))
        else: yield "look up", put(i, c._replace(known=NOT_DONE, answers=(), fenced=flaw != "lookup says no too early"))


def violation(s, port):
    """What law 6 rules out. That a call ends is checked as: no reachable state is stuck."""
    if s.effects and not s.committed: return "an effect before the commit"
    mine = [i for i in s.effects if i != OTHERS]
    if mine != sorted(mine): return "an older call comes last"
    others = s.effects.index(OTHERS) if OTHERS in s.effects else 0
    if port.access == "set" and set(s.effects[:others]) & set(s.effects[others:]): return "a repeat undoes what others did"
    for i, c in enumerate(s.calls):
        count = s.effects.count(i)
        if c.received > 1: return "two outcomes"
        if c.outcome == DONE and not count and port.access != "read": return "Done without an effect"
        if c.outcome == NOT_DONE and count: return "NotDone with an effect"
        if count > 1 and port.access == "update": return "two effects"


def unproven(move, s):
    """The machine sends because no attempt can have had an effect, and that is not so."""
    kind, _, i = move.partition(" ")
    return "sent again without proof" if kind == "send" and (int(i) in s.effects or s.calls[int(i)].requests) else None


def explore(port, scope=Scope(), flaw=None):
    """Visit every reachable state. Returns their number, the outcomes, and the shortest run to a violation if there is one."""
    begin = State((Call(),) * len(scope.attempts))
    before, todo, outcomes = {begin: None}, [begin], set()
    for s in todo:
        bad = violation(s, port)
        outcomes |= {c.outcome for c in s.calls if c.outcome}
        if not bad:
            following = list(moves(s, port, scope, flaw))
            if not following and not all(c.outcome for c in s.calls): bad = "a call without an outcome"
            for move, after in following:
                bad = bad or not flaw and unproven(move, s)
                if after not in before:
                    before[after] = move, s
                    todo.append(after)
        if bad:
            run = []
            while before[s]:
                move, s = before[s]
                run.append(move)
            return len(todo), outcomes, bad + ": " + ", ".join(reversed(run))
    return len(todo), outcomes, None


UPDATE, MAX, SET = Port("update", lookup=True), Port("max"), Port("set", linger=1)
KEYED = Port("update", key_for=2, linger=2, lookup=True)
ONE, STOPS, TWO = Scope(), Scope(clock_stops=True), Scope(attempts=(2, 1), crashes=1, clock_stops=True)
CALM = Scope(attempts=(2, 1), crashes=0)
HOLDS = [
    ("read", Port("read"), Scope(attempts=(2,))), ("max", MAX, ONE), ("update", UPDATE, ONE),
    ("update with a key", KEYED._replace(linger=1), STOPS),
    ("update, by a machine with", UPDATE, ONE, "no mark"), ("two sets", SET, TWO),
    ("two sets, one attempt each, by a machine that", SET, TWO._replace(attempts=(1, 1)), "knows when it sent")]
LARGE = [
    ("two sets, 2 attempts each, 2 crashes", SET, Scope(attempts=(2, 2), clock_stops=True)),
    ("two sets with lookup", SET._replace(lookup=True), TWO), ("a set with a key", KEYED._replace(access="set", linger=1), STOPS),
    ("an update with a key, by a machine that", KEYED._replace(linger=1), STOPS, "knows when it sent"),
    ("two updates with lookup, 2 crashes", UPDATE._replace(linger=1), Scope(attempts=(2, 1), clock_stops=True)),
    ("two updates with keys, 2 crashes", Port("update", key_for=1, linger=1), Scope(attempts=(2, 1), clock_stops=True))]
FAILS = [                                                  # a wrong machine
    (UPDATE, ONE, "send before the commit"), (UPDATE, ONE, "send again anyway"), (UPDATE, ONE, "mark after sending"),
    (UPDATE, ONE, "silence counts as NotDone"), (UPDATE, ONE, "outcome and receiving step in two commits"),
    (UPDATE, ONE, "no timeout"), (MAX, ONE, "a refusal covers only its attempt"),
    (KEYED, ONE, "not this time allows another attempt after a silent one"),
    (KEYED, ONE, "a key is used until keyFor ends"), (KEYED, STOPS, "keyFor by a clock that stopped"),
    (MAX, ONE, "a restart forgets that a set may have been sent"),
    (MAX, ONE, "after a restart an answer counts for the last attempt"),
    (SET, CALM, "no order"), (SET, TWO, "the next call leaves before the outcome is kept"),
    (SET, CALM, "the next call does not wait for linger"), (SET, CALM, "a late answer ends the wait"),
    (SET._replace(lookup=True), CALM, "an answer of lookup ends the wait"),
    (SET, TWO, "a restart forgets the attempts of closed calls"),
    (SET, TWO, "after a restart an attempt counts from the first mark"),
    # a premise that does not hold
    (UPDATE, ONE, "the cells do not survive a crash"), (UPDATE, ONE, "an attempt arrives twice"),
    (SET, CALM, "an attempt arrives after linger"), (KEYED, ONE, "an attempt arrives after linger"),
    (KEYED, ONE, "the target refuses before it looks at the key"), (UPDATE, ONE, "lookup says no too early"),
    (SET, ONE, "others set the target too"), (SET, CALM, "the clock jumps ahead"),
    (KEYED, ONE, "the clock is set back while the machine runs"),
    (KEYED, ONE, "keyFor counts from a later call with the same key")]

if __name__ == "__main__":
    gc.disable()                                           # millions of states and no cycles
    good, large = True, "large" in sys.argv
    for name, *world_and_machine in LARGE if large else HOLDS:
        count, outcomes, bad = explore(*world_and_machine)
        if world_and_machine[2:]: name += " " + world_and_machine[2]
        good &= not bad
        result = bad or f"{count} states, " + ", ".join(sorted(outcomes))
        print(f"{'WRONG' if bad else 'ok   '} law6     checked: {name}: {result}", flush=True)
    for port, scope, flaw in [] if large else FAILS:
        *_, bad = explore(port, scope, flaw)
        good &= bool(bad)
        print(f"{'ok   ' if bad else 'WRONG'} law6     witness: {flaw}: {bad or 'no violation found'}", flush=True)
    raise SystemExit(not good)
