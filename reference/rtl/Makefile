# Checks of the hardware reference. `make edges prove` needs only python3 and z3. The rest needs Icarus Verilog 12,
# Verilator 5 and Yosys 0.33 or later.
IVERILOG ?= iverilog
VVP ?= vvp
VERILATOR ?= verilator
YOSYS ?= yosys
PYTHON ?= python3
JUDGE := $(PYTHON) ../../tools/ballarch.py judge --manifest ../../conformance/ledger.json
# Seeded bugs run in parallel, one bench per job.
JOBS ?= $(shell nproc 2>/dev/null || echo 2)
export IVERILOG VVP

ISSUER := rtl/ballarch_issuer.sv
LEDGER := rtl/ballarch_ledger.sv
TB_ISSUER := tb/tb_pkg.sv $(ISSUER) tb/tb_device.sv tb/tb_issuer.sv
TB_LEDGER := $(LEDGER) tb/tb_ledger.sv
LANES := 1 2 3 4 8

.PHONY: all lint params rules sim mutants edges prove clean
all: lint params rules sim mutants edges prove

build:
	@mkdir -p build

lint:
	$(VERILATOR) --lint-only -Wall $(ISSUER)
	@for n in $(LANES); do $(VERILATOR) --lint-only -Wall -GLANES=$$n $(LEDGER) || exit 1; \
	  echo "no warnings: $(LEDGER), LANES=$$n"; done

params: | build
	@./checks/params.sh "$(VERILATOR)" "$(YOSYS)" "$(IVERILOG)" "$(VVP)" build

# $(1): name of the run, $(2): read_verilog options and files, $(3): top module and its parameters
structural = $(YOSYS) -q -p "read_verilog -sv $(2); hierarchy -top $(3); script checks/rules.ys" > build/rules_$(1).log 2>&1
rejected = if $(call structural,$(1),$(2),$(3)); then echo "$(1) passes the structural checks"; exit 1; \
	  elif grep -q 'Assertion failed.*o:\*' build/rules_$(1).log; then echo "$(1) rejected by the structural checks"; \
	  else echo "$(1) fails for another reason:"; grep -m2 ERROR build/rules_$(1).log; exit 1; fi

rules: | build
	@$(call structural,issuer,$(ISSUER),ballarch_issuer) || { grep -m3 ERROR build/rules_issuer.log; exit 1; }
	@echo "ballarch_issuer passes the structural checks"
	@for n in $(LANES); do $(call structural,ledger,$(LEDGER),ballarch_ledger -chparam LANES $$n) \
	  || { grep -m3 ERROR build/rules_ledger.log; exit 1; }; \
	  echo "ballarch_ledger, LANES=$$n, passes the structural checks"; done
	@./checks/fixtures.sh "$(YOSYS)" build
	@$(call rejected,COMB_DISPATCH,-DMUTANT_COMB_DISPATCH $(ISSUER),ballarch_issuer)
	@$(PYTHON) checks/ledger_mutants.py > /dev/null
	@$(call rejected,BEFORE_THE_EDGE,build/ledger_BEFORE_THE_EDGE.sv,ballarch_ledger)

# $(1): name, $(2): files, $(3): top, $(4): iverilog options, $(5): plusargs
bench = $(IVERILOG) -g2012 $(4) -s $(3) -o build/$(1) $(2) && $(VVP) -n build/$(1) $(5) > build/$(1).log; \
	  grep RESULT build/$(1).log; grep -q 'RESULT: PASS' build/$(1).log || { head -20 build/$(1).log; exit 1; }

# The ledger bench writes a trace of its first run, and the judge replays it.
sim: | build
	@$(call bench,tb_issuer,$(TB_ISSUER),tb_issuer)
	@$(call bench,tb_issuer_t5_a3,$(TB_ISSUER),tb_issuer,-Ptb_issuer.TIMEOUT=5 -Ptb_issuer.MAX_ATTEMPTS=3 -Ptb_issuer.RESP_WINDOW=40)
	@$(call bench,tb_issuer_t1_a1_c1,$(TB_ISSUER),tb_issuer,-Ptb_issuer.TIMEOUT=1 -Ptb_issuer.MAX_ATTEMPTS=1 -Ptb_issuer.CMD_W=1 -Ptb_issuer.RESP_WINDOW=7)
	@for n in $(LANES); do $(call bench,tb_ledger_$$n,$(TB_LEDGER),tb_ledger,-Ptb_ledger.LANES=$$n,+trace); \
	  $(JUDGE) build/ledger.trace || exit 1; done

mutants: | build
	@grep -v '^#' checks/issuer_mutants.txt | FILES="$(TB_ISSUER)" xargs -L 1 -P $(JOBS) ./checks/mutant.sh
	@$(PYTHON) checks/ledger_mutants.py | xargs -L 1 -P $(JOBS) ./checks/mutant.sh
	@PLUSARGS=+trace ./checks/mutant.sh NEVER_WAITS tb_ledger 'but the serial program' build/ledger_NEVER_WAITS.sv tb/tb_ledger.sv
	@if $(JUDGE) build/ledger.trace > build/judge.log; then echo "the judge accepts the trace of NEVER_WAITS"; exit 1; fi
	@echo "the judge rejects its trace: $$(tail -n 1 build/judge.log)"

# Steps per clock edge from the equations. After `make sim`, also: the benches counted the same edges.
edges: | build
	@$(PYTHON) checks/edges.py
	@if [ -f build/tb_ledger_1.log ]; then \
	  for n in $(LANES); do grep 'steps in' build/tb_ledger_$$n.log; done > build/edges.sim; \
	  $(PYTHON) checks/edges.py --count $(LANES) | diff - build/edges.sim && echo "the benches counted the same edges"; fi

prove:
	$(PYTHON) formal/lanes.py

clean:
	rm -rf build
