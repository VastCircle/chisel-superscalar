ROOT := $(abspath ../..)
OUT ?= $(ROOT)/build/u280-perf-mailbox-test
RTL := $(ROOT)/tools/u280/difftest/U280PerfMailbox.sv

.PHONY: test lint
test:
	mkdir -p $(OUT)
	iverilog -g2012 -Wall -s tb -o $(OUT)/mailbox.vvp $(RTL) tb.sv
	vvp $(OUT)/mailbox.vvp

lint:
	verilator --lint-only -Wall -Wno-DECLFILENAME --top-module U280PerfMailbox $(RTL)
	verilator --lint-only -Wall -Wno-DECLFILENAME --top-module U280PerfMailbox -GLOG_BYTES=8 $(RTL)
	verilator --lint-only -Wall -Wno-DECLFILENAME --top-module U280PerfMailbox -GLOG_BYTES=65536 $(RTL)
