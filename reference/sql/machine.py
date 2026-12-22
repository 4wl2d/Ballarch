"""A Ballarch machine for SQLite: the footprint of a step is data, and this file turns it into SQL.

One thread runs all steps. Whatever has queued while the last commit was written is the next transaction.
"""
import json, operator, queue, sqlite3, threading, time
from collections import namedtuple
from concurrent.futures import Future


def plus(v, x):
    """Addition in 64 bits that wraps. The + of SQLite turns into floating point instead."""
    return (v + x + 2**63) % 2**64 - 2**63


MERGE = {"+": ("plus({}, ?)", plus), "max": ("max({}, ?)", max), "min": ("min({}, ?)", min), "or": ("{} | ?", operator.or_)}
SCHEMA = """
PRAGMA locking_mode = EXCLUSIVE;                                       -- before WAL; after it, the lock would wait for the first write
PRAGMA synchronous = FULL; PRAGMA fullfsync = ON; PRAGMA journal_mode = WAL;  -- fullfsync matters on macOS only
CREATE TABLE IF NOT EXISTS once (step, caller, key, input, answer, PRIMARY KEY (step, caller, key)) WITHOUT ROWID;
CREATE TABLE IF NOT EXISTS clock AS SELECT 0 AS last;                  -- the time of the last commit, if the next two tables need it
CREATE TABLE IF NOT EXISTS outbox (id INTEGER PRIMARY KEY AUTOINCREMENT, port, target, request, receiver, tag, key, made, until,
                                   attempts DEFAULT 0, maybe DEFAULT 0, outcome);
CREATE TABLE IF NOT EXISTS silence (port, target, since, PRIMARY KEY (port, target));  -- of the last attempt without an answer
CREATE TABLE IF NOT EXISTS trace (id INTEGER PRIMARY KEY, line);
"""
Kind = namedtuple("Kind", "name default merge", defaults=(None,))      # one table; a cell without a row has the default
Step = namedtuple("Step", "name footprint decide")                     # footprint(*input) gives [(kind, access, key), ...]
Answer = namedtuple("Answer", "reply refused", defaults=(None, None))


class Refused(Exception): pass
class Undeclared(Exception): pass
class Stopped(Exception): pass


def refuse(reason):
    raise Refused(reason)


class Cell:
    """One cell during one step. It allows what the footprint declares."""

    def __init__(self, kind, key, access, do):
        self.kind, self.key, self.access, self.do = kind, key, access, do
        self.name, self.value, self.writes = f"{kind.name}[{key}]", None, []

    def allow(self, *accesses):
        if self.access not in accesses:
            raise Undeclared(f"{self.name} is declared as {self.access}")

    @property
    def v(self):
        self.allow("read", "update")
        return self.value

    @v.setter
    def v(self, value):
        self.allow("set", "update")
        self.do.append(["set", self.name, value])
        self.put(value)

    def merge(self, x):
        self.allow("merge", "update")
        sql, function = MERGE[self.kind.merge]
        self.do.append([self.kind.merge, self.name, x])
        if self.access == "update":                                    # seen already, so the working value is known
            self.put(function(self.value, x))
        else:
            self.writes.append((f'INSERT INTO "{self.kind.name}" VALUES (?, {sql.format("?")}) '
                                f'ON CONFLICT DO UPDATE SET v = {sql.format("v")}', (self.key, self.kind.default, x, x)))

    def put(self, value):
        self.value = value
        self.writes = [(f'INSERT INTO "{self.kind.name}" VALUES (?, ?) ON CONFLICT DO UPDATE SET v = ?', (self.key, value, value))]


class Run:
    """What a decision gets: its cells in the order of the footprint, and a way to make calls."""

    def __init__(self, cells, do):
        self.cells, self.do, self.calls = cells, do, []

    def call(self, port, to, request, then, tag=(), key=None, within=60_000):
        """`to` names what the request changes, or is None if no other call changes it. The step named `then` receives
        (*tag, outcome, value). The deadline is `within` ms from now."""
        self.do.append(["call", None, {"port": port.name, "access": port.access, "repeats": port.repeats, "to": to, "key": key}])
        self.calls.append((self.do[-1], within, (port.name, to, json.dumps(request), then, json.dumps(tag), key)))


class Machine:
    def __init__(self, path, kinds, steps=(), batch=256, limit=8192, trace=False,
                 clock=lambda: time.time_ns() // 10**6, connect=sqlite3.connect):
        self.kinds, self.steps, self.batch, self.tracing, self.clock, self.stopped = kinds, {s.name: s for s in steps}, batch, trace, clock, None
        self.db = connect(path, isolation_level=None, check_same_thread=False)
        try:
            self.db.create_function("plus", 2, plus, deterministic=True)
            self.db.executescript(SCHEMA + "".join(
                f'CREATE TABLE IF NOT EXISTS "{k.name}" (key ANY PRIMARY KEY, v INTEGER NOT NULL) STRICT, WITHOUT ROWID;' for k in kinds))
            calls = self.db.execute("SELECT id, receiver FROM outbox ORDER BY id").fetchall()
            missing = {receiver for _, receiver in calls} - self.steps.keys()
            if missing: raise Undeclared(f"open calls name the steps {missing}")
            now, last = clock(), self.db.execute("SELECT last FROM clock").fetchone()[0]
            if trace: self.log({"start": {"defaults": {k.name: k.default for k in kinds}, "cells": self.differing(),
                                          "calls": [id for id, _ in calls]}, "time": now})
        except Exception as error:
            self.db.close()                                            # an open connection keeps its lock
            if str(error) == "database is locked": raise Stopped(f"another machine or another program has {path} open") from error
            raise
        self.limit, self.open_calls, self.last_call = limit, len(calls), calls[-1][0] if calls else 0
        self.queue = queue.Queue(limit)
        self.thread = threading.Thread(target=self.work, daemon=True)
        self.thread.start()
        try:
            if now < last: self.transact(lambda: self.clock_had_stopped(now, last)).result()
        except Stopped:
            self.close()
            raise

    def clock_had_stopped(self, now, last):
        """Nobody knows for how long, so no key counts, attempts count as sent now, and a deadline keeps the time that was left."""
        self.db.execute("UPDATE outbox SET made = NULL, until = until + ?", (now - last,))
        self.db.execute("UPDATE silence SET since = ?", (now,))

    def submit(self, step, *input, caller="", key=None):
        """The future gets the Answer after the commit, or what the step raised. Raises queue.Full if too many steps or calls are open.

        The answer to a key is kept until somebody deletes it. Input with a key, replies and requests have to be JSON values.
        """
        if self.open_calls >= self.limit or self.queue.full(): raise queue.Full("too many open steps or calls")
        if key is None: return self.transact(lambda: self.run(step, input))
        given = json.dumps(input)
        return self.transact(lambda: self.repeat(step, given, caller, key) or self.run(step, input, (caller, key, given)))

    def transact(self, job):
        """Runs a job in a transaction, and waits for a place in the queue. A job that raises stops the machine."""
        future = Future()
        if not self.stopped: self.queue.put((job, future))
        if self.stopped: raise Stopped(self.stopped)
        return future

    def close(self):
        self.stopped = self.stopped or "closed"
        self.queue.put((None, None))
        self.thread.join()
        if self.tracing and self.stopped == "closed": self.log({"cells": self.differing()})
        self.db.close()

    def work(self):
        jobs = [(True, None)]
        try:
            while jobs[-1][0]:
                jobs = [self.queue.get()]
                while jobs[-1][0] and len(jobs) < self.batch and not self.queue.empty():
                    jobs.append(self.queue.get())
                self.db.execute("BEGIN IMMEDIATE")
                results = [(future, job()) for job, future in jobs if job and future.set_running_or_notify_cancel()]
                now = self.clock()
                if self.tracing: self.log({"commit": self.db.execute("SELECT max(id) FROM trace").fetchone()[0], "time": now})
                self.db.execute("UPDATE clock SET last = ? WHERE EXISTS (SELECT 1 FROM outbox) OR EXISTS (SELECT 1 FROM silence)", (now,))
                self.db.execute("COMMIT")
                self.open_calls, self.last_call = self.db.execute("SELECT count(*), max(id) FROM outbox").fetchone()
                for future, result in results:
                    future.set_exception(result) if isinstance(result, Exception) else future.set_result(result)
        except Exception as error:                                     # nobody can tell what was committed, so stop
            self.stopped = repr(error)
            while not self.queue.empty(): jobs.append(self.queue.get())
            for job, future in jobs:
                if job and not future.done(): future.set_exception(Stopped(self.stopped))

    def repeat(self, step, given, caller, key):
        """The answer that was kept for a key, or None."""
        kept = self.db.execute("SELECT input, answer FROM once WHERE step = ? AND caller = ? AND key = ?", (step.name, caller, key)).fetchone()
        if not kept: return None
        if kept[0] != given: return Answer(refused="key was used for another input")
        answer = Answer(*json.loads(kept[1]))
        self.trace(step, [], answer, (caller, key))
        return answer

    def run(self, step, input, key=()):
        """Returns the Answer, or what the step raised. A step that refuses or fails changes nothing, and the rest of the batch goes on."""
        do = []
        self.db.execute("SAVEPOINT step")
        try:
            try: answer = Answer(self.decide(step, input, do))
            except Refused as refusal: answer = Answer(refused=refusal.args[0])
            if key: self.db.execute("INSERT INTO once VALUES (?, ?, ?, ?, ?)", (step.name, *key, json.dumps(answer)))
            self.trace(step, do, answer, key)
        except Exception as error:
            self.db.execute("ROLLBACK TO step")
            answer = error
            self.trace(step, do, answer)
        self.db.execute("RELEASE step")
        return answer

    def decide(self, step, input, do):
        """Resolve, read, decide, write. Nothing is written before the decision, so a refusal has nothing to undo."""
        cells, footprint = {}, step.footprint(*input)
        for kind, access, key in footprint:
            cell = cells.setdefault((kind, key), Cell(kind, key, access, do))
            if cell.access != access: cell.access = "update"
        for cell in cells.values():
            if cell.access in ("read", "update"):
                row = self.db.execute(f'SELECT v FROM "{cell.kind.name}" WHERE key = ?', (cell.key,)).fetchone()
                cell.value = row[0] if row else cell.kind.default
                do.append(["see", cell.name, cell.value])
        run = Run([cells[kind, key] for kind, _, key in footprint], do)
        reply = step.decide(run, *input)
        for cell in cells.values():
            for sql, values in cell.writes: self.db.execute(sql, values)
        for entry, within, call in run.calls:
            if call[3] not in self.steps: raise Undeclared(f"there is no step {call[3]} to receive the outcome")
            entry[1] = self.db.execute("INSERT INTO outbox (port, target, request, receiver, tag, key, made, until) VALUES (?, ?, ?, ?, ?, ?, ?, ?)",
                                       (*call, self.clock(), self.clock() + within)).lastrowid
        return reply

    def differing(self):
        """The cells that differ from their default."""
        return {f"{k.name}[{key}]": v for k in self.kinds
                for key, v in self.db.execute(f'SELECT key, v FROM "{k.name}" WHERE v != ? ORDER BY key', (k.default,))}

    def trace(self, step, do, answer, key=()):
        """If the step did not happen, the trace keeps what it saw."""
        if not self.tracing: return
        if isinstance(answer, Exception): end = {"fault": repr(answer)}
        elif answer.refused is None: end = {"reply": answer.reply}
        else: end = {"refused": answer.refused}
        if "reply" not in end: do = [entry for entry in do if entry[0] == "see"]
        self.log({"step": step.name, **({"key": f"{key[0]} {key[1]}".strip()} if key else {}), "do": do, **end})

    def log(self, line):
        if self.tracing: self.db.execute("INSERT INTO trace (line) VALUES (?)", (json.dumps(line),))
