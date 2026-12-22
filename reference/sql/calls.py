"""Carries out the calls in the outbox: section 7 of the specification. One thread at a time may deliver for a port."""
import json, sys
from collections import namedtuple
from machine import Refused

# Times are in ms. `send` and `lookup` get (request, key), and an exception counts as None. `repeats` matters only for `merge`.
# send answers ("Done", value), ("NotDone", value) for good, "later" if it did not happen this time, or None.
# lookup answers ("Done", value), ("NotDone", value) if it did not and will not happen, or None.
Port = namedtuple("Port", "name access send lookup key_for linger repeats", defaults=(None, 0, 0, False))
Call = namedtuple("Call", "id request key maybe may_send covers")      # maybe: an earlier attempt had no answer


def deliver(machine, port):
    """One attempt at one call that may leave. Returns the ms until the next one may leave, or None if no call is open."""
    call = machine.transact(lambda: begin(machine, port)).result()
    if not isinstance(call, Call): return call
    if call.may_send:
        answer = ask(port.send, call)
        if answer == "later": machine.transact(lambda: not_this_time(machine, call)).result()
        if answer in (None, "later") or answer[0] == "NotDone" and not call.covers: return 0
    elif not call.maybe or port.access == "read": answer = "NotDone", None
    else: answer = port.lookup and ask(port.lookup, call) or ("Unknown", None)
    finish(machine, call.id, answer)
    return 0


def ask(target, call):
    try: return target(json.loads(call.request), call.key)
    except Exception: return None


def begin(machine, port):
    """Records that an attempt may begin, before it begins. A call that is found with this record had an attempt without an answer."""
    db, now, waits = machine.db, machine.clock(), []
    first = db.execute("""SELECT min(id), target, request, key, maybe, made, until, attempts,
                                 (SELECT since FROM silence WHERE port = outbox.port AND target = outbox.target)
                          FROM outbox WHERE port = ? AND outcome IS NULL AND id <= ?
                          GROUP BY target, iif(target IS NULL, id, 0) ORDER BY min(id) + attempts, attempts""", (port.name, machine.last_call))
    # `first` has the first open call to each target. After each attempt a call moves one place back. `made` is None if the clock had stopped.
    for id, target, request, key, maybe, made, until, attempts, since in first:
        keyed = key is not None and made is not None and now + port.linger <= made + port.key_for  # so every attempt before was, too
        repeats = port.access in ("read", "set") or port.access == "merge" and port.repeats
        may_send = now < until and (not maybe or repeats or keyed)
        wait = 0 if since is None else since + port.linger - now
        if may_send and not maybe and wait > 0:
            waits.append(wait)
            continue
        if maybe and target is not None: db.execute("INSERT OR REPLACE INTO silence VALUES (?, ?, ?)", (port.name, target, now))
        if may_send:
            db.execute("UPDATE outbox SET maybe = 1, attempts = attempts + 1 WHERE id = ?", (id,))
            machine.log({"send": id, "attempt": attempts + 1, "time": now})
        return Call(id, request, key, maybe, may_send, not maybe or keyed)
    return min(waits, default=None)


def not_this_time(machine, call):
    """The attempt counts as never sent. An earlier one may still have an effect."""
    machine.db.execute("UPDATE outbox SET maybe = ? WHERE id = ?", (call.maybe, call.id))
    machine.log({"not": call.id})


def finish(machine, id, answer):
    """Runs the receiving step and closes the call in one commit. If the step fails or refuses, the commit keeps the outcome for `resume`."""
    def close():
        receiver, tag = machine.db.execute("SELECT receiver, tag FROM outbox WHERE id = ?", (id,)).fetchone()
        machine.log({"end": id, "outcome": answer[0]})
        result = machine.run(accepting(machine.steps[receiver]), (*json.loads(tag), *answer))
        fault = result if isinstance(result, Exception) else None
        if fault: machine.db.execute("UPDATE outbox SET outcome = ? WHERE id = ?", (json.dumps(answer), id))
        else: machine.db.execute("DELETE FROM outbox WHERE id = ?", (id,))
        return fault and repr(fault)
    fault = machine.transact(close).result()
    if fault: print(f"call {id}: the receiving step failed and will run again at the next start: {fault}", file=sys.stderr)


def accepting(step):
    """What an outcome reports has happened, so a refusal is a fault."""
    def decide(run, *input):
        try: return step.decide(run, *input)
        except Refused as refusal: raise ValueError(f"it refused an outcome: {refusal}")
    return step._replace(decide=decide)


def resume(machine):
    """At the start: runs the receiving steps that failed before."""
    for id, outcome in machine.transact(lambda: machine.db.execute("SELECT id, outcome FROM outbox WHERE outcome IS NOT NULL").fetchall()).result():
        finish(machine, id, json.loads(outcome))
