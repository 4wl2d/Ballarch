/*
 * The machine for feeder.h: steps run in place with the interrupts that conflict with them held back; durable cells and
 * open calls are one checksummed page of flash, written whole at each commit; calls follow section 7 of the spec.
 */
#include "board.h"
#ifdef BOARD_WATCH
#define BA_EVENT(what, cell, value) board_access(what, cell, value)
#define WATCH(x) x
#else
#define WATCH(x) ((void)0)
#endif
#include "feeder.h"
#include <stddef.h>

#define STEP_ID_(step, priority) step##_id,
#define STEP_PRIORITY_(step, priority) priority,
enum { feeder_steps(STEP_ID_) STEPS };
enum { TURNER, PUMP, PORTS };
enum { CALLS = 3, ATTEMPT_MS = 10, PAUSE_MS = 5 }; /* an attempt is silent after ATTEMPT_MS */

/* READY: a repeatable call may have been sent, another was not. SENT: it may have been. ENDED: the receiving step failed. */
enum { FREE, READY, SENT, ENDED };
typedef struct { uint8_t state, port, then, outcome; uint32_t id, request, about; uint64_t until; } open_call;
typedef union {
    struct { uint32_t crc, seq, next_id, cell[5]; open_call call[CALLS]; } is;
    uint32_t word[8 + CALLS * sizeof(open_call) / 4];
} page;
enum { WORDS = sizeof(page) / 4 };

/* Everything in here is lost with the power. */
static struct memory {
    page now;               /* the durable cells and the open calls */
    uint32_t level, ticks;  /* the volatile cells */
    struct { uint64_t sent, again; unsigned attempt; bool waiting, maybe, failed; } on[CALLS]; /* maybe: an attempt was silent */
    uint64_t quiet[PORTS];  /* until then an old silent attempt may still arrive */
    ba_call made[2];
    unsigned makes, page, decide_level[STEPS], commit_level[STEPS], page_level;
} ram;

static const ba_kind *const ports[PORTS] = { &feeder_turner_info, &feeder_pump_info };
static ba_call *make(unsigned port, unsigned then) {
    ram.made[ram.makes] = (ba_call){ .port = ports[port], .then = then };
    return &ram.made[ram.makes++];
}
BA_FN void *feeder_turner_cell(unsigned then) { return make(TURNER, then); }
BA_FN void *feeder_pump_cell(unsigned then) { return make(PUMP, then); }
BA_PLACE(level, &ram.level)
BA_PLACE(ticks, &ram.ticks)
BA_PLACE(valve, &ram.now.is.cell[0])
BA_PLACE(left, &ram.now.is.cell[1])
BA_PLACE(given, &ram.now.is.cell[2])
BA_PLACE(unsure, &ram.now.is.cell[3])
BA_PLACE(attention, &ram.now.is.cell[4])
BA_RUN(sampled) BA_RUN(tick) BA_RUN(report) BA_RUN(turn) BA_RUN(turned) BA_RUN(dose) BA_RUN(dosed)
#define STEP_ENTRY_(step, priority) BA_ENTRY(step),
static const ba_step table[STEPS] = { feeder_steps(STEP_ENTRY_) };
static const unsigned priority[STEPS] = { feeder_steps(STEP_PRIORITY_) };
#ifndef STEP_RUN /* a test makes a step fail here */
#define STEP_RUN(step, in) table[step].run(in)
#endif

static bool durable(const ba_step *s) {
    for (unsigned i = 0; i < s->count; i++) if (s->touches[i].kind->durable) return true;
    return false;
}

/*
 * The priority ceiling: the highest priority of a step that must not run while `s` decides, or while it commits. Steps
 * conflict if they touch one kind and one of them changes it; durable steps also share the page. Two merges would not
 * conflict if the processor added atomically; holding them back too is coarser, and safe (law 3). While the commit is
 * under way, the cells that `s` only read are free again: a change of them comes later in the order.
 */
static unsigned ceiling(unsigned s, bool committing) {
    unsigned top = priority[s];
    for (unsigned t = 0; t < STEPS; t++) {
        bool conflict = durable(&table[s]) && durable(&table[t]);
        for (const ba_touch *a = table[s].touches; a < table[s].touches + table[s].count; a++)
            for (const ba_touch *b = table[t].touches; b < table[t].touches + table[t].count; b++)
                if (a->kind == b->kind && (ba_changes(a->access) || (!committing && ba_changes(b->access)))) conflict = true;
        if (conflict && priority[t] > top) top = priority[t];
    }
    return top;
}

static uint32_t crc(const page *p) {
    uint32_t c = ~0u;
    for (unsigned w = 1; w < WORDS; w++) {
        c ^= p->word[w];
        for (int bit = 0; bit < 32; bit++) c = c >> 1 ^ (0xEDB88320u & -(c & 1));
    }
    return ~c;
}

/* All or nothing: the page that is not the newest is overwritten, and counts only when its checksum is right. */
static void commit(void) {
    ram.now.is.seq++;
    ram.now.is.crc = crc(&ram.now);
    ram.page ^= 1;
    for (unsigned w = 0; w < WORDS; w++) board_erase(ram.page, w);
    for (unsigned w = 0; w < WORDS; w++) board_program(ram.page, w, ram.now.word[w]);
}

/* Runs a step and commits it. `closing` is the call whose outcome it receives: it closes in the same commit. */
static ba_answer run(unsigned step, const event *in, open_call *closing) {
    const unsigned was = board_mask(ram.decide_level[step]);
    unsigned room = closing != NULL, calls = 0;
    for (unsigned i = 0; i < CALLS; i++) room += ram.now.is.call[i].state == FREE;
    for (unsigned i = 0; i < table[step].count; i++) calls += table[step].touches[i].access == ba_is_calls;
    ba_answer a = refuse(BUSY); /* no room for its calls: refused before it begins */
    if (calls <= room) {
        ram.makes = 0;
        a = STEP_RUN(step, in);
        WATCH(board_decided(step, a.status, a.reply));
        board_mask(ram.commit_level[step]);
        if (a.status == 0 && durable(&table[step])) {
            if (closing) closing->state = FREE;
            for (unsigned m = 0, i = 0; m < calls; m++) {
                const ba_call *c = &ram.made[m];
                if (!c->made) continue;
                while (ram.now.is.call[i].state != FREE) i++;
                ram.now.is.call[i] = (open_call){ .state = READY, .port = c->port == ports[PUMP] ? PUMP : TURNER, .then = (uint8_t)c->then,
                    .id = ram.now.is.next_id++, .request = c->request, .about = c->about, .until = board_ms() + c->port->within_ms };
                ram.on[i].attempt = 0;
                ram.on[i].waiting = ram.on[i].maybe = ram.on[i].failed = false;
            }
            commit();
        }
    }
    board_mask(was);
    return a;
}

uint32_t feeder_run(unsigned step, uint32_t value, uint32_t *reply) {
    const event in = { .value = value };
    const ba_answer a = run(step, &in, NULL);
    if (reply) *reply = a.reply;
    return a.status;
}

static void end(unsigned i, outcome o) {
    open_call *c = &ram.now.is.call[i];
    const event in = { .about = c->about, .outcome = o };
    WATCH(board_ends(c->id, o));
    if (run(c->then, &in, c).status == 0) return;
    c->state = ENDED; /* keep the outcome; the step runs again at the next start */
    c->outcome = (uint8_t)o;
    ram.on[i].failed = true;
    commit();
    board_fault(c->then);
}

/* The last attempt has no answer yet and may still arrive. Until it no longer can, the next call to the target has to wait. */
static void settle(unsigned i) {
    const unsigned p = ram.now.is.call[i].port;
    const uint64_t over = ram.on[i].sent + ports[p]->linger_ms;
    if (over > ram.quiet[p]) ram.quiet[p] = over;
}

/* Moves the oldest call to one target on. */
static void attend(unsigned i) {
    open_call *c = &ram.now.is.call[i];
    const ba_kind *port = ports[c->port];
    const uint64_t now = board_ms();
    if (ram.on[i].waiting) {
        if (now < ram.on[i].sent + ATTEMPT_MS) return;
        ram.on[i].waiting = false;
        ram.on[i].maybe = true;
        settle(i);
    }
    if (now >= c->until) { end(i, ram.on[i].maybe ? UNKNOWN : NOT_DONE); return; }
    if (ram.on[i].maybe && !port->repeats) return; /* not again; until the deadline a late answer may say that it happened */
    if (now < ram.on[i].again || (ram.on[i].attempt == 0 && now < ram.quiet[c->port])) return;
    if (!port->repeats && c->state == READY) {
        c->state = SENT; /* once this is in flash, a restart will not send it again */
        commit();
    }
    ram.on[i].attempt++;
    ram.on[i].waiting = true;
    ram.on[i].sent = now;
    board_send(c->port, c->id, ram.on[i].attempt, c->request);
}

void feeder_poll(void) {
    const unsigned was = board_mask(ram.page_level);
    for (unsigned p = 0; p < PORTS; p++) {
        int oldest = -1;
        for (int i = 0; i < CALLS; i++) {
            const open_call *c = &ram.now.is.call[i];
            if (c->state == ENDED && c->port == p && !ram.on[i].failed) end((unsigned)i, (outcome)c->outcome);
            if (c->state != READY && c->state != SENT) continue;
            if (c->port == p && (oldest < 0 || c->id < ram.now.is.call[oldest].id)) oldest = i;
        }
        if (oldest >= 0) attend((unsigned)oldest);
    }
    board_mask(was);
}

void feeder_answer(uint32_t id, unsigned attempt, answer what) {
    const unsigned was = board_mask(ram.page_level);
    for (unsigned i = 0; i < CALLS; i++) {
        const open_call *c = &ram.now.is.call[i];
        if (c->id != id || (c->state != READY && c->state != SENT)) continue; /* too late: the call has ended */
        /* The answer may be to an earlier attempt, even to one from before a restart, which has the same number. */
        if (ram.on[i].maybe) settle(i);
        if (what == HAPPENED) end(i, DONE);
        else if (ram.on[i].waiting && ram.on[i].attempt == attempt) {
            ram.on[i].waiting = false;
            ram.on[i].again = board_ms() + PAUSE_MS;
            if (what == WILL_NOT && !ram.on[i].maybe) end(i, NOT_DONE); /* it covers every attempt */
        }
        break;
    }
    board_mask(was);
}

static bool blank(const page *p) {
    unsigned w = 0;
    while (w < WORDS && p->word[w] == ~0u) w++;
    return w == WORDS;
}

void feeder_start(void) {
    const event none = { 0 };
    unsigned torn = 0;
    bool found = false;
    ram = (struct memory){ 0 };
    for (unsigned s = 0; s < STEPS; s++) {
        ram.decide_level[s] = ceiling(s, false);
        ram.commit_level[s] = ceiling(s, true);
        if (durable(&table[s]) && priority[s] > ram.page_level) ram.page_level = priority[s];
        void *cell[8];
        ram.makes = 0;
        table[s].cells(&none, cell);
        for (unsigned i = 0; i < table[s].count; i++)
            if (table[s].touches[i].access != ba_is_calls) *(uint32_t *)cell[i] = (uint32_t)table[s].touches[i].kind->initial;
    }
    for (unsigned n = 0; n < 2; n++) {
        page p;
        for (unsigned w = 0; w < WORDS; w++) p.word[w] = board_load(n, w);
        if (p.is.crc != crc(&p)) torn += !blank(&p);
        else if (!found || p.is.seq > ram.now.is.seq) { ram.now = p; ram.page = n; found = true; }
    }
    if (!found && torn == 2) board_halt(); /* one torn page is a first commit that did not finish; two are damage */
    for (unsigned p = 0; p < PORTS; p++) ram.quiet[p] = board_ms() + ports[p]->linger_ms; /* as if an attempt had just left */
    for (unsigned i = 0; i < CALLS; i++) {
        open_call *c = &ram.now.is.call[i];
        const uint64_t latest = board_ms() + ports[c->port]->within_ms;
        if (c->until > latest) c->until = latest; /* the clock has started again, and so does the time of the call */
        ram.on[i].maybe = c->state == SENT || (c->state == READY && ports[c->port]->repeats);
    }
}
