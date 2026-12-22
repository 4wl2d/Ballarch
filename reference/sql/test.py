#!/usr/bin/env python3
"""Tests of the SQLite machine. Without arguments all parts run. Name parts to run only those,
or one case of the calls as calls:KIND OF PORT:FATE,FATE.

A crash is a SIGKILL of a child process of this test. It does not test what a power failure leaves on the disk.
SQLite keeps commits across such a crash whatever `synchronous` says, so the tests turn it off to save time.
"""
import collections, concurrent.futures, contextlib, functools, itertools, json, multiprocessing, os, pathlib, queue, random, signal, sqlite3, subprocess, sys, tempfile, threading, time, types

HERE = pathlib.Path(__file__).resolve().parent
COMMIT = '''                self.db.execute("COMMIT")
                self.open_calls, self.last_call = self.db.execute("SELECT count(*), max(id) FROM outbox").fetchone()
'''
RELEASE = """                for future, result in results:
                    future.set_exception(result) if isinstance(result, Exception) else future.set_result(result)
"""
KEEP = 'self.db.execute("INSERT INTO once VALUES (?, ?, ?, ?, ?)", (step.name, *key, json.dumps(answer)))'
READ = '''row = self.db.execute(f'SELECT v FROM "{cell.kind.name}" WHERE key = ?', (cell.key,)).fetchone()'''
BATCH = '''self.db.execute("SELECT max(id) FROM trace WHERE line LIKE '%commit%'").fetchone()'''
FAILED = '''        except Exception as error:
            self.db.close()'''
CLOSE = 'machine.db.execute("DELETE FROM outbox WHERE id = ?", (id,))'
MUTANTS = {  # name: the part that must fail, file, text, replacement
    "answers leave before the commit": ("crash", "machine", COMMIT + RELEASE, RELEASE + COMMIT),
    "the key is stored in a later commit": ("crash", "machine", KEEP, f"self.transact(lambda: {KEEP} and None)"),
    "a repeat runs the step": ("crash", "machine", "if not kept: return None", "return None"),
    "a batch reads a cell only once": ("conformance", "machine", READ, f"row = self.__dict__.setdefault(({BATCH}, cell.name), {READ[6:]})"),
    "max keeps the last value": ("conformance", "machine", '"max({}, ?)"', '"coalesce(NULL + {}, ?)"'),
    "a cell without a row is 0": ("conformance", "machine", "row[0] if row else cell.kind.default", "row[0] if row else 0"),
    "reset adds": ("conformance", "bank", '[(BALANCE, "set", a)], set_to)', '[(BALANCE, "merge", a)], lambda run, a, n: run.cells[0].merge(n))'),
    "a footprint is wider than the manifest": ("conformance", "bank", 'lambda a: [(BALANCE, "read", a)]', 'lambda a: [(BALANCE, "read", a), (LIMIT, "read", a)]'),
    "a refused step keeps its changes": ("rules", "machine", "        reply = step.decide(run, *input)\n", """        try: reply = step.decide(run, *input)
        except Refused:
            for cell in cells.values():
                for sql, values in cell.writes: self.db.execute(sql, values)
            raise
"""),
    "a fault keeps half of the changes": ("rules", "machine", 'self.db.execute("ROLLBACK TO step")', "pass"),
    "two accesses to one cell do not combine": ("rules", "machine", 'cell.access = "update"', "pass"),
    "open calls have no limit": ("rules", "machine", "if self.open_calls >= self.limit or", "if"),
    "open steps have no limit": ("rules", "machine", "or self.queue.full():", "or False:"),
    "an outcome is dropped if too many steps wait": ("rules", "machine", "self.queue.put((job, future))", "self.queue.put_nowait((job, future))"),
    "a sum that does not fit does not wrap": ("rules", "machine", "(v + x + 2**63) % 2**64 - 2**63", "v + x"),
    "two steps share the answer to a key": ("rules", "machine", "WHERE step = ? AND caller", "WHERE ? != '' AND caller"),
    "a call may leave before its step is committed": ("rules", "calls", "id <= ?", "id <= 9 + ifnull(?, 0)"),
    "an update is sent again because `repeats` is set": ("rules", "calls", 'port.access == "merge" and', ""),
    "a merge is sent again although `repeats` is not set": ("rules", "calls", "and port.repeats", ""),
    "a deadline does not move with a clock that had stopped": ("rules", "machine", "until = until + ?", "until = until + 0 * ?"),
    "the time is not kept while a call is open": ("rules", "machine", "EXISTS (SELECT 1 FROM outbox) OR", ""),
    "the time is not kept after an attempt without an answer": ("rules", "machine", "OR EXISTS (SELECT 1 FROM silence)", ""),
    "the machine goes on after a failed commit": ("rules", "machine", "self.stopped = repr(error)", "pass"),
    "an undeclared access passes": ("rules", "machine", "if self.access not in accesses:", "if False:"),
    "a key answers for another input": ("rules", "machine", "if kept[0] != given:", "if False:"),
    "the outcome is lost if the receiving step fails": ("rules", "calls", "SET outcome = ?", "SET receiver = coalesce(receiver, ?)"),
    "a second machine may open the store": ("rules", "machine", "PRAGMA locking_mode = EXCLUSIVE;", ""),
    "the first write locks the store, not the start": ("rules", "machine", "PRAGMA locking_mode = EXCLUSIVE;", "PRAGMA journal_mode = WAL; PRAGMA locking_mode = EXCLUSIVE;"),
    "a start that failed keeps the lock": ("rules", "machine", FAILED, FAILED.replace("self.db.close()", "pass")),
    "a start that could not record its clock keeps the lock": ("rules", "machine", "        except Stopped:\n            self.close()", "        except Stopped:\n            pass"),
    "a receiving step may refuse": ("rules", "calls", "machine.run(accepting(machine.steps[receiver]),", "machine.run((machine.steps[receiver]),"),
    "a send is not recorded before it happens": ("calls:update:done,done", "calls", "SET maybe = 1,", "SET maybe = maybe,"),
    "every call is sent again after silence": ("calls:update:silent,done", "calls", "not maybe or repeats or", "True or"),
    "a key is trusted for longer than key_for": ("calls:update with a key that expires:silent,late", "calls", "now + port.linger <= made + port.key_for", "True"),
    "a repeat may arrive after key_for": ("calls:update with a key that expires:silent,late", "calls", "now + port.linger <= made", "now <= made"),
    "a key counts after the clock had stopped": ("calls:update with a key, and a crash stops the clock:silent,done", "machine", "made = NULL,", "made = made,"),
    "a clock that goes back is not noticed": ("calls:update with a key, and a crash stops the clock:silent,done", "machine", "if now < last:", "if False:"),
    "a call waits too long after the clock had stopped": ("calls:update with a key, and a crash stops the clock:late,done", "machine", '"UPDATE silence SET since = ?"', '"UPDATE silence SET since = since + 0 * ?"'),
    "silence is reported as NotDone": ("calls:update:silent,done", "calls", '("Unknown", None)', '("NotDone", None)'),
    "NotDone counts although an earlier attempt is open": ("calls:set:late,refused", "calls", "not maybe or keyed)", "True)"),
    "'not this time' is taken for silence": ("calls:update:busy,done", "calls", "(call.maybe, call.id)", "(1, call.id)"),
    "'not this time' clears an earlier silence": ("calls:set:silent,busy", "calls", "(call.maybe, call.id)", "(0, call.id)"),
    "a call is closed in a later commit": ("calls:read:done,done", "calls", CLOSE, f"machine.transact(lambda: {CLOSE} and None)"),
    "a call overtakes another to the same target": ("calls:set:busy,done", "calls", "iif(target IS NULL, id, 0)", "id"),
    "a call waits for others although it has a target of its own": ("calls:update with a key:silent,done", "calls", "iif(target IS NULL, id, 0)", "target"),
    "an old call goes first again and again": ("calls:update with a key:silent,done", "calls", "min(id) + attempts, attempts", "min(id)"),
    "the next call does not wait for linger": ("calls:set:lost,late", "calls", "and wait > 0:", "and False:"),
    "linger ends too early": ("calls:update:late,done", "calls", "port.linger - now", "port.linger - 1 - now"),
    "linger is counted from the commit of the call": ("calls:set:lost,late", "calls", "(port.name, target, now))", "(port.name, target, made))"),
    "linger is forgotten in a restart": ("calls:update:late,done", "machine", "CREATE TABLE IF NOT EXISTS silence", "DROP TABLE IF EXISTS silence; CREATE TABLE silence"),
}


def load(mutant):
    """Imports the machine, after replacing one text in it if a mutant is named."""
    _, file, old, new = MUTANTS.get(mutant, (None, None, None, None))
    for name in "machine", "calls", "bank":
        source = (HERE / f"{name}.py").read_text()
        if name == file:
            assert source.count(old) == 1, f"the text of the mutant '{mutant}' does not occur once"
            source = source.replace(old, new)
        sys.modules[name] = module = types.ModuleType(name)
        module.__file__ = str(HERE / f"{name}.py")
        exec(compile(source, module.__file__, "exec"), module.__dict__)


load(os.environ.get("MUTANT"))
sys.path.insert(0, str(HERE.parents[1] / "tools"))
import ballarch, bank, calls
from machine import SCHEMA, Kind, Machine, Step, Stopped, Undeclared, refuse

STEPS, OUT = list(bank.ledger()), (bank.FILES / "ledger.out").read_text().splitlines()
END, BANK = (bank.FILES / "ledger.end").read_text().strip(), ballarch.load(bank.FILES / "ledger.json")


class Killer:
    """Counts the points at which a crash can make a difference, and kills this process at number `at`."""
    at, seen = 0, 0

    @classmethod
    def tick(cls):
        cls.seen += 1
        if cls.seen == cls.at:
            os.kill(os.getpid(), signal.SIGKILL)
            time.sleep(60)                                             # the kernel may take a moment, and this thread must not go on


class Dying(sqlite3.Connection):
    """A crash can come before every statement and after every COMMIT, or only before and after every COMMIT."""
    every, broken = True, False

    def execute(self, sql, *values):
        if self.broken and sql == "COMMIT": raise sqlite3.OperationalError("disk I/O error")
        if self.every or sql == "COMMIT": Killer.tick()
        cursor = super().execute(sql, *values)
        if sql == "COMMIT": Killer.tick()
        return cursor


def start(*args, **options):
    sys.modules["machine"].SCHEMA = SCHEMA.replace("synchronous = FULL", "synchronous = OFF")
    return Machine(*args, trace=True, connect=lambda *a, **k: sqlite3.connect(*a, factory=Dying, **k), **options)


def judge(db, program=None, effects=()):
    """Replays the trace, with the effects at the target as (call, line of the trace before it), and compares the cells."""
    lines = []
    for id, line in db.execute("SELECT id, line FROM trace ORDER BY id"):
        lines += [line] + [json.dumps({"effect": call}) for call, at in effects if at == id]
    kinds = json.loads(lines[0])["start"]["defaults"]
    lines.append(json.dumps({"cells": {f"{kind}[{key}]": v for kind in kinds for key, v in db.execute(f'SELECT key, v FROM "{kind}"')}}))
    seen = ballarch.Judge(program).read(lines)
    assert not seen.problems and not (program and seen.notes), (seen.problems + seen.notes)[0]
    return seen


# ---- conformance: the ledger in one-step batches and in large ones

def conformance():
    for batch in 1, 7, 256:
        with tempfile.TemporaryDirectory() as folder:
            machine = start(folder + "/db", bank.KINDS, batch=batch)
            answers = [bank.line(f.result()) for f in [machine.submit(*step) for step in STEPS]]
            assert answers == OUT and bank.cells(machine.db) == END, "differs from the expected answers"
            assert judge(machine.db, BANK).seen["step"] == len(STEPS)
            machine.close()
    return f"{len(STEPS)} steps in batches of up to 1, 7 and 256; answers, cells and traces are right"


# ---- rules: what a step may do, refusals, faults, keys, limits

def rules():
    count, flag, low = Kind("t.count", 10, "+"), Kind("t.flag", 1, "or"), Kind("t.low", 9, "min")
    kinds = [count, flag, low]
    def step(footprint, decide): return Step("t.step", lambda *input: footprint, decide)
    def change(run, *input):
        run.cells[0].merge(5); run.cells[1].v = 7
        if input[0] == "refuse": refuse("no")
        if input[0] == "raise": raise ValueError("bug")
        return 1
    both = step([(count, "merge", "a"), (count, "set", "b")], change)
    late = step([(count, "merge", "c"), (count, "merge", "d")], lambda run: [run.cells[0].merge(1), run.cells[1].merge(2**63)])
    twice = step([(count, "merge", "e"), (count, "update", "e")], lambda run: (run.cells[0].merge(5), run.cells[1].v)[1])
    peek = step([(count, "merge", "a")], lambda run: run.cells[0].v)
    poke = step([(count, "read", "a")], lambda run: run.cells[0].merge(1))
    bits = step([(flag, "merge", 1), (low, "merge", 1)], lambda run: [cell.merge(4) for cell in run.cells])
    with tempfile.TemporaryDirectory() as folder:
        machine = start(folder + "/db", kinds)
        ask = lambda *step, **key: machine.submit(*step, **key).result()
        table = lambda kind: dict(machine.db.execute(f'SELECT key, v FROM "{kind.name}"'))
        assert ask(both, "refuse", key="1") == ask(both, "refuse", key="1") == (None, "no") and table(count) == {}
        assert "bug" in str(machine.submit(both, "raise").exception()) and table(count) == {}
        fault, good = machine.submit(late), machine.submit(both, "ok", key="2")  # the second operand of `late` does not fit into 64 bits
        assert isinstance(fault.exception(), OverflowError) and good.result() == (1, None)
        assert table(count) == {"a": 15, "b": 7}, table(count)
        assert ask(both, "ok", key="2") == (1, None) and table(count)["a"] == 15
        assert ask(both, "again", key="2").refused and table(count)["a"] == 15
        assert ask(both, "ok", key="2", caller="other") == (1, None) and table(count)["a"] == 20
        assert ask(twice._replace(name="t.twice"), key="2").reply == 15, "a key belongs to one step"
        assert all("declared as" in str(machine.submit(wrong).exception()) for wrong in (peek, poke))
        ask(bits); assert (table(flag), table(low)) == ({1: 5}, {1: 4})
        lost = machine.submit(step([], lambda run: run.call(calls.Port("t.port", "read", None), None, "x", "t.nobody"))).exception()
        assert "no step t.nobody" in str(lost)
        faults = [line for line, in machine.db.execute("SELECT line FROM trace") if '"fault"' in line]
        assert len(faults) == 5 and judge(machine.db)
        machine.close()
        try: machine.submit(bits); assert False, "a closed machine took a step"
        except Stopped: pass
        # A sum of 64 bits wraps, also if the step sees the cell. The judge computes without a limit, so this is not judged.
        machine = start(folder + "/wrap", kinds)
        ask(step([(count, "merge", "a")], lambda run: run.cells[0].merge(2**63 - 1)))
        assert ask(step([(count, "update", "a")], lambda run: [run.cells[0].v, run.cells[0].merge(-10), run.cells[0].v])).reply == [9 - 2**63, None, 2**63 - 1]
        assert table(count) == {"a": 2**63 - 1}, table(count)
        machine.close()
        # Nobody can tell what a failed commit left behind, so there is no answer, and the machine stops.
        machine = start(folder + "/db", kinds)
        machine.db.broken = True
        assert isinstance(machine.submit(bits).exception(), Stopped)
        try: machine.submit(bits); assert False, "the machine went on after a failed commit"
        except Stopped: machine.close()
        # Too many open steps: refused before they begin.
        machine, gate = start(folder + "/db", kinds, limit=2), threading.Event()
        machine.transact(gate.wait)
        threading.Timer(0.3, gate.set).start()
        time.sleep(0.1)
        try: [machine.submit(bits) for _ in range(3)]; assert False, "no limit"
        except queue.Full: machine.transact(lambda: None).result()      # what a call needs waits for a place instead
        machine.close()
        # A receiving step that fails or refuses keeps its outcome and runs again at the next start. The next call leaves meanwhile.
        port, sent = calls.Port("t.port", "update", lambda request, key: sent.append(request) or ("Done", request)), []
        def hear(how):
            def decide(run, call, outcome, n): run.cells[0].merge(n) if call == 2 or not how else 1 / 0 if how == "raise" else refuse("no")
            return Step("t.hear", lambda call, outcome, n: [(count, "merge", outcome)], decide)
        both = step([], lambda run: [run.call(port, "it", n, "t.hear", tag=[n]) for n in (1, 2)])
        for how, left, done in ("raise", [1], 12), ("refuse", [1], 12), (None, [], 13):
            machine = start(folder + "/db", kinds, [hear(how)], limit=2)
            if not sent:
                ask(both)
                try: ask(both); assert False, "no limit for open calls"
                except queue.Full: pass
            calls.resume(machine)
            for _ in range(4): calls.deliver(machine, port)
            assert [id for id, in machine.db.execute("SELECT id FROM outbox")] == left and table(count)["Done"] == done, "the outcome was lost"
            assert sent == [1, 2] and judge(machine.db)
            machine.close()
            if how:
                try: start(folder + "/db", kinds); assert False, "an open call names a step that is gone"
                except Undeclared as error: failed = error              # keeps the connection alive, so that only close() can free the store
        # After silence and without a key, the access decides whether a call leaves again. It never leaves in the commit that makes it.
        listen = Step("t.listen", lambda outcome, value: [(count, "merge", outcome)], lambda run, *input: run.cells[0].merge(1))
        order = step([], lambda run, within: run.call(port, "it", 1, "t.listen", within=within))
        for access, repeats, times in ("read", False, 3), ("set", False, 3), ("merge", True, 3), ("merge", False, 1), ("update", True, 1):
            sent, port = [], calls.Port("t.port", access, lambda request, key: sent.append(request), repeats=repeats)
            machine = start(f"{folder}/{access} {repeats}", kinds, [listen], clock=lambda: len(sent))
            batch = machine.transact(lambda: [machine.submit(order, 3), machine.transact(lambda: calls.begin(machine, port))]).result()
            assert batch[1].result() is None, "a call left before the step that made it was committed"
            while calls.deliver(machine, port) is not None: pass
            assert len(sent) == times and judge(machine.db), f"{len(sent)} attempts for {access}, repeats={repeats}"
            machine.close()
        # The clock goes back from 200 to 150 at a restart, after a query at 200. If the call is open, its deadline of 160 had passed.
        # If it has ended without an answer, its attempt counts as sent at 150. There is no trace, which would write at every commit.
        port = port._replace(linger=20)
        for ended in False, True:
            now, sent = 100, []
            begin = lambda: Machine(f"{folder}/clock {ended}", kinds, [listen], clock=lambda: now)
            machine = begin()
            ask(order, 60)
            while ended and calls.deliver(machine, port) is not None: pass
            now = 200
            ask(step([(count, "read", "a")], lambda run: run.cells[0].v))
            machine.close()
            now = 150
            machine = begin()
            if ended: ask(order, 60)
            assert (calls.deliver(machine, port), len(sent)) == ((20, 1) if ended else (0, 0)), "a clock that went back was believed"
            machine.close()
        class Full(sqlite3.Connection):                                 # no room for what a start writes about its clock
            def execute(self, text, *rest):
                if text == "COMMIT": raise sqlite3.OperationalError("database or disk is full")
                return super().execute(text, *rest)
        now = 100
        try: Machine(f"{folder}/clock True", kinds, [listen], clock=lambda: now, connect=functools.partial(sqlite3.connect, factory=Full)); assert False, "a full disk"
        except Stopped as error: failed = error                         # keeps the connection alive, as above
        begin().close()
        # One machine at a time. The first one runs in another process and has written nothing since its start.
        path, process = folder + "/db", multiprocessing.get_context("fork")
        ready = process.Event()
        first = process.Process(target=lambda: (Machine(path, kinds), ready.set(), time.sleep(60)), daemon=True)
        first.start()
        assert ready.wait(20)
        try: Machine(path, kinds, connect=functools.partial(sqlite3.connect, timeout=0)); assert False, "a second machine opened the store"
        except Stopped as error: assert "another machine" in str(error)
        first.kill()
        machine = Machine(path, kinds)                                  # it waits a while for the first one to go
        threading.Timer(0.2, machine.close).start()
        Machine(path, kinds).close()
    return "refusals, faults, keys, footprints, limits, repeats, failing receivers and a second machine behave as specified"


# ---- crashes

def child(work, at=0, stop_after=None):
    """Runs work(say) in a child process that dies at point `at`, or that this process kills after so many lines."""
    read, write = os.pipe()
    pid = os.fork()
    if pid == 0:
        status = 1
        try:
            Killer.at, Killer.seen = at, 0
            work(lambda text: os.write(write, f"{text}\n".encode()))
            status = 0
        finally: os._exit(status)
    os.close(write)
    said = []
    with os.fdopen(read) as lines:
        for line in lines:
            said.append(line.rstrip("\n"))
            if len(said) == stop_after: os.kill(pid, signal.SIGKILL)
    status = os.waitpid(pid, 0)[1]
    assert status == 0 or os.WIFSIGNALED(status) and (at or stop_after), f"the child ended by itself with status {status}"
    return said, os.WIFSIGNALED(status)


def client(path, steps, first, window):
    """Submits the steps in groups that become one batch each, with their number as key, and says each answer."""
    def work(say):
        machine = start(path, bank.KINDS)
        for i in range(first, len(steps), window):
            group = lambda: [machine.submit(*step, key=str(j)) for j, step in enumerate(steps[i:i + window], i)]
            for j, future in enumerate(machine.transact(group).result(), i): say(f"{j} {bank.line(future.result())}")
        say(f"points {Killer.seen}")
    return work


def check_released(path, said):
    """What was released is in the database."""
    with contextlib.closing(sqlite3.connect(path)) as db:
        for line in said:
            number, status, reply = line.split()
            assert f"{status} {reply}" == OUT[int(number)], f"wrong answer: {line}"
            assert db.execute("SELECT 1 FROM once WHERE key = ?", (number,)).fetchone(), f"step {number} was answered and is lost"


def crash():
    """Kills at every point of a short run, then sends every step again with the same keys."""
    steps, killed = STEPS[:12], 0
    expected = child(client("", steps, 0, 4))[0]
    points = int(expected.pop().split()[1])
    for at in range(1, points + 1):
        with tempfile.TemporaryDirectory() as folder:
            said, died = child(client(folder + "/db", steps, 0, 4), at)
            assert died; killed += 1
            check_released(folder + "/db", said)
            said, _ = child(client(folder + "/db", steps, 0, 4))
            assert said[:-1] == expected
            check_released(folder + "/db", said[:-1])
            with contextlib.closing(sqlite3.connect(folder + "/db")) as db: judge(db, BANK)
    return f"killed at each of {killed} points of {len(steps)} steps in 3 batches; nothing lost, nothing doubled"


def kill():
    """Kills the whole ledger run from outside, again and again, until it gets to the end."""
    r, first, kills, repeated = random.Random(1), 0, 0, 0
    with tempfile.TemporaryDirectory() as folder:
        while first < len(STEPS):
            begin = max(0, first - 40)
            repeated += first - begin
            said, died = child(client(folder + "/db", STEPS, begin, r.choice([1, 8, 32])), stop_after=r.randrange(1, 160))
            kills += died
            said = [line for line in said if not line.startswith("points")]
            check_released(folder + "/db", said)
            first = max(first, int(said[-1].split()[0]) + 1)
        with contextlib.closing(sqlite3.connect(folder + "/db")) as db:
            assert db.execute("SELECT count(*) FROM once").fetchone()[0] == len(STEPS) and bank.cells(db) == END, "the final state differs"
            judge(db, BANK)
    return f"killed {kills} times during {len(STEPS)} steps, {repeated} steps sent again; the final cells are those of ledger.end"


# ---- calls: two orders, every script for the first one, every kind of port, a crash before and after every commit and effect

HEARD, LINGER = Kind("shop.heard", 0, "+"), 2                          # times are in ms, and an attempt takes one
FATES = "done", "silent", "lost", "late", "busy", "refused"            # silent: the answer is lost; late: the request arrives after LINGER
Way = collections.namedtuple("Way", "access to keyed key_for lookup stops", defaults=("door", False, 0, False, False))
KINDS_OF_PORT = {  # to: the target of both orders, or None if each has its own; stops: a crash stops the clock of the machine
    "read": Way("read"), "set": Way("set"), "update": Way("update"), "update with a lookup": Way("update", lookup=True),
    "update with a key": Way("update", None, True, 99), "update with a key that expires": Way("update", keyed=True, key_for=2),
    "update with a key, and a crash stops the clock": Way("update", keyed=True, key_for=99, stops=True)}


class Target:
    """A service with a database and a clock of its own. The orders are 1 and 2."""
    line = lambda self: 0                                              # the last line in the trace of the machine

    def __init__(self, path, script, key_for):
        self.db, self.script, self.key_for = sqlite3.connect(path, isolation_level=None, check_same_thread=False), script, key_for
        self.db.executescript("""PRAGMA synchronous = OFF;
            CREATE TABLE IF NOT EXISTS clock AS SELECT 0 AS now, NULL AS placed;
            CREATE TABLE IF NOT EXISTS attempt (order_id, fate); CREATE TABLE IF NOT EXISTS effect (order_id, line);
            CREATE TABLE IF NOT EXISTS on_the_way (order_id, key, due); CREATE TABLE IF NOT EXISTS memory (key, answer)""")

    def now(self): return self.db.execute("SELECT now FROM clock").fetchone()[0]
    def count(self, table, order): return self.db.execute(f"SELECT count(*) FROM {table} WHERE order_id = ?", (order,)).fetchone()[0]

    def send(self, order, key):
        tries = self.count("attempt", order)
        fate = self.script[tries] if order == 1 and tries < len(self.script) else "done"
        self.db.execute("INSERT INTO attempt VALUES (?, ?)", (order, fate))
        answer = "later" if fate == "busy" else None
        if fate == "late": self.db.execute("INSERT INTO on_the_way VALUES (?, ?, ?)", (order, key, self.now() + LINGER))
        if fate in ("done", "silent", "refused"):
            Killer.tick()
            answer = self.arrive(order, key, "NotDone" if fate == "refused" else "Done")
        Killer.tick()
        self.wait(1)
        return None if fate == "silent" else answer

    def arrive(self, order, key, answer):
        """The target looks for the key before it accepts or refuses, and it remembers both until key_for after the orders were placed."""
        known = key and self.db.execute("SELECT now <= placed + ? FROM clock", (self.key_for,)).fetchone()[0] and self.db.execute("SELECT answer FROM memory WHERE key = ?", (key,)).fetchone()
        if known: return known[0], "again"
        self.db.execute("BEGIN")
        self.db.execute("INSERT INTO memory VALUES (?, ?)", (key, answer))
        if answer == "Done": self.db.execute("INSERT INTO effect VALUES (?, ?)", (order, self.line()))
        self.db.execute("COMMIT")
        return answer, "yes"

    def wait(self, ms):
        for _ in range(ms):
            self.db.execute("UPDATE clock SET now = now + 1")
            for order, key in self.db.execute("SELECT order_id, key FROM on_the_way WHERE due = ?", (self.now(),)).fetchall():
                self.arrive(order, key, "Done")

    def lookup(self, order, key):
        if self.count("effect", order): return "Done", "looked up"
        return None if self.db.execute("SELECT 1 FROM on_the_way WHERE order_id = ? AND due > ?", (order, self.now())).fetchone() else ("NotDone", "looked up")


def shop(folder, way, script, again=False):
    """Places two orders in one step, the first with a deadline of 2 ms, and works until both calls are closed."""
    def work(say):
        Dying.every = False                                            # what is not committed does not matter to a call
        target = Target(folder + "/target", script, way.key_for)
        if way.stops and again: target.wait(100)
        slow = target.now() - (0 if again else 10) if way.stops else 0  # a clock that stops begins at 10, and at 0 after the crash
        port = calls.Port("shop.port", way.access, target.send, target.lookup if way.lookup else None, way.key_for, LINGER)
        place = Step("shop.place", lambda: [], lambda run: [
            run.call(port, way.to, order, "shop.hear", tag=[order], key=f"k{order}" if way.keyed else None, within=within) for order, within in ((1, 2), (2, 99))] and None)
        hear = Step("shop.hear", lambda order, outcome, value: [(HEARD, "merge", f"{order} {outcome}")], lambda run, *input: run.cells[0].merge(1))
        machine = start(folder + "/db", [HEARD], [hear], clock=lambda: target.now() - slow)
        target.line = lambda: machine.db.execute("SELECT max(id) FROM trace").fetchone()[0]
        machine.submit(place, key="orders").result()
        target.db.execute("UPDATE clock SET placed = coalesce(placed, now)")
        for _ in range(20):
            wait = calls.deliver(machine, port)
            if wait is None: break
            assert wait <= LINGER, f"waits for {wait} ms"
            target.wait(wait)
        target.wait(LINGER)
        say(Killer.seen)
    return work


def declared(way):
    call = {"port": "shop.port", "access": way.access, "keyFor": way.key_for, "linger": LINGER, "lookup": way.lookup, "then": "shop.hear"}
    return ballarch.Program({"modules": [{"name": "shop", "cells": [{"name": HEARD.name, "default": 0, "merge": "+"}], "steps": [
        {"name": "shop.place", "calls": [call]}, {"name": "shop.hear", "touches": [{"cells": HEARD.name, "access": "merge"}]}]}]})


def check_calls(folder, way, script, crashed):
    target = Target(folder + "/target", script, way.key_for)
    with contextlib.closing(sqlite3.connect(folder + "/db")) as db, contextlib.closing(target.db):
        heard, outcomes = db.execute(f'SELECT key, v FROM "{HEARD.name}" ORDER BY key').fetchall(), []
        assert [(key[0], v) for key, v in heard] == [("1", 1), ("2", 1)], f"{heard} is not one outcome for each order"
        for order, outcome in enumerate((key.split()[1] for key, _ in heard), 1):
            effects, used = target.count("effect", order), [fate for fate, in target.db.execute("SELECT fate FROM attempt WHERE order_id = ?", (order,))]
            assert outcome != "Done" or effects, "Done without an effect"
            assert outcome != "NotDone" or not effects or way.access == "read", "NotDone with an effect"
            assert outcome != "Unknown" or way.access != "read" and (not way.lookup or "late" in used), "Unknown for a port that can tell"
            assert outcome != "Unknown" or crashed or {"silent", "lost", "late"} & set(used), "Unknown without silence"
            assert effects <= 1 or way.access in ("read", "set"), "the effect was doubled"
            assert crashed or used[-1] != "done" or outcome == "Done"
            outcomes.append(outcome)
        effects = target.db.execute("SELECT order_id, line FROM effect ORDER BY rowid").fetchall()
        attempts = [order for order, in target.db.execute("SELECT order_id FROM attempt ORDER BY rowid")]
        assert not way.to or effects == sorted(effects, key=lambda e: e[0]), "the effect of the first order came after that of the second"
        assert way.to or crashed or attempts[:2] == [1, 2], "the second order waited although it has a target of its own"
        assert not db.execute("SELECT 1 FROM outbox").fetchone(), "a call is open"
        judge(db, declared(way), [] if way.access == "read" else effects)
    return outcomes


def explore(kind, script):
    way, outcomes, points = KINDS_OF_PORT[kind], [], None
    for at in itertools.count():
        if points is not None and at > points: return outcomes
        with tempfile.TemporaryDirectory() as folder:
            said, died = child(shop(folder, way, script), at)
            if at: assert died; child(shop(folder, way, script, again=True))
            else: points = int(said[0])
            try: outcomes.append(check_calls(folder, way, script, died))
            except AssertionError as e: raise AssertionError(f"{kind}, {script}, crash at {at}: {e}") from None


def calls_part(kind=None, script=None):
    if kind: runs = explore(kind, script.split(","))
    else:
        scripts = list(itertools.product(KINDS_OF_PORT, itertools.product(FATES, repeat=2)))
        with concurrent.futures.ProcessPoolExecutor(4, multiprocessing.get_context("fork")) as pool:
            runs = list(itertools.chain(*pool.map(explore, *zip(*scripts), chunksize=1)))
    counts = ", ".join(f"{[first for first, _ in runs].count(o)} {o}" for o in ("Done", "NotDone", "Unknown"))
    return f"{1 if kind else len(scripts)} script(s) without a crash and with one at each point, {len(runs)} runs; the first call ended with {counts}; all agree with the target"


# ---- mutants: each must make its part fail

def mutants():
    def run(name):
        result = subprocess.run([sys.executable, "-B", __file__, MUTANTS[name][0]], env={**os.environ, "MUTANT": name}, capture_output=True, text=True, timeout=60)
        reason = [line for line in result.stderr.splitlines() if line.strip()][-1:]
        return name, result.returncode, reason[0][:150] if reason else ""
    with concurrent.futures.ThreadPoolExecutor(3) as pool:
        results = list(pool.map(run, MUTANTS))
    for name, code, reason in results: print(f"  {'found ' if code else 'MISSED'} {name}: {reason}")
    assert all(code for _, code, _ in results), "a mutant was missed"
    return f"all {len(MUTANTS)} mutants found"


if __name__ == "__main__":
    parts = {"conformance": conformance, "rules": rules, "crash": crash, "kill": kill, "calls": calls_part, "mutants": mutants}
    for name in sys.argv[1:] or parts:
        began = time.perf_counter()
        part, *case = name.split(":")
        print(f"{name}: {parts[part](*case)} ({time.perf_counter() - began:.1f} s)", flush=True)
