/*
 * Runs the firmware against a simulated board in every way that a budget allows, and checks law 6 against what the pump
 * and the valve really did. A budget is a number of power losses (at every word of flash that is erased or programmed,
 * between two words and inside one, before and after a call leaves, and at every pass of the main loop), of answers other
 * than a prompt "it happened", and of interrupts (at every access to a cell, every word of flash and every pass).
 *
 *   explore LOSSES ANSWERS INTERRUPTS [RUN]     RUN: print the trace of one run (conformance/README.md)
 *   explore manifest
 *   explore ceilings
 *   explore damage
 *
 * `time` in a trace is the clock of the simulated world, which goes on without power, and not that of the board.
 */
#define BOARD_WATCH
#include <stdint.h>
static int broken; /* the step `dosed` has a bug until the next start */
#define STEP_RUN(step, in) (broken && step == dosed_id ? refuse(99) : table[step].run(in))
#include "machine.c"
#include "ballarch_json.h"
#include <setjmp.h>
#include <stdarg.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

enum { DEPTH = 8192, IDS = 16, COMING = 64 };

/* The choices of a run. The next run takes the next branch at the last place that has one. */
static struct { unsigned char at[DEPTH], of[DEPTH]; int length, position; } path;
static int pick(int of) {
    if (path.position == DEPTH) { printf("explore: a run needs more than %d choices\n", DEPTH); exit(2); }
    if (path.position == path.length) { path.at[path.length] = 0; path.of[path.length++] = (unsigned char)of; }
    return path.at[path.position++];
}
static bool next_path(void) {
    while (path.length && path.at[path.length - 1] + 1 == path.of[path.length - 1]) path.length--;
    if (path.length) path.at[path.length - 1]++;
    path.position = 0;
    return path.length;
}

typedef struct { const char *what; const void *cell; uint32_t value; } access;
#define TRACE(...) ((void)(runs == show && printf(__VA_ARGS__)))
static int budget[3], show = -1;
static long runs;
static struct {
    uint64_t ms, ahead; /* ahead: of ms, the clock of the board; a power loss can set it back to 0 */
    uint32_t flash[2][WORDS];
    unsigned mask, left[3], losses, script, fired, reported, sampled;
    jmp_buf power;
    struct { uint64_t at; uint32_t id; unsigned attempt, sends; int what; } coming[COMING]; /* what: an answer, or 0: a request that arrives late */
    unsigned arriving;
    /* The targets' own count. */
    uint32_t doses, position;
    struct { unsigned effects, port, request, sends; bool unproven, open, ended, claimed; outcome outcome; } call[IDS];
    /* The cells as the steps so far leave them, and what the running steps did: an interrupt runs inside another step. */
    uint32_t cell[7];
    struct { access did[16]; unsigned count; } step[5];
    unsigned nested, commits;
    bool committing;
    int ends;
} w;

static _Noreturn void wrong(const char *format, ...) {
    va_list a;
    va_start(a, format);
    printf("counterexample in run %ld: ", runs);
    vprintf(format, a);
    printf("\n");
    exit(1);
}

/* ---- power, interrupts, flash ------------------------------------------------------------------------------------- */

enum { LOSS, ANSWER, INTERRUPT };
static int trouble(int kind, int of) { /* 0: none */
    if (!w.left[kind]) return 0;
    const int t = pick(of + 1);
    if (t) w.left[kind]--;
    return t;
}
static _Noreturn void lose_power(void) { longjmp(w.power, 1); }

static void interrupt(void) {
    static const unsigned step[] = { sampled_id, tick_id, turn_id };
    int able = 0;
    while (able < 3 && priority[step[able]] > w.mask) able++;
    const int t = able ? trouble(INTERRUPT, able) : 0;
    if (!t) return;
    const unsigned was = w.mask;
    w.mask = priority[step[t - 1]];
    w.nested++;
    w.fired += t == 2;
    if (t == 1) w.sampled = 5;
    feeder_run(step[t - 1], t == 1 ? 5 : SHUT, NULL);
    w.nested--;
    w.mask = was;
}

uint64_t board_ms(void) { return w.ms + w.ahead; }
unsigned board_mask(unsigned level) {
    const unsigned was = w.mask;
    w.mask = level;
    interrupt();
    return was;
}
uint32_t board_load(unsigned n, unsigned word) { return w.flash[n][word]; }
static void became_durable(void);
void board_erase(unsigned n, unsigned word) {
    if (trouble(LOSS, 1)) lose_power();
    interrupt();
    w.flash[n][word] = ~0u;
}
void board_program(unsigned n, unsigned word, uint32_t value) {
    const int t = trouble(LOSS, 2);
    if (t == 2) w.flash[n][word] &= value | 0xFFFF0000u; /* inside the word: half of its bits are written */
    if (t) lose_power();
    interrupt();
    w.flash[n][word] &= value;
    if (word == WORDS - 1) became_durable();
}
static bool damaged;
void board_halt(void) {
    if (!damaged) wrong("the firmware stopped: no usable page");
    printf("explore: with both pages damaged the firmware stops\n");
    exit(0);
}
void board_fault(unsigned step) { (void)step; }

/* ---- the pump and the valve --------------------------------------------------------------------------------------- */

static void effect(uint32_t id) {
    TRACE("{\"effect\":%u}\n", id);
    w.call[id].effects++;
    if (w.call[id].port == PUMP) w.doses += w.call[id].request; else w.position = w.call[id].request;
}
static void later(unsigned ms, uint32_t id, unsigned attempt, int what) {
    if (w.arriving == COMING) wrong("too many answers");
    w.coming[w.arriving].at = w.ms + ms;
    w.coming[w.arriving].id = id;
    w.coming[w.arriving].attempt = attempt;
    w.coming[w.arriving].sends = w.call[id].sends;
    w.coming[w.arriving++].what = what;
}
void board_send(unsigned port, uint32_t id, unsigned attempt, uint32_t request) {
    if (trouble(LOSS, 1)) lose_power();
    if (id >= IDS) wrong("too many calls");
    if (!w.call[id].open) wrong("call %u leaves, and flash does not know it", id);
    if (port == PUMP && w.call[id].unproven) wrong("the pump is asked again for dose %u, and nobody knows what became of the first attempt", id);
    if (w.call[id].port != port || w.call[id].request != request) wrong("call %u leaves for another target or with another request", id);
    w.call[id].unproven = true;
    w.call[id].sends++;
    TRACE("{\"send\":%u,\"attempt\":%u,\"time\":%u}\n", id, attempt, (unsigned)w.ms);
    switch (trouble(ANSWER, 8)) {
    case 0: effect(id); later(2, id, attempt, HAPPENED); break;
    case 1: effect(id); break;                               /* the answer is lost */
    case 2: break;                                           /* the request is lost */
    case 3: later(2, id, attempt, WILL_NOT); break;
    case 4: later(2, id, attempt, NOT_NOW); later(8, id, attempt, NOT_NOW); break; /* and again, while the next attempt runs */
    case 5: later(24, id, attempt, 0); break;                /* the request arrives late, and there is no answer */
    case 6: effect(id); later(15, id, attempt, HAPPENED); break; /* the answer arrives late */
    case 7: later(15, id, attempt, WILL_NOT); break;
    case 8: effect(id); later(28, id, attempt, HAPPENED);    /* so late that after a restart the call has been sent again */
    }
    if (trouble(LOSS, 1)) lose_power();
}
static void arrive(bool powered) {
    for (unsigned i = 0; i < w.arriving; i++) {
        if (w.coming[i].at > w.ms) continue;
        const uint32_t id = w.coming[i].id;
        const unsigned attempt = w.coming[i].attempt;
        const bool last = w.coming[i].sends == w.call[id].sends; /* attempts have the same numbers again after a restart */
        const int what = w.coming[i].what;
        w.coming[i--] = w.coming[--w.arriving];
        if (what == 0) effect(id);
        else if (powered) {
            if (what == NOT_NOW && last) { w.call[id].unproven = false; TRACE("{\"not\":%u}\n", id); }
            feeder_answer(id, attempt, (answer)what);
            if (what == HAPPENED && !w.call[id].claimed) wrong("call %u happened, and the firmware does not take the answer", id);
        }
    }
}

/* ---- what the checks see ------------------------------------------------------------------------------------------ */

static const char *const names[] = { "valve", "left", "given", "unsure", "attention", "level", "ticks" };
static uint32_t held(int i) { return i < 5 ? ram.now.is.cell[i] : i == 5 ? ram.level : ram.ticks; }
static void trace_cells(void) {
    const char *comma = "";
    for (int i = 0; i < 7; i++) if (held(i)) { TRACE("%s\"feeder.%s[0]\":%u", comma, names[i], held(i)); comma = ","; }
}
static unsigned number(const void *cell) {
    return cell == &ram.level ? 5 : cell == &ram.ticks ? 6 : (unsigned)((const uint32_t *)cell - ram.now.is.cell);
}
uint32_t board_access(const char *what, const void *cell, uint32_t value) {
    interrupt();
    if (!strcmp(what, "see")) value = *(const uint32_t *)cell; /* the interrupt came before the look */
    access *a = &w.step[w.nested].did[w.step[w.nested].count++];
    *a = (access){ what, cell, value };
    return value;
}
/* The judge: a step must have seen what the steps before it in commit order leave. */
void board_decided(unsigned step, uint32_t status, uint32_t reply) {
    static const char *const why[] = { "", "busy", "empty", "nothing" };
    const char *comma = "";
    uint32_t c[7], id = ram.now.is.next_id;
    memcpy(c, w.cell, sizeof c);
    const bool closes = w.ends >= 0 && !w.nested; /* it receives an outcome, which goes to flash even if it fails */
    if (closes) {
        TRACE("{\"end\":%d,\"outcome\":\"%s\"}\n", w.ends, (const char *[]){ "", "Done", "NotDone", "Unknown" }[w.call[w.ends].outcome]);
        w.ends = -1;
    }
    TRACE("{\"step\":\"feeder.%s\",\"do\":[", table[step].name);
    for (unsigned i = 0; i < w.step[w.nested].count; i++, comma = ",") {
        const access *a = &w.step[w.nested].did[i];
        if (!strcmp(a->what, "call")) {
            const ba_kind *port = ((const ba_call *)a->cell)->port;
            TRACE("%s[\"call\",%u,{\"port\":\"%s\",\"access\":\"%s\",\"repeats\":%s,\"to\":\"%s\",\"key\":null}]", comma, id++, port->name,
                  port == ports[PUMP] ? "update" : "set", port->repeats ? "true" : "false", port->name);
            continue;
        }
        const unsigned n = number(a->cell);
        TRACE("%s[\"%s\",\"feeder.%s[0]\",%u]", comma, a->what, names[n], a->value);
        if (!strcmp(a->what, "+")) c[n] += a->value;
        else if (!strcmp(a->what, "or")) c[n] |= a->value;
        else if (!strcmp(a->what, "set")) c[n] = a->value;
        else if (c[n] != a->value) wrong("%s saw %u where the order gives %u", table[step].name, a->value, c[n]);
    }
    if (!status) TRACE("],\"reply\":%u}\n", reply);
    else TRACE("],\"%s\":\"%s\"}\n", status == 99 ? "fault" : "refused", status == 99 ? "broken" : why[status]);
    if (!status) memcpy(w.cell, c, sizeof c);
    w.step[w.nested].count = 0;
    if (closes || (durable(&table[step]) && !status)) w.committing = true;
    else if (!w.committing) TRACE("{\"commit\":%u,\"time\":%u}\n", ++w.commits, (unsigned)w.ms);
}
void board_ends(uint32_t id, unsigned o) {
    if (w.call[id].claimed && w.call[id].outcome != o) wrong("call %u ended with %u and then with %u", id, w.call[id].outcome, o);
    w.call[id].outcome = (outcome)o;
    w.ends = (int)id;
}
/* A commit is complete: see from the page which calls it opened and closed. */
static void became_durable(void) {
    TRACE("{\"commit\":%u,\"time\":%u}\n", ++w.commits, (unsigned)w.ms);
    w.committing = false;
    for (uint32_t id = 0; id < ram.now.is.next_id; id++) {
        const open_call *found = NULL;
        for (unsigned i = 0; i < CALLS; i++) if (ram.now.is.call[i].state != FREE && ram.now.is.call[i].id == id) found = &ram.now.is.call[i];
        if (found && w.call[id].ended) wrong("call %u is open again", id);
        if (w.call[id].ended) continue;
        if (!found && !w.call[id].open) wrong("call %u was never open", id);
        if (found) { w.call[id].port = found->port; w.call[id].request = found->request; }
        w.call[id].open = found;
        w.call[id].ended = !found;
        w.call[id].claimed = !found || found->state == ENDED;
    }
}
static void check(void) {
    const uint32_t *cell = ram.now.is.cell; /* valve, left, given, unsure, attention */
    uint32_t done = 0, unknown = 0, attention = 0, last = SHUT;
    for (uint32_t id = 0; id < ram.now.is.next_id; id++) {
        const unsigned port = w.call[id].port, effects = w.call[id].effects;
        const outcome o = w.call[id].outcome;
        if (!w.call[id].ended) wrong("call %u never ended", id);
        if (o == DONE && !effects) wrong("call %u: Done, and it did not happen", id);
        if (o == NOT_DONE && effects) wrong("call %u: NotDone, and it happened", id);
        if (port == PUMP && effects > 1) wrong("dose %u was given %u times", id, effects);
        if (port == PUMP) { done += o == DONE; unknown += o == UNKNOWN; attention |= o == UNKNOWN ? DOSE_UNSURE : o == NOT_DONE ? PUMP_FAILED : 0; }
        else { attention |= o == DONE ? 0 : VALVE_FAILED; last = o == DONE ? w.call[id].request : 0; }
    }
    if (cell[2] != done || cell[3] != unknown || cell[1] != 0) wrong("the cells say %u given, %u unsure, %u left; the calls ended %u Done, %u Unknown", cell[2], cell[3], cell[1], done, unknown);
    if (w.doses < done || w.doses > done + unknown) wrong("%u doses were given; the cells say %u, and %u unsure", w.doses, done, unknown);
    if (w.doses > 2) wrong("%u doses were given, and 2 were asked for", w.doses);
    if (cell[4] != attention) wrong("attention is %u, not %u", cell[4], attention);
    for (int i = 0; i < 7; i++) if (held(i) != w.cell[i]) wrong("%s is %u, and its steps leave %u", names[i], held(i), w.cell[i]);
    if (last && last != w.position && ram.now.is.next_id) wrong("the last turn is Done, and the valve is at %u, not %u", w.position, last);
    if (w.fired != w.reported + ram.ticks && !w.losses) wrong("%u ticks fired, %u were reported and %u wait", w.fired, w.reported, ram.ticks);
    if (runs == 0 && (w.doses != 2 || w.position != SHUT || attention)) wrong("without trouble, %u doses, valve at %u, attention %u", w.doses, w.position, attention);
}

/* ---- one run ------------------------------------------------------------------------------------------------------ */

static void start(void) {
    const char *comma = "";
    w.mask = 99; /* interrupts come on after the start */
    w.nested = 0;
    w.committing = false;
    w.ends = -1;
    memset(w.step, 0, sizeof w.step);
    feeder_start();
    for (int i = 0; i < CALLS; i++) {
        const open_call *c = &ram.now.is.call[i];
        if (c->state != FREE && c->until > board_ms() + ports[c->port]->within_ms) wrong("call %u has more time than its port allows", c->id);
    }
    TRACE("{\"start\":{\"defaults\":{");
    for (int i = 0; i < 7; i++) { w.cell[i] = held(i); TRACE("%s\"feeder.%s\":0", i ? "," : "", names[i]); }
    TRACE("},\"cells\":{");
    trace_cells();
    TRACE("},\"calls\":[");
    for (int i = 0; i < CALLS; i++) if (ram.now.is.call[i].state != FREE) { TRACE("%s%u", comma, ram.now.is.call[i].id); comma = ","; }
    TRACE("]},\"time\":%u}\n", (unsigned)w.ms);
    board_mask(0);
    feeder_run(sampled_id, w.sampled, NULL);
}
static void main_loop(void) {
    static const struct { unsigned step; uint32_t value; } script[] = {
        { turn_id, OPEN }, { report_id, 0 }, { dose_id, 2 }, { turn_id, SHUT }, { report_id, 0 },
    };
    for (unsigned idle = 0; idle < 3; w.ms++) {
        if (trouble(LOSS, 1)) lose_power();
        arrive(true);
        interrupt();
        if (w.script < sizeof script / sizeof *script) {
            const unsigned s = w.script++; /* a person does not press again after a power loss */
            uint32_t reply;
            if (feeder_run(script[s].step, script[s].value, &reply) == 0 && script[s].step == report_id) w.reported += reply;
        }
        feeder_poll();
        bool busy = w.arriving || w.script < sizeof script / sizeof *script;
        for (unsigned i = 0; i < CALLS; i++) busy |= ram.now.is.call[i].state != FREE && !ram.on[i].failed;
        idle = busy ? 0 : idle + 1;
        if (w.ms > 5000) wrong("a call stays open");
    }
}
static void run_once(void) {
    memset(&w, 0, sizeof w);
    memset(w.flash, 0xFF, sizeof w.flash);
    for (int i = 0; i < 3; i++) w.left[i] = (unsigned)budget[i];
    w.sampled = 90;
    w.position = SHUT;
    w.ahead = 1000;
    broken = trouble(ANSWER, 1);
    if (setjmp(w.power)) {
        broken = 0;
        w.losses++;
        /* The targets keep their power. After a short loss the clock starts from 0; in a long one, longer than every deadline, it runs on. */
        const bool brief = !pick(2);
        for (int off = brief ? 1 : 100; off > 0; off--) { w.ms++; arrive(false); }
        if (brief) w.ahead = -w.ms;
    }
    start();
    main_loop();
    if (broken) longjmp(w.power, 1);
    check();
    TRACE("{\"cells\":{");
    trace_cells();
    TRACE("}}\n");
}

int main(int argc, char **argv) {
    if (argc == 2 && !strcmp(argv[1], "manifest")) return ba_json(table, STEPS), 0;
    if (argc == 2 && !strcmp(argv[1], "ceilings")) {
        memset(w.flash, 0xFF, sizeof w.flash);
        feeder_start();
        for (unsigned s = 0; s < STEPS; s++)
            printf("%-8s priority %u, decides at %u, commits at %u\n", table[s].name, priority[s], ram.decide_level[s], ram.commit_level[s]);
        return 0;
    }
    if (argc == 2 && !strcmp(argv[1], "damage")) {
        run_once();
        w.flash[0][3] ^= 4; w.flash[1][3] ^= 4;
        damaged = true;
        start();
        wrong("the firmware starts on damaged pages");
    }
    if (argc < 4) return fprintf(stderr, "usage: explore LOSSES ANSWERS INTERRUPTS [RUN]\n"), 2;
    for (int i = 0; i < 3; i++) budget[i] = atoi(argv[1 + i]);
    if (argc > 4) show = atoi(argv[4]);
    int deepest = 0;
    do {
        run_once();
        if (runs == show) return 0;
        if (path.position > deepest) deepest = path.position;
        runs++;
    } while (next_path());
    printf("explore: %ld runs with at most %d power losses, %d bad answers and %d interrupts; no counterexample; up to %d choices in a run\n",
           runs, budget[0], budget[1], budget[2], deepest);
    return 0;
}
