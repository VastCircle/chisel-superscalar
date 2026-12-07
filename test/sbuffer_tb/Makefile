ROOT := $(abspath ../..)
COLLATERAL ?= $(ROOT)/build/soc/collateral
CORE_CONFIG ?= baseline
TSMC28_ROOT ?= $(COLLATERAL)/tsmc28-superscalar-sram-$(CORE_CONFIG)
BUILD_DIR ?= $(ROOT)/build/sbuffer-replay-test
VCS ?= vcs
VCS_HOME ?= $(abspath $(dir $(shell command -v $(VCS)))/..)

.PHONY: test generate compile

# Generate current RTL plus the TSMC28 wrappers/models before the standalone run.
generate:
	$(MAKE) -C $(ROOT) soc-sim-collateral STORAGE=sram SOC_COLLATERAL_SRAM_TECH=tsmc28 CORE_CONFIG=$(CORE_CONFIG)

compile:
	@test -f $(COLLATERAL)/SBuffer.sv || { echo 'Run make generate first'; exit 1; }
	@mkdir -p $(BUILD_DIR)/scratch
	cd $(BUILD_DIR) && env -u CPATH -u C_INCLUDE_PATH -u CPLUS_INCLUDE_PATH \
		PATH="/usr/local/bin:/usr/bin:$(PATH)" \
		TMPDIR=$(BUILD_DIR)/scratch VCS_HOME=$(VCS_HOME) $(VCS) \
		-full64 -sverilog -timescale=1ns/1ps -top SBufferReplayTest \
		-hsopt=off -cc /usr/bin/gcc -cpp /usr/bin/g++ +define+UNIT_DELAY +define+no_warning \
		$(ROOT)/test/sbuffer_tb/SBufferReplayTest.sv \
		$(COLLATERAL)/SBuffer.sv $(COLLATERAL)/SBufferData.sv \
		$(COLLATERAL)/data_evict.sv $(COLLATERAL)/data_fwd_active_0.sv \
		$(COLLATERAL)/data_fwd_inflight_0.sv \
		$(COLLATERAL)/soc.mems.tsmc28.v $(TSMC28_ROOT)/integration/custom_mems.v \
		-F $(TSMC28_ROOT)/integration/tt.v.f \
		$(ROOT)/sim/tsmc28_superscalar_fault_sanitize.sv \
		-o $(BUILD_DIR)/simv -Mdir=$(BUILD_DIR)/csrc -l compile.log

test: compile
	cd $(BUILD_DIR) && ./simv +notimingcheck -l run.log
