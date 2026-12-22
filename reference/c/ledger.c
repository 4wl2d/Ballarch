/*
 * The conformance program (conformance/README.md) on two machines that share the decisions in bank.h.
 *
 *   ledger serial IN OUT      runs each step in place, one after another
 *   ledger waves  IN OUT N    runs the batch in waves on N threads (waves.h)
 *   ledger coarse IN OUT N    the same, but the plan takes every access for an update (law 3)
 *   ledger manifest           prints the declarations
 *
 * Writes OUT.out and OUT.end, to be compared with the expected files, and OUT.trace for the judge.
 */
#include <stdint.h>
static uint32_t event(const char *what, const void *cell, uint32_t value);
#define BA_EVENT(what, cell, value) event(what, cell, value)
#include "bank.h"
#include "ballarch_json.h"
#include "waves.h"
#include <string.h>

enum { ACCOUNTS = 16, CELLS = 3 * ACCOUNTS, STEPS = 4096 };
static uint32_t cells[CELLS];
BA_PLACE(balance, cells)
BA_PLACE(limit, cells + ACCOUNTS)
BA_PLACE(most, cells + 2 * ACCOUNTS)
BA_RUN(pay)
BA_RUN(give)
BA_RUN(limit)
BA_RUN(look)
BA_RUN(reset)
static const ba_step steps[] = { BA_ENTRY(pay), BA_ENTRY(give), BA_ENTRY(limit), BA_ENTRY(look), BA_ENTRY(reset) }; /* by op */
enum { OPS = sizeof steps / sizeof *steps };
static const ba_kind *const kinds[] = { &bank_balance_info, &bank_limit_info, &bank_most_info };

static request in[STEPS];
static ba_job job[STEPS];
static struct { const char *what; long cell; uint32_t value; } seen[STEPS][8];
static unsigned events[STEPS], now;

/* What a decision did, in order. In a wave the handle leads to a working value of a job, and the job knows the cell. */
static uint32_t event(const char *what, const void *cell, uint32_t value) {
    const uintptr_t inside = (uintptr_t)cell - (uintptr_t)job;
    const unsigned j = inside < sizeof job ? (unsigned)(inside / sizeof *job) : now;
    const uint32_t *place = inside < sizeof job ? job[j].cell[(const uint32_t *)cell - job[j].value] : cell;
    seen[j][events[j]].what = what;
    seen[j][events[j]].cell = place - cells;
    return seen[j][events[j]++].value = value;
}

/* Law 2: with a version of each cell for every step, this would be the number of waves. This machine has one version. */
static unsigned longest_chain_of_waits(unsigned n) {
    unsigned chain[CELLS] = { 0 }, longest = 0;
    for (const ba_job *j = job; j < job + n; j++) {
        unsigned length = 1;
        for (unsigned i = 0; i < j->step->count; i++) {
            const unsigned before = chain[(uint32_t *)j->cell[i] - cells];
            if (ba_sees(j->access[j->slot[i]]) && before + 1 > length) length = before + 1;
        }
        for (unsigned i = 0; i < j->step->count; i++) {
            unsigned *c = &chain[(uint32_t *)j->cell[i] - cells];
            if (ba_changes(j->access[j->slot[i]]) && length > *c) *c = length;
        }
        if (length > longest) longest = length;
    }
    return longest;
}

static FILE *file(const char *name, const char *end, const char *mode) {
    char path[512];
    snprintf(path, sizeof path, "%s%s", name, end);
    FILE *f = fopen(path, mode);
    if (!f) { perror(path); exit(2); }
    return f;
}

static void report(const char *out, unsigned n) {
    static const char *const why[] = { "", "limit", "funds" };
    FILE *answers = file(out, ".out", "w"), *end = file(out, ".end", "w"), *trace = file(out, ".trace", "w");
    fprintf(trace, "{\"start\":{\"defaults\":{\"bank.balance\":1000,\"bank.limit\":500,\"bank.most\":0},\"cells\":{},\"calls\":[]}}\n");
    for (unsigned j = 0; j < n; j++) {
        const ba_answer a = job[j].answer;
        fprintf(answers, "%u %u\n", a.status, a.reply);
        fprintf(trace, "{\"step\":\"bank.%s\",\"do\":[", steps[in[j].op].name);
        for (unsigned e = 0; e < events[j]; e++)
            fprintf(trace, "%s[\"%s\",\"bank.%s[%ld]\",%u]", e ? "," : "", seen[j][e].what,
                    kinds[seen[j][e].cell / ACCOUNTS]->name, seen[j][e].cell % ACCOUNTS, seen[j][e].value);
        if (a.status) fprintf(trace, "],\"refused\":\"%s\"}\n", why[a.status]);
        else fprintf(trace, "],\"reply\":%u}\n", a.reply);
    }
    fprintf(trace, "{\"commit\":1}\n{\"cells\":{");
    const char *comma = "";
    for (unsigned c = 0; c < CELLS; c++) {
        fprintf(end, "%s%u", c ? " " : "", cells[c]);
        if (cells[c] == kinds[c / ACCOUNTS]->initial) continue;
        fprintf(trace, "%s\"bank.%s[%u]\":%u", comma, kinds[c / ACCOUNTS]->name, c % ACCOUNTS, cells[c]);
        comma = ",";
    }
    fprintf(end, "\n");
    fprintf(trace, "}}\n");
    if (fclose(answers) | fclose(end) | fclose(trace)) { perror(out); exit(2); }
}

int main(int argc, char **argv) {
    if (argc == 2 && !strcmp(argv[1], "manifest")) return ba_json(steps, OPS), 0;
    const bool serial = argc == 4 && !strcmp(argv[1], "serial");
    ba_coarse = argc == 5 && !strcmp(argv[1], "coarse");
    if (!serial && !ba_coarse && !(argc == 5 && !strcmp(argv[1], "waves")))
        return fprintf(stderr, "usage: ledger serial IN OUT | waves IN OUT THREADS | coarse IN OUT THREADS | manifest\n"), 2;
    unsigned n = 0;
    FILE *f = file(argv[2], "", "r");
    while (n < STEPS && fscanf(f, "%u %u %u %u", &in[n].op, &in[n].a, &in[n].b, &in[n].n) == 4) {
        if (in[n].op >= OPS || in[n].a >= ACCOUNTS || in[n].b >= ACCOUNTS)
            return fprintf(stderr, "ledger: line %u is not a step of the program\n", n + 1), 2;
        n++;
    }
    fclose(f);
    for (unsigned c = 0; c < CELLS; c++) cells[c] = (uint32_t)kinds[c / ACCOUNTS]->initial;
    if (serial) {
        for (now = 0; now < n; now++) job[now].answer = steps[in[now].op].run(&in[now]);
        printf("serial: %u steps\n", n);
    } else {
        for (unsigned j = 0; j < n; j++) job[j].step = &steps[in[j].op], job[j].in = &in[j];
        const unsigned threads = (unsigned)atoi(argv[4]);
        const unsigned count = ba_waves(job, n, cells, CELLS, threads ? threads : 1);
        printf("%s: %u steps in %u waves on %u threads; the longest chain of waits is %u\n", argv[1], n, count, threads,
               longest_chain_of_waits(n));
    }
    report(argv[3], n);
    return 0;
}
