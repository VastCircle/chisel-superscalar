TOPLEVEL_LANG = verilog
SIM ?= verilator

REPO_ROOT := $(abspath ../..)
RTL := $(REPO_ROOT)/generated/dcache/NonBlockingDCache.sv

TOPLEVEL = NonBlockingDCache
MODULE = test_dcache
VERILOG_SOURCES = $(RTL)
COVERAGE_DIR ?= coverage
COVERAGE_STAMP := $(COVERAGE_DIR)/.dir

export COCOTB_REDUCED_LOG_FMT = 1
export DCACHE_COVERAGE_DIR = $(abspath $(COVERAGE_DIR))

.DEFAULT_GOAL := sim

COMPILE_ARGS += --coverage
COMPILE_ARGS += --trace
COMPILE_ARGS += --timing
COMPILE_ARGS += -Wno-WIDTHTRUNC
COMPILE_ARGS += -Wno-WIDTHEXPAND
COMPILE_ARGS += -Wno-UNUSEDSIGNAL
COMPILE_ARGS += -Wno-UNOPTFLAT

.PHONY: clean coverage coverage-report

CUSTOM_SIM_DEPS += $(COVERAGE_STAMP)

$(RTL): $(REPO_ROOT)/src/main/scala/superscalar/lsu/dcache/GenerateDCacheCocotbVerilog.scala
	cd $(REPO_ROOT) && mill superscalar.runMain superscalar.lsu.dcache.GenerateDCacheCocotbVerilog

$(COVERAGE_STAMP):
	mkdir -p $(COVERAGE_DIR)
	touch $(COVERAGE_STAMP)

coverage: sim coverage-report

coverage-report:
	@if [ -f coverage.dat ]; then \
		mv -f coverage.dat $(COVERAGE_DIR)/verilator_coverage.dat; \
	fi
	@if [ -f $(COVERAGE_DIR)/verilator_coverage.dat ]; then \
		verilator_coverage --write-info $(COVERAGE_DIR)/rtl_coverage.info $(COVERAGE_DIR)/verilator_coverage.dat; \
	fi

clean::
	rm -rf sim_build __pycache__ results.xml dump.vcd *.fst $(COVERAGE_DIR) coverage.dat

include $(shell cocotb-config --makefiles)/Makefile.sim
