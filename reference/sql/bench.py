#!/usr/bin/env python3
"""Steps per second with one commit per step, and with natural batching: one commit for whatever has queued.

`open` is how many steps the callers keep open: each answer makes them submit the next step. The two are measured in turn.
"""
import os, statistics, tempfile, threading, time
from bank import KINDS, ledger
from machine import Machine

STEPS, ROUNDS, SECONDS = list(ledger()), 5, 0.6


def measure(batch, open):
    """Steps per second and steps per commit."""
    with tempfile.TemporaryDirectory() as folder:
        commits, done, idle = 0, 0, threading.Semaphore(0)
        machine = Machine(folder + "/db", KINDS, batch=batch)
        def count(sql):
            nonlocal commits
            commits += sql == "COMMIT"
        machine.db.set_trace_callback(count)
        end = time.perf_counter() + SECONDS
        def answered(future):
            nonlocal done
            done += 1
            if time.perf_counter() < end: machine.submit(*STEPS[done % len(STEPS)]).add_done_callback(answered)
            else: idle.release()
        begin = time.perf_counter()
        for step in STEPS[:open]: machine.submit(*step).add_done_callback(answered)
        for _ in range(open): idle.acquire()
        seconds = time.perf_counter() - begin
        machine.close()
    return done / seconds, done / commits


print(f"load {os.getloadavg()[0]:.0f}, {ROUNDS} rounds in turn, medians")
print("open  one per commit  natural batching  steps per commit  ratio")
for open in 1, 16, 256:
    rounds = [(measure(1, open)[0], *measure(256, open)) for _ in range(ROUNDS)]
    one, batched, size = (statistics.median(column) for column in zip(*rounds))
    print(f"{open:4}  {one:8.0f} steps/s  {batched:8.0f} steps/s  {size:16.1f}  {statistics.median(b / a for a, b, _ in rounds):5.1f}")
