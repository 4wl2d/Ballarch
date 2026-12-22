/*
 * A machine that runs a batch on several threads. It knows nothing of the program except the footprints: `plan` turns
 * the table of section 4.1 into waves, all steps of a wave decide at the same time on the cells as they are when the
 * wave starts, and their changes are then applied in commit order, which is the order of the batch. Cells are 32-bit.
 */
#include "ballarch.h"
#include <pthread.h>
#include <sched.h>
#include <stdatomic.h>
#include <stdlib.h>

enum { BA_LINES = 4 }; /* the longest footprint */

typedef struct {
    const ba_step *step;
    const void *in;
    void *cell[BA_LINES];
    ba_access access[BA_LINES]; /* combined, for the first line that names a cell */
    unsigned char slot[BA_LINES]; /* that first line: lines on one cell share one working value */
    uint32_t value[BA_LINES];
    bool did[BA_LINES];
    unsigned wave;
    ba_answer answer;
} ba_job;

typedef struct { unsigned of[4]; } ba_seen; /* per cell: the last wave with each access */

static bool ba_coarse; /* for a test of law 3: take every access for an update */

/* Gives every step the first wave that respects its waits and orders. Returns the number of waves. */
static unsigned ba_plan(ba_job *job, unsigned n, const uint32_t *base, ba_seen *last) {
    unsigned waves = 0;
    for (ba_job *j = job; j < job + n; j++) {
        if (j->step->count > BA_LINES) abort(); /* raise BA_LINES */
        j->step->cells(j->in, j->cell);
        for (unsigned i = 0; i < j->step->count; i++) {
            if (j->step->touches[i].access == ba_is_calls) abort(); /* needs a machine that sends */
            const ba_access a = ba_coarse ? ba_is_update : j->step->touches[i].access;
            unsigned s = 0;
            while (j->cell[s] != j->cell[i]) s++;
            j->slot[i] = (unsigned char)s;
            j->access[s] = s == i ? a : ba_both(j->access[s], a);
        }
        j->wave = 1;
        for (unsigned i = 0; i < j->step->count; i++) {
            if (j->slot[i] != i) continue;
            const ba_seen *before = &last[(uint32_t *)j->cell[i] - base];
            for (int a = ba_is_read; a <= ba_is_update; a++) {
                const ba_relation r = ba_before((ba_access)a, j->access[i]);
                if (r != BA_FREE && before->of[a] + (r == BA_WAIT) > j->wave) j->wave = before->of[a] + (r == BA_WAIT);
            }
        }
        for (unsigned i = 0; i < j->step->count; i++) {
            unsigned *w = &last[(uint32_t *)j->cell[i] - base].of[j->access[j->slot[i]]];
            if (j->wave > *w) *w = j->wave;
        }
        if (j->wave > waves) waves = j->wave;
    }
    return waves;
}

static void ba_decide(ba_job *j) {
    void *at[BA_LINES];
    for (unsigned i = 0; i < j->step->count; i++) {
        const unsigned s = j->slot[i];
        if (s == i) j->value[i] = ba_sees(j->access[i]) ? *(uint32_t *)j->cell[i] : 0;
        at[i] = &j->value[s];
        j->did[i] = false;
    }
    j->answer = j->step->on(j->in, at, j->did);
    for (unsigned i = 0; i < j->step->count; i++) if (j->did[i]) j->did[j->slot[i]] = true;
}

static void ba_apply(const ba_job *j) {
    if (j->answer.status) return;
    for (unsigned i = 0; i < j->step->count; i++) {
        if (j->slot[i] != i || !j->did[i]) continue;
        if (j->access[i] == ba_is_merge) j->step->touches[i].kind->apply(j->cell[i], &j->value[i]);
        else *(uint32_t *)j->cell[i] = j->value[i];
    }
}

typedef struct {
    ba_job **order;   /* sorted by wave, and by commit order within a wave */
    unsigned *start;  /* where each wave begins */
    unsigned waves, threads;
    atomic_uint next, at_barrier, turn;
} ba_batch;

static void ba_barrier(ba_batch *b) {
    const unsigned turn = atomic_load(&b->turn);
    if (atomic_fetch_add(&b->at_barrier, 1) + 1 == b->threads) {
        atomic_store(&b->at_barrier, 0);
        atomic_store(&b->turn, turn + 1);
    } else while (atomic_load(&b->turn) == turn) sched_yield();
}

static void *ba_worker(void *p) {
    ba_batch *b = p;
    const unsigned me = atomic_fetch_add(&b->next, 1);
    for (unsigned w = 0; w < b->waves; w++) {
        const unsigned from = b->start[w], size = b->start[w + 1] - from;
        const bool alone = size < b->threads; /* a small wave is not worth two barriers: the first worker takes all of it */
        if (alone && me != 0) continue;
        const unsigned first = alone ? 0 : size * me / b->threads, end = alone ? size : size * (me + 1) / b->threads;
        if (!alone) ba_barrier(b);
        for (unsigned i = from + first; i < from + end; i++) ba_decide(b->order[i]);
        if (!alone) ba_barrier(b);
        if (me == 0) for (unsigned i = from; i < from + size; i++) ba_apply(b->order[i]);
    }
    return NULL;
}

/* Runs the batch. `base` is the array that holds all cells, `count` their number. Returns the number of waves. */
static unsigned ba_waves(ba_job *job, unsigned n, const uint32_t *base, unsigned count, unsigned threads) {
    ba_seen *last = calloc(count, sizeof *last);
    ba_batch b = { .waves = ba_plan(job, n, base, last), .threads = threads };
    b.order = malloc(n * sizeof *b.order);
    b.start = calloc(b.waves + 2, sizeof *b.start);
    for (unsigned i = 0; i < n; i++) b.start[job[i].wave + 1]++;
    for (unsigned w = 1; w <= b.waves + 1; w++) b.start[w] += b.start[w - 1];
    for (unsigned i = 0; i < n; i++) b.order[b.start[job[i].wave]++] = &job[i];
    pthread_t *thread = malloc(threads * sizeof *thread);
    for (unsigned t = 1; t < threads; t++) if (pthread_create(&thread[t], NULL, ba_worker, &b)) abort();
    ba_worker(&b);
    for (unsigned t = 1; t < threads; t++) pthread_join(thread[t], NULL);
    free(last); free(b.order); free(b.start); free(thread);
    return b.waves;
}
