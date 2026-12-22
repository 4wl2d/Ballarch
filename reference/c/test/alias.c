/*
 * What the conformance program leaves out: two updates, a set and a merge, or a merge and a look that may name one cell,
 * and a refusal after changes. Random batches run in place, in waves, and by plain code; all three must agree. At the end,
 * waves.h must refuse a step with more lines than it has room for.
 */
#include "../waves.h"
#include <setjmp.h>
#include <signal.h>
#include <stdio.h>
#include <string.h>

#define BA_MODULE t
typedef struct { uint32_t op, a, b, n; } request;
BA_MERGE_CELLS(sum, uint32_t, 4, 100, false, add)
BA_MERGE_CELLS(top, uint32_t, 4, 0, false, max)

#define move_footprint(_) _(update, from, sum, in.a) _(update, to, sum, in.b)
BA_STEP(move, request) {
    put(at.from, see(at.from) - in.n);
    put(at.to, see(at.to) + in.n);
    if (see(at.from) > 1000) return refuse(1); /* too late to refuse, but a refusal undoes everything */
    return accept(see(at.to));
}
#define swap_footprint(_) _(update, x, sum, in.a) _(update, y, sum, in.b)
BA_STEP(swap, request) {
    const uint32_t x = see(at.x);
    put(at.x, see(at.y));
    put(at.y, x);
    return accept(0);
}
#define reset_footprint(_) _(set, x, sum, in.a) _(merge, y, sum, in.b)
BA_STEP(reset, request) {
    if (in.n % 5) put(at.x, in.n); /* a set that sometimes does not happen */
    merge(add, at.y, 1);
    return accept(0);
}
#define note_footprint(_) _(merge, x, top, in.a) _(read, y, top, in.b) _(merge, z, sum, 0) _(read, w, sum, in.n % 4)
BA_STEP(note, request) {
    merge(max, at.x, in.n);
    merge(add, at.z, 1);
    return accept(see(at.y) + see(at.w));
}

static uint32_t cells[8];
BA_PLACE(sum, cells)
BA_PLACE(top, cells + 4)
BA_RUN(move)
BA_RUN(swap)
BA_RUN(reset)
BA_RUN(note)
static const ba_step steps[] = { BA_ENTRY(move), BA_ENTRY(swap), BA_ENTRY(reset), BA_ENTRY(note) };

static ba_answer plain(const request *r, uint32_t *s) {
    uint32_t *t = s + 4, x = s[r->a];
    switch (r->op) {
    case 0:
        if ((r->a == r->b ? x : x - r->n) > 1000) return refuse(1);
        s[r->a] -= r->n; s[r->b] += r->n;
        return accept(s[r->b]);
    case 1: s[r->a] = s[r->b]; s[r->b] = x; return accept(0);
    case 2: if (r->n % 5) s[r->a] = r->n;
        s[r->b] += 1;
        return accept(0);
    default: if (r->n > t[r->a]) t[r->a] = r->n;
        s[0]++;
        return accept(t[r->b] + s[r->n % 4]);
    }
}

/* The plan finds the cells of a step before it writes anything down, so a step that is too long must stop before that. */
static void begun(const void *in, void **cell) { (void)in; (void)cell; puts("alias: waves take a step that is too long"); exit(1); }
static void found(const void *in, void **cell) { (void)in; cell[0] = cells; }
static const ba_touch asking[] = { { ba_is_calls, NULL, "" } };
static const ba_step cannot[] = { { "t", "that is too long", NULL, BA_LINES + 1, begun, NULL, NULL }, { "t", "with a call", asking, 1, found, NULL, NULL } };
static jmp_buf back;
static void stopped(int sig) { (void)sig; longjmp(back, 1); }

int main(void) {
    enum { N = 64, ROUNDS = 2000 };
    static request in[N];
    static ba_job job[N];
    uint32_t want[8], start[8], seed = 1, refused = 0, same = 0;
    for (int c = 0; c < 8; c++) want[c] = c < 4 ? 100 : 0;
    for (int round = 0; round < ROUNDS; round++) {
        ba_answer answer[N];
        memcpy(start, want, sizeof want);
        for (int i = 0; i < N; i++) {
            uint32_t *w = &in[i].op;
            for (int k = 0; k < 4; k++) { seed = seed * 1664525u + 1013904223u; w[k] = (seed >> 16) % (k < 3 ? 4 : 300); }
            answer[i] = plain(&in[i], want);
            refused += answer[i].status; same += in[i].a == in[i].b;
        }
        for (unsigned threads = 0; threads < 3; threads++) { /* 0: in place */
            memcpy(cells, start, sizeof cells);
            for (int i = 0; i < N; i++) {
                job[i].step = &steps[in[i].op]; job[i].in = &in[i];
                if (!threads) job[i].answer = job[i].step->run(&in[i]);
            }
            if (threads) ba_waves(job, N, cells, 8, threads);
            for (int i = 0; i < N; i++) if (memcmp(&job[i].answer, &answer[i], sizeof answer[i])) {
                printf("alias: round %d, step %d (%s %u %u %u), %u threads: answer %u, not %u\n", round, i, job[i].step->name,
                       in[i].a, in[i].b, in[i].n, threads, job[i].answer.reply, answer[i].reply);
                return 1;
            }
            if (memcmp(cells, want, sizeof cells)) return printf("alias: round %d, %u threads: other cells\n", round, threads), 1;
        }
    }
    printf("alias: %d steps agree in place, in waves and in plain code; %u refused, %u with both keys the same\n", N * ROUNDS, refused, same);
    for (volatile int i = 0; i < 2; i++) {
        job[0].step = &cannot[i];
        signal(SIGABRT, stopped);
        if (!setjmp(back)) { static ba_seen seen[8]; ba_plan(job, 1, cells, seen); return 1; }
        printf("alias: waves refuse a step %s\n", cannot[i].name);
    }
    return 0;
}
