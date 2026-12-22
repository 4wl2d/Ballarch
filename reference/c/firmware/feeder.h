/*
 * The program of a small controller: a pump that gives doses and a valve in front of it. Cells, footprints, decisions.
 * A dose may not be repeated, a valve position may. Step numbers and cell order are stored in flash: only append (B10).
 */
#include "ballarch.h"

#define BA_MODULE feeder

typedef enum { DONE = 1, NOT_DONE, UNKNOWN } outcome;
typedef struct { uint32_t value, about; outcome outcome; } event; /* the last two only for steps that receive an outcome */
enum { BUSY = 1, EMPTY, NOTHING }; /* refusals */
enum { VALVE_FAILED = 1, PUMP_FAILED = 2, DOSE_UNSURE = 4 }; /* attention: a person has to look */
enum { SHUT = 1, OPEN = 2, LOW = 20 };

/* Volatile: a start sets them to the default. An empty tank is the safe guess until the sensor has spoken. */
BA_CELLS(level, uint32_t, 1, 0, false)
BA_MERGE_CELLS(ticks, uint32_t, 1, 0, false, add)
/* Durable. */
BA_CELLS(valve, uint32_t, 1, 0, true)                 /* the position that was asked for last */
BA_CELLS(left, uint32_t, 1, 0, true)                  /* doses still to give */
BA_MERGE_CELLS(given, uint32_t, 1, 0, true, add)
BA_MERGE_CELLS(unsure, uint32_t, 1, 0, true, add)     /* doses that may have been given */
BA_MERGE_CELLS(attention, uint32_t, 1, 0, true, or)

BA_PORT(turner, set, true, 60, 25)                    /* access, may repeat, deadline, linger */
BA_PORT(pump, update, false, 60, 25)

/* Interrupts: the level sensor (priority 3) and the timer (priority 2). */
#define sampled_footprint(_) _(set, now, level, 0)
BA_STEP(sampled, event) { put(at.now, in.value); return accept(0); }

#define tick_footprint(_) _(merge, ticks, ticks, 0)
BA_STEP(tick, event) { merge(add, at.ticks, 1); return accept(0); }

/* Main loop: takes the ticks since the last report. */
#define report_footprint(_) _(update, ticks, ticks, 0)
BA_STEP(report, event) {
    const uint32_t n = see(at.ticks);
    if (n == 0) return refuse(NOTHING);
    put(at.ticks, 0);
    return accept(n);
}

/* A button (priority 1). */
#define turn_footprint(_) _(set, wanted, valve, 0) _(calls, turner, turner, turned)
BA_STEP(turn, event) {
    put(at.wanted, in.value);
    call(at.turner, in.value, 0);
    return accept(0);
}
#define turned_footprint(_) _(merge, attention, attention, 0)
BA_STEP(turned, event) {
    if (in.outcome != DONE) merge(or, at.attention, VALVE_FAILED);
    return accept(0);
}

/* A request for n doses. They are given one after another. */
#define dose_footprint(_) _(read, level, level, 0) _(update, left, left, 0) _(calls, pump, pump, dosed)
BA_STEP(dose, event) {
    if (see(at.level) < LOW) return refuse(EMPTY);
    if (see(at.left) != 0 || in.value == 0) return refuse(BUSY);
    put(at.left, in.value);
    call(at.pump, 1, in.value);
    return accept(0);
}
#define dosed_footprint(_) \
    _(update, left, left, 0) _(merge, given, given, 0) _(merge, unsure, unsure, 0) _(merge, attention, attention, 0) \
    _(calls, pump, pump, dosed)
BA_STEP(dosed, event) {
    if (in.outcome == DONE) {
        merge(add, at.given, 1);
        put(at.left, see(at.left) - 1);
        if (see(at.left) != 0) call(at.pump, 1, see(at.left));
        return accept(0);
    }
    put(at.left, 0); /* never dose again on a guess: stop, and ask a person */
    if (in.outcome == UNKNOWN) { merge(add, at.unsure, 1); merge(or, at.attention, DOSE_UNSURE); }
    else merge(or, at.attention, PUMP_FAILED);
    return accept(0);
}

#define feeder_steps(_) _(sampled, 3) _(tick, 2) _(report, 0) _(turn, 1) _(turned, 0) _(dose, 0) _(dosed, 0)
