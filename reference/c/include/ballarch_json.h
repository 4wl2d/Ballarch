/* Prints what modules declare as JSON, in the format that tools/ballarch.py reads. */
#include "ballarch.h"
#include <stdio.h>

static void ba_json_cells(const ba_step *step, unsigned steps) {
    const ba_kind *done[64];
    unsigned n = 0;
    for (const ba_step *s = step; s < step + steps; s++) for (unsigned i = 0; i < s->count; i++) {
        const ba_kind *k = s->touches[i].kind;
        unsigned d = 0;
        while (d < n && done[d] != k) d++;
        if (d < n || s->touches[i].access == ba_is_calls) continue;
        printf("%s{\"name\":\"%s.%s\",\"key\":\"unsigned\",\"value\":\"%s\",\"default\":%llu,\"durable\":%s,\"merge\":%s%s%s,\"repeats\":%s}",
               n ? ",\n  " : "", k->module, k->name, k->type, (unsigned long long)k->initial, k->durable ? "true" : "false",
               k->merge ? "\"" : "", k->merge ? k->merge : "null", k->merge ? "\"" : "",
               k->repeats ? "true" : "false");
        done[n++] = k;
    }
}

/* One module: a table of steps made with BA_ENTRY. */
static void ba_json(const ba_step *step, unsigned steps) {
    static const char *const access[] = { "read", "set", "merge", "update" };
    printf("{\"modules\":[\n{\"name\":\"%s\",\"uses\":[],\n \"cells\":[", step->module);
    ba_json_cells(step, steps);
    printf("],\n \"steps\":[");
    for (const ba_step *s = step; s < step + steps; s++) {
        printf("%s{\"name\":\"%s.%s\",\"role\":\"plain\",\"of\":null,\"touches\":[", s == step ? "" : ",\n  ", s->module, s->name);
        for (int calls = 0; calls < 2; calls++) {
            const char *comma = "";
            for (const ba_touch *t = s->touches; t < s->touches + s->count; t++) {
                if ((t->access == ba_is_calls) != calls) continue;
                const ba_kind *k = t->kind;
                if (!calls) printf("%s{\"cells\":\"%s.%s\",\"access\":\"%s\"}", comma, k->module, k->name, access[t->access]);
                else printf("%s{\"port\":\"%s\",\"access\":\"%s\",\"repeats\":%s,\"keyFor\":0,\"linger\":%u,\"lookup\":false,\"then\":\"%s.%s\"}", comma,
                            k->name, access[k->access], k->repeats ? "true" : "false", (unsigned)k->linger_ms, s->module, t->key);
                comma = ",";
            }
            printf(calls ? "]" : "],\"includes\":[],\"calls\":[");
        }
        printf(",\"later\":[]}");
    }
    printf("]}\n]}\n");
}
