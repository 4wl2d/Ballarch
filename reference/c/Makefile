# `make` builds and checks everything here. `make CC=gcc` or `CC=clang` chooses the compiler, `make -j4` is faster.
CC ?= cc
ifeq ($(shell uname),Darwin)
export SDKROOT ?= $(shell xcrun --show-sdk-path)# for the bare cc of Xcode, if it comes first in PATH
endif
CFLAGS ?= -std=c11 -O2 -Wall -Wextra -Wpedantic -Wshadow -Wstrict-prototypes -Werror
COMPILE = $(CC) $(CFLAGS) -Iinclude
OUT := build
LEDGER := ../../conformance/ledger.in
MUTANTS := $(shell grep -v '|race|' test/mutants.txt | cut -d'|' -f1)
HEADERS := $(wildcard include/*.h *.h firmware/*.h) firmware/machine.c cost.c

.PHONY: all build conformance firmware compile-fail mutants purity sanitize deep cost bench clean
all: build conformance firmware compile-fail purity mutants
build: $(OUT)/ledger $(OUT)/alias $(OUT)/explore $(OUT)/bench

$(OUT)/ledger: ledger.c $(HEADERS)
$(OUT)/alias: test/alias.c $(HEADERS)
$(OUT)/explore: firmware/explore.c $(HEADERS)
$(OUT)/bench: bench.c $(HEADERS)
$(OUT)/%:
	@mkdir -p $(OUT)
	$(COMPILE) $< -o $@ -pthread

# The declarations, answers, cells and traces of both machines against conformance/.
conformance: $(OUT)/ledger $(OUT)/alias
	sh test/ledger.sh $(OUT)/ledger $(OUT)/trace
	$(OUT)/alias

# Every run within a budget of power losses, bad answers and interrupts; then the judge on the traces of some runs.
EXPLORE := 1.2.0 2.0.0 0.2.1 0.0.2 1.0.1
RUNS := 0 300 5000 20000 80000 200000 450000
firmware: $(EXPLORE:%=explore-%) $(OUT)/explore
	$(OUT)/explore damage
	$(OUT)/explore ceilings
	@set -e; $(OUT)/explore manifest > $(OUT)/feeder.json; for r in $(RUNS); do \
	  $(OUT)/explore 1 2 0 $$r > $(OUT)/run.trace; sh test/judge.sh $(OUT)/run.trace $(OUT)/feeder.json; done
explore-%: $(OUT)/explore
	$(OUT)/explore $(subst ., ,$*)

compile-fail:
	@sh test/refused.sh "$(COMPILE)" $(OUT)/refused
purity:
	@sh test/purity.sh "$(COMPILE)" $(OUT)/purity

# Each seeded mistake must make its test fail with the right text.
mutants: $(MUTANTS:%=mutant-%)
	@echo "mutants: all $(words $(MUTANTS)) are caught"
mutant-%:
	@sh test/mutant.sh "$(CC) -std=c11 -O2 -Iinclude" $(OUT)/mutants $*

# On macOS a report with symbols can hang; without them it gives addresses.
SANITIZE := -std=c11 -O1 -g -fno-sanitize-recover=all
sanitize:
	$(MAKE) conformance explore-1.1.0 explore-0.1.1 OUT=$(OUT)/asan CFLAGS="$(SANITIZE) -fsanitize=address,undefined"
	TSAN_OPTIONS=symbolize=0 $(MAKE) conformance OUT=$(OUT)/tsan CFLAGS="$(SANITIZE) -fsanitize=thread"
	@sh test/mutant.sh "$(CC) -std=c11 -O1 -Iinclude" $(OUT)/mutants applied-before-all-have-decided

# Larger budgets: minutes.
deep: explore-1.1.1 explore-2.1.0

# The number of instructions of the same program with declared steps and by hand.
count = printf '%s: ' "$(1)"; for w in ONLY_BY_STEPS ONLY_BY_HAND; do $(1) -std=c11 -Iinclude -D$$w -S -o - cost.c | grep -cE '^[[:space:]]+[a-z]' | tr '\n' ' '; done; echo
cost:
	@mkdir -p $(OUT)
	@echo "instructions with declared steps, and by hand"
	@$(call count,$(CC) -O2); $(call count,$(CC) -Os)
	@if command -v clang > /dev/null; then $(call count,clang --target=thumbv7m-none-eabi -ffreestanding -Os); \
	  clang --target=thumbv7m-none-eabi -ffreestanding -std=c11 -Os -Wall -Werror -Iinclude -c firmware/machine.c -o $(OUT)/machine.o && \
	  echo "firmware/machine.c compiles for a Cortex-M3"; fi
bench: $(OUT)/bench
	@uptime
	$(OUT)/bench $(LEDGER)
	@uptime
clean:
	rm -rf $(OUT)
