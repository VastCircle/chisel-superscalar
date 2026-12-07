# Makefile for Chisel Superscalar Processor

SBT = sbt
CHISEL_FLAGS = 
NOOP_HOME ?= $(CURDIR)
STORAGE ?= reg
CORE_CONFIG ?= baseline
VCS_HOME ?= $(shell vcs_path=$$(command -v vcs 2>/dev/null || true); if [ -n "$$vcs_path" ]; then dirname "$$(dirname "$$(readlink -f "$$vcs_path")")"; fi)
VCS ?= $(if $(VCS_HOME),$(VCS_HOME)/bin/vcs,vcs)
# Do not let CPATH-style host include paths mix the Chipyard conda sysroot
# with the host glibc headers during VCS's generated C++ build.
VCS_CLEAN_ENV = env -u CPATH -u C_INCLUDE_PATH -u CPLUS_INCLUDE_PATH -u OBJC_INCLUDE_PATH PATH="/usr/local/bin:/usr/bin:$(PATH)"
EMU ?= $(CURDIR)/build/verilator-compile/emu
SOC_EMU ?= $(CURDIR)/build/soc/build/verilator-compile/emu
SOC_VCS ?= $(CURDIR)/build/soc/build/simv
# Prefer the shared NEMU build.  The regular xs-env/NEMU build may be a
# PIE-style executable with a .so suffix, which dlopen rejects even though
# the file exists.  Keep the repository-local link as a fallback for setups
# that do not provide the shared build.
REF_SO ?= $(or $(wildcard $(abspath $(CURDIR)/../xs-env/NEMU/build-shared/riscv64-nemu-interpreter-so)),$(CURDIR)/riscv64-nemu-interpreter-so)
BOOTROM_DIR ?= $(CURDIR)/bootrom
BOOTROM_IMG ?= $(BOOTROM_DIR)/bootrom.img
SOC_COLLATERAL_DIR ?= $(CURDIR)/build/soc/collateral
SOC_COLLATERAL_FILELIST ?= $(SOC_COLLATERAL_DIR)/filelist.f
SOC_COLLATERAL_MEM_CONF ?= $(SOC_COLLATERAL_DIR)/seq_mems.conf
SOC_COLLATERAL_MACRO_V ?= $(SOC_COLLATERAL_DIR)/soc.mems.v
SOC_COLLATERAL_MACRO_FIR ?= $(SOC_COLLATERAL_DIR)/soc.mems.fir
SOC_COLLATERAL_TSMC28_MACRO_V ?= $(SOC_COLLATERAL_DIR)/soc.mems.tsmc28.v
SOC_COLLATERAL_TSMC28_MACRO_FIR ?= $(SOC_COLLATERAL_DIR)/soc.mems.tsmc28.fir
SOC_COLLATERAL_DIFF_FILELIST ?= $(SOC_COLLATERAL_DIR)/difftest.f
SOC_COLLATERAL_VCS_DIFF_FILELIST ?= $(SOC_COLLATERAL_DIR)/vcs.f
SOC_COLLATERAL_BUILD_DIR ?= $(CURDIR)/build/soc/collateral-build
SOC_COLLATERAL_EMU ?= $(SOC_COLLATERAL_BUILD_DIR)/emu
SOC_COLLATERAL_VCS ?= $(SOC_COLLATERAL_BUILD_DIR)/simv
SOC_COLLATERAL_EMU_CONFIG_STAMP ?= $(SOC_COLLATERAL_EMU).config
SOC_COLLATERAL_VCS_CONFIG_STAMP ?= $(SOC_COLLATERAL_BUILD_DIR)/simv.config
SOC_COLLATERAL_SRAM_TECH ?= behavioral
SOC_COLLATERAL_TSMC28_GENERATED_ROOT ?= $(CURDIR)/build/soc/collateral/tsmc28-superscalar-sram-$(CORE_CONFIG)
SOC_COLLATERAL_TSMC28_ROOT ?= $(SOC_COLLATERAL_TSMC28_GENERATED_ROOT)
SOC_COLLATERAL_TSMC28_MDF ?= $(SOC_COLLATERAL_TSMC28_ROOT)/superscalar_sram_library.mdf.json
SOC_COLLATERAL_TSMC28_VCS_MODEL_FILELIST ?= $(SOC_COLLATERAL_TSMC28_ROOT)/integration/tt.v.f
SOC_COLLATERAL_TSMC28_VCS_SANITIZER ?= $(CURDIR)/sim/tsmc28_superscalar_fault_sanitize.sv
SOC_COLLATERAL_TSMC28_CUSTOM_WRAPPER_V ?= $(SOC_COLLATERAL_TSMC28_ROOT)/integration/custom_mems.v
SOC_COLLATERAL_TSMC28_MACRO_ARGS ?= --library $(SOC_COLLATERAL_TSMC28_MDF)
SOC_COLLATERAL_MACRO_MODE ?= synflops
SOC_COLLATERAL_MACRO_ARGS ?=
ifeq ($(SOC_COLLATERAL_SRAM_TECH),tsmc28)
SOC_COLLATERAL_VCS_SRAM_MODEL_FILELIST ?= $(SOC_COLLATERAL_TSMC28_VCS_MODEL_FILELIST)
else ifeq ($(SOC_COLLATERAL_SRAM_TECH),behavioral)
SOC_COLLATERAL_VCS_SRAM_MODEL_FILELIST ?=
else
$(error Unsupported SOC_COLLATERAL_SRAM_TECH '$(SOC_COLLATERAL_SRAM_TECH)'; use behavioral or tsmc28)
endif
SOC_COLLATERAL_SRAM_MODEL ?=
SOC_COLLATERAL_VCS_SRAM_MODEL_FILELIST ?=
SOC_COLLATERAL_SIM_DEFINES ?= +define+UNIT_DELAY +define+no_warning
# Keep the collateral source list explicit when invoking difftest.  The
# difftest Makefile appends RTL_INCLUDE to SIM_VFLAGS, but a command-line
# SIM_VFLAGS assignment replaces that value, including +define+DIFFTEST.
# Include the define and filelist so DPI callbacks and all split RTL are enabled.
SOC_COLLATERAL_SIM_FLAGS ?= +define+DIFFTEST $(SOC_COLLATERAL_SIM_DEFINES) -Wno-fatal -F $(SOC_COLLATERAL_DIFF_FILELIST)
SOC_COLLATERAL_VCS_SIM_FLAGS ?= +define+DIFFTEST $(SOC_COLLATERAL_SIM_DEFINES) -F $(SOC_COLLATERAL_VCS_DIFF_FILELIST)
TAPEOUT_CLASSPATH ?= $(CURDIR)/generators/chipyard/.classpath_cache/tapeout.jar
SOC_COLLATERAL_VERILATOR ?= verilator
SOC_COLLATERAL_LINT_ARGS ?= -Wno-fatal
DIFFTEST_MAX_CYCLES ?= 10000000
DIFFTEST_WAVE_PATH ?= $(CURDIR)/build/latest.fst
SOC_DIFFTEST_WAVE_PATH ?= $(CURDIR)/build/soc/build/latest.fst
EMU_TRACE ?= fst
DIFFTEST_EMU_ARGS ?=
WITH_DRAMSIM3 ?= 0
DRAMSIM3_HOME ?=
SOC_DIFFTEST_CONFIG ?= B
SOC_UART_SIM_ARGS ?= +uart_tx=0
SOC_DTS_OUT_DIR ?= $(CURDIR)/build/soc/dts
SOC_DTS_TOP ?= superscalar.system.ExampleSuperscalarSystem
SOC_DTS_CONFIG ?= superscalar.system.SuperscalarBringupConfig
SOC_DTS_FILE ?= $(SOC_DTS_OUT_DIR)/$(SOC_DTS_CONFIG).dts
SOC_DTB_FILE ?= $(SOC_DTS_OUT_DIR)/$(SOC_DTS_CONFIG).dtb
RISCV_TEST_DIR ?= $(CURDIR)/workload/riscv-tests/isa
RISCV_TEST_OUT_DIR ?= $(CURDIR)/build/riscv-tests
SOC_RISCV_TEST_OUT_DIR ?= $(CURDIR)/build/soc/riscv-tests
SOC_VCS_RISCV_TEST_OUT_DIR ?= $(CURDIR)/build/soc/riscv-tests-vcs
SOC_COLLATERAL_RISCV_TEST_OUT_DIR ?= $(CURDIR)/build/soc/riscv-tests-collateral
SOC_COLLATERAL_VCS_RISCV_TEST_OUT_DIR ?= $(CURDIR)/build/soc/riscv-tests-collateral-vcs
SOC_EMU_CONFIG_STAMP ?= $(SOC_EMU).config
SOC_DRAMSIM3_HOME_KEY := $(if $(DRAMSIM3_HOME),$(abspath $(DRAMSIM3_HOME)),)
SOC_DRAMSIM3_GENERATOR_ARG := $(if $(filter 1,$(WITH_DRAMSIM3)),--with-dramsim3,)
ifeq ($(WITH_DRAMSIM3),1)
ifndef DRAMSIM3_HOME
$(error WITH_DRAMSIM3=1 requires DRAMSIM3_HOME=/path/to/DRAMsim3)
endif
endif
RISCV_TEST_MAX_CYCLES ?= 500000
SOC_VCS_TEST_MAX_CYCLES ?= $(RISCV_TEST_MAX_CYCLES)
SOC_VCS_DIFF ?= 0
SOC_VCS_REF_SO ?= $(REF_SO)
SOC_VCS_EXTRA_ARGS ?=
SOC_COLLATERAL_VCS_DIFF ?= 1
SOC_COLLATERAL_VCS_REF_SO ?= $(or $(wildcard $(abspath $(CURDIR)/../xs-env/NEMU/build-shared/riscv64-nemu-interpreter-so)),$(REF_SO))
SOC_COLLATERAL_VCS_TEST_MAX_CYCLES ?= $(SOC_VCS_TEST_MAX_CYCLES)
ifeq ($(SOC_COLLATERAL_SRAM_TECH),tsmc28)
# TSMC functional models enforce pin timing checks by default; those checks
# are not meaningful in zero-delay Difftest and can notifier-corrupt read data.
SOC_COLLATERAL_VCS_EXTRA_ARGS ?= +notimingcheck
else
SOC_COLLATERAL_VCS_EXTRA_ARGS ?=
endif
RISCV_TEST_ERROR_GROUP ?= rv64
LINUX_WORKDIR ?= $(CURDIR)/workload/linux-6.6.0-superscalar
LINUX_CONFIG_FRAGMENT ?= $(CURDIR)/workload/linux_superscalar.fragment
LINUX_CROSS_COMPILE ?= riscv64-linux-gnu-
LINUX_IMAGE ?= $(LINUX_WORKDIR)/arch/riscv/boot/Image
OPENSBI_WORKDIR ?= $(CURDIR)/workload/opensbi
OPENSBI_PLATFORM ?= generic
OPENSBI_CROSS_COMPILE ?= riscv64-linux-gnu-
OPENSBI_RISCV_XLEN ?= 64
OPENSBI_RISCV_ISA ?= rv64ima
OPENSBI_PAYLOAD ?= $(OPENSBI_WORKDIR)/build/platform/$(OPENSBI_PLATFORM)/firmware/fw_payload.bin

define find_riscv_tests
$(shell find $(RISCV_TEST_DIR) -maxdepth 1 -type f -name '$(1)-*' ! -name '*.dump' | sort)
endef

RV64UI_TESTS := $(call find_riscv_tests,rv64ui)
RV64UM_TESTS := $(call find_riscv_tests,rv64um)

.PHONY: all compile test verilog clean help sim sim-run sim-clean \
			bootrom bootrom-clean \
		 emu emu-run emu-run-debug vcs-emu vcs-clean soc-sim-verilog soc-sim-collateral-rtl soc-sim-collateral-macros soc-sim-collateral soc-sim-collateral-lint soc-sim-collateral-clean soc-tsmc28-sram-library soc-collateral-emu soc-collateral-emu-config-check soc-collateral-emu-run soc-collateral-vcs-emu soc-collateral-vcs-run soc-collateral-vcs-riscv-test-rv64ui soc-collateral-vcs-riscv-test-rv64um soc-collateral-vcs-riscv-test-rv64 soc-collateral-vcs-riscv-test-errors soc-collateral-clean soc-dts soc-emu soc-vcs-emu soc-vcs-clean soc-emu-config-check soc-emu-p2e soc-emu-run soc-emu-run-debug \
		riscv-test-rv64ui riscv-test-rv64um riscv-test-rv64 riscv-test-errors \
		soc-riscv-test-rv64ui soc-riscv-test-rv64um soc-riscv-test-rv64 soc-riscv-test-errors \
		soc-collateral-riscv-test-rv64ui soc-collateral-riscv-test-rv64um soc-collateral-riscv-test-rv64 soc-collateral-riscv-test-errors \
		soc-vcs-riscv-test-errors \
		linux-image opensbi-payload linux-payload \
		chipyard-sync FORCE \
		chipyard-compile chipyard-verilog chipyard-sim chipyard-run \
		chipyard-run-fast chipyard-run-debug

FORCE:

$(BOOTROM_IMG): $(BOOTROM_DIR)/bootrom.S $(BOOTROM_DIR)/linker.ld $(BOOTROM_DIR)/Makefile
	@$(MAKE) -C $(BOOTROM_DIR)

bootrom: $(BOOTROM_IMG)

bootrom-clean:
	@$(MAKE) -C $(BOOTROM_DIR) clean

define run_riscv_group
	@mkdir -p "$(RISCV_TEST_OUT_DIR)/logs"
	@[ -x "$(EMU)" ] || { echo "缺少仿真器: $(EMU)"; echo "请先执行 make emu"; exit 2; }
	@[ -f "$(REF_SO)" ] || { echo "缺少参考模型: $(REF_SO)"; exit 2; }
	@[ -d "$(RISCV_TEST_DIR)" ] || { echo "缺少测试目录: $(RISCV_TEST_DIR)"; exit 2; }
	@set +e; \
	group="$(1)"; \
	tests='$(strip $(2))'; \
	fail_list="$(RISCV_TEST_OUT_DIR)/$$group.fail"; \
	summary="$(RISCV_TEST_OUT_DIR)/$$group.summary"; \
	total=0; \
	failed=0; \
	if [ -z "$$tests" ]; then \
		echo "在 $(RISCV_TEST_DIR) 下没有找到 $$group 测试"; \
		exit 2; \
	fi; \
	: > "$$fail_list"; \
	: > "$$summary"; \
	for test in $$tests; do \
		total=$$((total + 1)); \
		name=$$(basename "$$test"); \
		log="$(RISCV_TEST_OUT_DIR)/logs/$$name.log"; \
		printf '[%03d] %s\n' "$$total" "$$name"; \
		"$(EMU)" -C "$(RISCV_TEST_MAX_CYCLES)" -i "$$test" --diff "$(REF_SO)" >"$$log" 2>&1; \
		status=$$?; \
		if [ $$status -eq 0 ] && grep -q "HIT GOOD TRAP" "$$log"; then \
			printf 'PASS %s\n' "$$name" >> "$$summary"; \
		else \
			failed=$$((failed + 1)); \
			reason=$$(grep -m1 -E 'different at pc|HIT BAD TRAP|ABORT at pc|Assertion|Segmentation fault|max cycles|panic' "$$log" || true); \
			if [ -z "$$reason" ]; then \
				reason="exit=$$status"; \
			fi; \
			line="FAIL $$name | exit=$$status | $$reason"; \
			printf '%s\n' "$$line" | tee -a "$$fail_list"; \
			printf '%s\n' "$$line" >> "$$summary"; \
		fi; \
	done; \
	printf 'TOTAL=%s\nFAILED=%s\n' "$$total" "$$failed" | tee -a "$$summary"; \
	if [ $$failed -ne 0 ]; then \
		echo "失败列表: $$fail_list"; \
		exit 1; \
	fi; \
	echo "全部通过，汇总: $$summary"
endef

# Run a riscv-test group with the native SoC VCS simulator.  VCS runs default
# without a reference model because the available NEMU shared object may not
# match the generated RTL; set SOC_VCS_DIFF=1 to enable +diff explicitly.
define run_vcs_riscv_group
	@mkdir -p "$(SOC_VCS_RISCV_TEST_OUT_DIR)/logs"
	@[ -x "$(SOC_VCS)" ] || { echo "缺少 VCS 仿真器: $(SOC_VCS)"; echo "请先执行 make soc-vcs-emu"; exit 2; }
	@[ -d "$(RISCV_TEST_DIR)" ] || { echo "缺少测试目录: $(RISCV_TEST_DIR)"; exit 2; }
	@if [ "$(SOC_VCS_DIFF)" = "1" ] && [ ! -f "$(SOC_VCS_REF_SO)" ]; then \
		echo "缺少参考模型: $(SOC_VCS_REF_SO)"; exit 2; \
	fi
	@set +e; \
	group="$(1)"; \
	tests='$(strip $(2))'; \
	fail_list="$(SOC_VCS_RISCV_TEST_OUT_DIR)/$$group.fail"; \
	summary="$(SOC_VCS_RISCV_TEST_OUT_DIR)/$$group.summary"; \
	total=0; \
	failed=0; \
	if [ -z "$$tests" ]; then \
		echo "在 $(RISCV_TEST_DIR) 下没有找到 $$group 测试"; exit 2; \
	fi; \
	: > "$$fail_list"; \
	: > "$$summary"; \
	for test in $$tests; do \
		total=$$((total + 1)); \
		name=$$(basename "$$test"); \
		log="$(SOC_VCS_RISCV_TEST_OUT_DIR)/logs/$$name.log"; \
		printf '[%03d] %s\n' "$$total" "$$name"; \
		if [ "$(SOC_VCS_DIFF)" = "1" ]; then \
			"$(SOC_VCS)" +workload="$$test" +diff="$(SOC_VCS_REF_SO)" \
				+max-cycles=$(SOC_VCS_TEST_MAX_CYCLES) $(SOC_VCS_EXTRA_ARGS) >"$$log" 2>&1; \
		else \
			"$(SOC_VCS)" +workload="$$test" +no-diff \
				+max-cycles=$(SOC_VCS_TEST_MAX_CYCLES) $(SOC_VCS_EXTRA_ARGS) >"$$log" 2>&1; \
		fi; \
		status=$$?; \
		if [ $$status -eq 0 ] && grep -q "HIT GOOD TRAP" "$$log"; then \
			printf 'PASS %s\n' "$$name" >> "$$summary"; \
		else \
			failed=$$((failed + 1)); \
			reason=$$(grep -m1 -E 'different at pc|HIT BAD TRAP|ABORT at pc|Assertion|Segmentation fault|EXCEEDED MAX CYCLE|cannot dynamically load|panic' "$$log" || true); \
			if [ -z "$$reason" ]; then reason="exit=$$status"; fi; \
			line="FAIL $$name | exit=$$status | $$reason"; \
			printf '%s\n' "$$line" | tee -a "$$fail_list"; \
			printf '%s\n' "$$line" >> "$$summary"; \
		fi; \
	done; \
	printf 'TOTAL=%s\nFAILED=%s\n' "$$total" "$$failed" | tee -a "$$summary"; \
	if [ $$failed -ne 0 ]; then \
		echo "失败列表: $$fail_list"; exit 1; \
	fi; \
	echo "全部通过，汇总: $$summary"
endef

all: compile

# 编译 Chisel 代码
compile:
	$(SBT) compile

# 运行测试
test:
	$(SBT) test

# 生成 Verilog
verilog:
	$(SBT) "runMain superscalar.GenerateVerilog"

# 生成 Verilog（指定配置）
verilog-config:
	$(SBT) "runMain superscalar.GenerateVerilog --config $(CONFIG)"

# 清理构建文件
clean:
	$(SBT) clean
	rm -rf test_run_dir
	rm -rf target
	rm -rf project/target
	rm -rf generated

# ===== Verilator 仿真 =====

# 编译仿真器
sim: verilog
	@echo "编译 Verilator 仿真器..."
	$(MAKE) -C sim sim

# 运行仿真器
sim-run: sim
	@echo "运行仿真器..."
	$(MAKE) -C sim run

# 清理仿真文件
sim-clean:
	$(MAKE) -C sim clean

# 运行特定测试
test-core:
	$(SBT) "testOnly superscalar.CoreTest"

# 格式化代码
format:
	$(SBT) scalafmtAll

# ===== Difftest Integration =====

# Generate SimTop Verilog for Difftest
sim-verilog:
	NOOP_HOME="$(NOOP_HOME)" mill superscalar.runMain top.GenerateSimTop --core-config "$(CORE_CONFIG)" --storage "$(STORAGE)" --target-dir build

# Generate SoC-level SimTop Verilog for Difftest
soc-sim-verilog: bootrom
	NOOP_HOME="$(PWD)/build/soc" mill superscalar.runMain top.GenerateSocSimTop --storage "$(STORAGE)" --target-dir build/soc \
		--core-config "$(CORE_CONFIG)" --difftest-config "$(SOC_DIFFTEST_CONFIG)" $(SOC_DRAMSIM3_GENERATOR_ARG)

# Generate split CIRCT collateral and sequential-memory metadata without
# replacing the single-file RTL used by the normal simulation targets.
soc-sim-collateral-rtl: bootrom
	NOOP_HOME="$(PWD)/build/soc" mill superscalar.runMain top.GenerateSocSimTop --storage "$(STORAGE)" --target-dir build/soc \
		--core-config "$(CORE_CONFIG)" --difftest-config "$(SOC_DIFFTEST_CONFIG)" --emit-collateral $(SOC_DRAMSIM3_GENERATOR_ARG)

# Generate simulation-ready behavioral implementations for the *_ext memories
# emitted by --repl-seq-mem. Chipyard uses the same MacroCompiler stage and
# defaults to synflops until a technology SRAM library is supplied.
soc-tsmc28-sram-library: soc-sim-collateral-rtl
	@[ "$(STORAGE)" = sram ] || { echo "TSMC28 superscalar SRAM generation requires STORAGE=sram"; exit 2; }
	python3 tools/generate_tsmc28_superscalar_sram.py \
		--root "$(SOC_COLLATERAL_TSMC28_GENERATED_ROOT)" \
		--seq-mems-json "$(SOC_COLLATERAL_DIR)/metadata/seq_mems.json"

soc-sim-collateral-macros: soc-sim-collateral-rtl $(if $(filter tsmc28,$(SOC_COLLATERAL_SRAM_TECH)),soc-tsmc28-sram-library)
	@set -eu; \
		[ -f "$(TAPEOUT_CLASSPATH)" ] || { \
			echo "缺少 MacroCompiler classpath: $(TAPEOUT_CLASSPATH)"; \
			echo "请准备 generators/chipyard/.classpath_cache/tapeout.jar，或覆盖 TAPEOUT_CLASSPATH"; \
			exit 2; \
		}; \
		[ -f "$(SOC_COLLATERAL_MEM_CONF)" ] || { \
			echo "缺少 sequential-memory 配置: $(SOC_COLLATERAL_MEM_CONF)"; exit 2; \
		}; \
		tmp_conf="$$(mktemp "$(SOC_COLLATERAL_DIR)/.seq_mems.conf.XXXXXX")"; \
		tmp_tsmc_conf=; \
		trap 'rm -f "$$tmp_conf" "$$tmp_tsmc_conf"' EXIT HUP INT TERM; \
		sed 's/$$/ /' "$(SOC_COLLATERAL_MEM_CONF)" > "$$tmp_conf"; \
		java -cp "$(TAPEOUT_CLASSPATH)" tapeout.macros.MacroCompiler \
			-n "$$tmp_conf" \
			-v "$(SOC_COLLATERAL_MACRO_V)" \
			-f "$(SOC_COLLATERAL_MACRO_FIR)" \
			--mode "$(SOC_COLLATERAL_MACRO_MODE)" \
			$(SOC_COLLATERAL_MACRO_ARGS); \
		touch "$(SOC_COLLATERAL_MACRO_FIR)"; \
		if [ "$(SOC_COLLATERAL_SRAM_TECH)" = tsmc28 ]; then \
			[ -f "$(SOC_COLLATERAL_TSMC28_MDF)" ] || { echo "缺少 TSMC28 SRAM MDF: $(SOC_COLLATERAL_TSMC28_MDF)"; exit 2; }; \
			[ -f "$(SOC_COLLATERAL_TSMC28_CUSTOM_WRAPPER_V)" ] || { echo "缺少 superscalar 不规则 SRAM wrapper: $(SOC_COLLATERAL_TSMC28_CUSTOM_WRAPPER_V)"; exit 2; }; \
			tmp_tsmc_conf="$$(mktemp "$(SOC_COLLATERAL_DIR)/.seq_mems.tsmc28.conf.XXXXXX")"; \
			awk '$$2 != "meta_ext" && $$2 != "meta_0_ext" && $$2 != "btb_ext" && $$2 != "btb_0_ext" && $$2 != "pht_ext" && $$2 != "data_evict_ext" { print }' "$$tmp_conf" > "$$tmp_tsmc_conf"; \
			java -cp "$(TAPEOUT_CLASSPATH)" tapeout.macros.MacroCompiler \
				-n "$$tmp_tsmc_conf" \
				-v "$(SOC_COLLATERAL_TSMC28_MACRO_V)" \
				-f "$(SOC_COLLATERAL_TSMC28_MACRO_FIR)" \
				--mode strict \
				--force-synflops mem_ext \
				$(SOC_COLLATERAL_TSMC28_MACRO_ARGS); \
			touch "$(SOC_COLLATERAL_TSMC28_MACRO_FIR)"; \
		fi; \
		find "$(SOC_COLLATERAL_DIR)" -maxdepth 1 -type f \( -name '*.sv' -o -name '*.v' \) | \
			grep -Ev '/soc\.mems(\.tsmc28)?\.v$$' | sort > "$(SOC_COLLATERAL_FILELIST)"; \
		printf '%s\n' "$(SOC_COLLATERAL_MACRO_V)" >> "$(SOC_COLLATERAL_FILELIST)"; \
		grep -v '/SimTop\.sv$$' "$(SOC_COLLATERAL_FILELIST)" > "$(SOC_COLLATERAL_DIFF_FILELIST)"; \
		for model in $(SOC_COLLATERAL_SRAM_MODEL); do printf '%s\n' "$$model" >> "$(SOC_COLLATERAL_DIFF_FILELIST)"; done; \
		grep -v '/soc\.mems\.v$$' "$(SOC_COLLATERAL_DIFF_FILELIST)" > "$(SOC_COLLATERAL_VCS_DIFF_FILELIST)"; \
		if [ "$(SOC_COLLATERAL_SRAM_TECH)" = tsmc28 ]; then \
			printf '%s\n' "$(SOC_COLLATERAL_TSMC28_MACRO_V)" >> "$(SOC_COLLATERAL_VCS_DIFF_FILELIST)"; \
			printf '%s\n' "$(SOC_COLLATERAL_TSMC28_CUSTOM_WRAPPER_V)" >> "$(SOC_COLLATERAL_VCS_DIFF_FILELIST)"; \
		else \
			printf '%s\n' "$(SOC_COLLATERAL_MACRO_V)" >> "$(SOC_COLLATERAL_VCS_DIFF_FILELIST)"; \
		fi; \
		if [ -n "$(SOC_COLLATERAL_VCS_SRAM_MODEL_FILELIST)" ]; then \
			[ -f "$(SOC_COLLATERAL_VCS_SRAM_MODEL_FILELIST)" ] || { echo "缺少 VCS SRAM 模型 filelist: $(SOC_COLLATERAL_VCS_SRAM_MODEL_FILELIST)"; exit 2; }; \
			while IFS= read -r model_path || [ -n "$$model_path" ]; do \
				case "$$model_path" in ''|\#*) continue ;; esac; \
				case "$$model_path" in /*) ;; *) model_path="$$(dirname "$(SOC_COLLATERAL_VCS_SRAM_MODEL_FILELIST)")/$$model_path" ;; esac; \
				[ -f "$$model_path" ] || { echo "缺少 VCS SRAM 模型: $$model_path"; exit 2; }; \
				printf '%s\n' "$$model_path" >> "$(SOC_COLLATERAL_VCS_DIFF_FILELIST)"; \
			done < "$(SOC_COLLATERAL_VCS_SRAM_MODEL_FILELIST)"; \
		fi; \
		if [ "$(SOC_COLLATERAL_SRAM_TECH)" = tsmc28 ]; then \
			[ -f "$(SOC_COLLATERAL_TSMC28_VCS_SANITIZER)" ] || { echo "缺少 TSMC28 VCS fault-table sanitizer: $(SOC_COLLATERAL_TSMC28_VCS_SANITIZER)"; exit 2; }; \
			printf '%s\n' "$(SOC_COLLATERAL_TSMC28_VCS_SANITIZER)" >> "$(SOC_COLLATERAL_VCS_DIFF_FILELIST)"; \
		fi; \
		echo "MacroCompiler mode: $(SOC_COLLATERAL_MACRO_MODE)"; \
		echo "Memory wrapper: $(SOC_COLLATERAL_MACRO_V)"; \
		echo "Updated filelist: $(SOC_COLLATERAL_FILELIST)"; \
		echo "Difftest filelist: $(SOC_COLLATERAL_DIFF_FILELIST)"; \
		echo "VCS Difftest filelist: $(SOC_COLLATERAL_VCS_DIFF_FILELIST)"

# Full Chipyard-style collateral: split RTL, memory inventory, and a
# simulation-compilable memory wrapper file.
soc-sim-collateral: soc-sim-collateral-macros

soc-sim-collateral-lint: soc-sim-collateral
	@$(SOC_COLLATERAL_VERILATOR) --lint-only --language 1800-2012 --timing \
		--top-module SimTop --max-num-width 150000 $(SOC_COLLATERAL_LINT_ARGS) \
		-I"$(CURDIR)/build/soc/build/generated-src" -f "$(SOC_COLLATERAL_FILELIST)"

soc-sim-collateral-clean:
	@rm -f -- "$(SOC_COLLATERAL_MACRO_V)" "$(SOC_COLLATERAL_MACRO_FIR)" \
		"$(SOC_COLLATERAL_TSMC28_MACRO_V)" "$(SOC_COLLATERAL_TSMC28_MACRO_FIR)" \
		"$(SOC_COLLATERAL_FILELIST)" "$(SOC_COLLATERAL_DIFF_FILELIST)" "$(SOC_COLLATERAL_VCS_DIFF_FILELIST)" \
		"$(SOC_COLLATERAL_DIR)"/.seq_mems.conf.*

# Build Difftest against the split collateral. The generated Difftest C++
# sources remain in build/soc/build/generated-src; collateral-build only
# contains a symlink to them and a separate simulator binary.
soc-collateral-emu: soc-sim-collateral
	@mkdir -p "$(SOC_COLLATERAL_BUILD_DIR)"
	@ln -sfn "$(PWD)/build/soc/build/generated-src" "$(SOC_COLLATERAL_BUILD_DIR)/generated-src"
	@$(MAKE) -C difftest emu \
		WITH_CHISELDB=0 \
		WITH_CONSTANTIN=0 \
		EMU_TRACE=$(EMU_TRACE) \
		NOOP_HOME=$(PWD)/build/soc \
		BUILD_DIR=$(SOC_COLLATERAL_BUILD_DIR) \
		GEN_CSRC_DIR=$(PWD)/build/soc/build/generated-src \
		GEN_VSRC_DIR=$(PWD)/build/soc/build/generated-src \
		SIM_TOP_V=$(SOC_COLLATERAL_DIR)/SimTop.sv \
		RTL_INCLUDE=$(SOC_COLLATERAL_DIFF_FILELIST) \
		SIM_VFLAGS="$(SOC_COLLATERAL_SIM_FLAGS)" \
		NUM_CORES=1
	@mkdir -p "$(dir $(SOC_COLLATERAL_EMU_CONFIG_STAMP))"
	@printf '%s\n' \
		'CORE_CONFIG=$(CORE_CONFIG)' \
		'STORAGE=$(STORAGE)' \
		'WITH_DRAMSIM3=$(WITH_DRAMSIM3)' \
		'DRAMSIM3_HOME=$(SOC_DRAMSIM3_HOME_KEY)' \
		'SOC_DIFFTEST_CONFIG=$(SOC_DIFFTEST_CONFIG)' \
		'EMU_TRACE=$(EMU_TRACE)' \
		'SOC_COLLATERAL_MACRO_MODE=$(SOC_COLLATERAL_MACRO_MODE)' \
		'SOC_COLLATERAL_MACRO_ARGS=$(SOC_COLLATERAL_MACRO_ARGS)' \
		'SOC_COLLATERAL_SRAM_MODEL=$(SOC_COLLATERAL_SRAM_MODEL)' \
		'SOC_COLLATERAL_SIM_FLAGS=$(SOC_COLLATERAL_SIM_FLAGS)' > "$(SOC_COLLATERAL_EMU_CONFIG_STAMP)"

soc-collateral-emu-config-check: FORCE
	@set -e; \
	 expected="$$(printf '%s\n' \
		'CORE_CONFIG=$(CORE_CONFIG)' \
		'STORAGE=$(STORAGE)' \
		'WITH_DRAMSIM3=$(WITH_DRAMSIM3)' \
		'DRAMSIM3_HOME=$(SOC_DRAMSIM3_HOME_KEY)' \
		'SOC_DIFFTEST_CONFIG=$(SOC_DIFFTEST_CONFIG)' \
		'EMU_TRACE=$(EMU_TRACE)' \
		'SOC_COLLATERAL_MACRO_MODE=$(SOC_COLLATERAL_MACRO_MODE)' \
		'SOC_COLLATERAL_MACRO_ARGS=$(SOC_COLLATERAL_MACRO_ARGS)' \
		'SOC_COLLATERAL_SRAM_MODEL=$(SOC_COLLATERAL_SRAM_MODEL)' \
		'SOC_COLLATERAL_SIM_FLAGS=$(SOC_COLLATERAL_SIM_FLAGS)')"; \
	 actual="$$(cat "$(SOC_COLLATERAL_EMU_CONFIG_STAMP)" 2>/dev/null || true)"; \
	 if [ ! -x "$(SOC_COLLATERAL_EMU)" ] || [ "$$expected" != "$$actual" ]; then \
		 echo "Collateral 仿真器配置变化，重新构建 $(SOC_COLLATERAL_EMU)"; \
		 $(MAKE) STORAGE="$(STORAGE)" \
			CORE_CONFIG="$(CORE_CONFIG)" \
			WITH_DRAMSIM3="$(WITH_DRAMSIM3)" \
			DRAMSIM3_HOME="$(DRAMSIM3_HOME)" \
			SOC_DIFFTEST_CONFIG="$(SOC_DIFFTEST_CONFIG)" \
			EMU_TRACE="$(EMU_TRACE)" \
			SOC_COLLATERAL_MACRO_MODE="$(SOC_COLLATERAL_MACRO_MODE)" \
			SOC_COLLATERAL_MACRO_ARGS="$(SOC_COLLATERAL_MACRO_ARGS)" \
			SOC_COLLATERAL_SRAM_MODEL="$(SOC_COLLATERAL_SRAM_MODEL)" \
			SOC_COLLATERAL_SIM_FLAGS="$(SOC_COLLATERAL_SIM_FLAGS)" soc-collateral-emu; \
	 fi

soc-collateral-emu-run: soc-collateral-emu
	@[ -n "$(BINARY)" ] || { echo "请通过 BINARY=/path/to/bin 指定程序"; exit 2; }
	@[ -x "$(SOC_COLLATERAL_EMU)" ] || { echo "缺少仿真器: $(SOC_COLLATERAL_EMU)"; exit 2; }
	@[ -f "$(REF_SO)" ] || { echo "缺少参考模型: $(REF_SO)"; exit 2; }
	"$(SOC_COLLATERAL_EMU)" -i "$(abspath $(BINARY))" --diff "$(REF_SO)" -C "$(DIFFTEST_MAX_CYCLES)" \
		$(DIFFTEST_EMU_ARGS) -- $(SOC_UART_SIM_ARGS)

# Native VCS Difftest. With SOC_COLLATERAL_SRAM_TECH=tsmc28, use a strict-mapped
# TSMC28 wrapper and foundry simulation models; Verilator keeps the flop wrapper.
soc-collateral-vcs-emu: soc-sim-collateral
	@mkdir -p "$(SOC_COLLATERAL_BUILD_DIR)" "$(dir $(SOC_COLLATERAL_VCS_CONFIG_STAMP))"
	@set -eu; \
	 expected="$$(printf '%s\n' \
		'CORE_CONFIG=$(CORE_CONFIG)' \
		'STORAGE=$(STORAGE)' \
		'SOC_DIFFTEST_CONFIG=$(SOC_DIFFTEST_CONFIG)' \
		'SOC_COLLATERAL_SRAM_TECH=$(SOC_COLLATERAL_SRAM_TECH)' \
		'SOC_COLLATERAL_MACRO_MODE=$(SOC_COLLATERAL_MACRO_MODE)' \
		'SOC_COLLATERAL_MACRO_ARGS=$(SOC_COLLATERAL_MACRO_ARGS)' \
		'SOC_COLLATERAL_TSMC28_ROOT=$(SOC_COLLATERAL_TSMC28_ROOT)' \
		'SOC_COLLATERAL_TSMC28_MDF=$(SOC_COLLATERAL_TSMC28_MDF)' \
		'SOC_COLLATERAL_TSMC28_MACRO_ARGS=$(SOC_COLLATERAL_TSMC28_MACRO_ARGS)' \
		'SOC_COLLATERAL_TSMC28_VCS_MODEL_FILELIST=$(SOC_COLLATERAL_TSMC28_VCS_MODEL_FILELIST)' \
		'SOC_COLLATERAL_TSMC28_VCS_SANITIZER=$(SOC_COLLATERAL_TSMC28_VCS_SANITIZER)' \
		'SOC_COLLATERAL_TSMC28_CUSTOM_WRAPPER_V=$(SOC_COLLATERAL_TSMC28_CUSTOM_WRAPPER_V)' \
		'SOC_COLLATERAL_SRAM_MODEL=$(SOC_COLLATERAL_SRAM_MODEL)' \
		'SOC_COLLATERAL_VCS_DIFF_FILELIST=$(SOC_COLLATERAL_VCS_DIFF_FILELIST)' \
		'SOC_COLLATERAL_VCS_SRAM_MODEL_FILELIST=$(SOC_COLLATERAL_VCS_SRAM_MODEL_FILELIST)' \
		'SOC_COLLATERAL_VCS_SIM_FLAGS=$(SOC_COLLATERAL_VCS_SIM_FLAGS)' \
		'SIM_TOP_V=$(SOC_COLLATERAL_DIR)/SimTop.sv' \
		'SOC_COLLATERAL_VCS=$(SOC_COLLATERAL_VCS)' \
		'VCS=$(VCS)' \
		'VCS_HOME=$(VCS_HOME)' \
		'NUM_CORES=1')"; \
	 actual="$$(cat "$(SOC_COLLATERAL_VCS_CONFIG_STAMP)" 2>/dev/null || true)"; \
	 if [ "$$expected" != "$$actual" ] && { \
		 [ -e "$(SOC_COLLATERAL_VCS)" ] || \
		 [ -e "$(SOC_COLLATERAL_VCS).daidir" ] || \
		 [ -d "$(SOC_COLLATERAL_BUILD_DIR)/simv-compile" ]; \
	 }; then \
		 echo "Collateral VCS configuration changed; rebuilding $(SOC_COLLATERAL_VCS)"; \
		 rm -rf -- "$(SOC_COLLATERAL_VCS)" "$(SOC_COLLATERAL_VCS).daidir" \
			"$(SOC_COLLATERAL_BUILD_DIR)/simv-compile"; \
	 fi
	@ln -sfn "$(PWD)/build/soc/build/generated-src" "$(SOC_COLLATERAL_BUILD_DIR)/generated-src"
	@$(VCS_CLEAN_ENV) $(if $(VCS_HOME),VCS_HOME="$(VCS_HOME)",) $(MAKE) -C difftest simv \
		WITH_CHISELDB=0 \
		WITH_CONSTANTIN=0 \
		VCS="$(VCS)" \
		NOOP_HOME=$(PWD)/build/soc \
		BUILD_DIR=$(SOC_COLLATERAL_BUILD_DIR) \
		GEN_CSRC_DIR=$(PWD)/build/soc/build/generated-src \
		GEN_VSRC_DIR=$(PWD)/build/soc/build/generated-src \
		SIM_TOP_V=$(SOC_COLLATERAL_DIR)/SimTop.sv \
		RTL_INCLUDE=$(SOC_COLLATERAL_VCS_DIFF_FILELIST) \
		SIM_VFLAGS="$(SOC_COLLATERAL_VCS_SIM_FLAGS)" \
		NUM_CORES=1
	@printf '%s\n' \
		'CORE_CONFIG=$(CORE_CONFIG)' \
		'STORAGE=$(STORAGE)' \
		'SOC_DIFFTEST_CONFIG=$(SOC_DIFFTEST_CONFIG)' \
		'SOC_COLLATERAL_SRAM_TECH=$(SOC_COLLATERAL_SRAM_TECH)' \
		'SOC_COLLATERAL_MACRO_MODE=$(SOC_COLLATERAL_MACRO_MODE)' \
		'SOC_COLLATERAL_MACRO_ARGS=$(SOC_COLLATERAL_MACRO_ARGS)' \
		'SOC_COLLATERAL_TSMC28_ROOT=$(SOC_COLLATERAL_TSMC28_ROOT)' \
		'SOC_COLLATERAL_TSMC28_MDF=$(SOC_COLLATERAL_TSMC28_MDF)' \
		'SOC_COLLATERAL_TSMC28_MACRO_ARGS=$(SOC_COLLATERAL_TSMC28_MACRO_ARGS)' \
		'SOC_COLLATERAL_TSMC28_VCS_MODEL_FILELIST=$(SOC_COLLATERAL_TSMC28_VCS_MODEL_FILELIST)' \
		'SOC_COLLATERAL_TSMC28_VCS_SANITIZER=$(SOC_COLLATERAL_TSMC28_VCS_SANITIZER)' \
		'SOC_COLLATERAL_TSMC28_CUSTOM_WRAPPER_V=$(SOC_COLLATERAL_TSMC28_CUSTOM_WRAPPER_V)' \
		'SOC_COLLATERAL_SRAM_MODEL=$(SOC_COLLATERAL_SRAM_MODEL)' \
		'SOC_COLLATERAL_VCS_DIFF_FILELIST=$(SOC_COLLATERAL_VCS_DIFF_FILELIST)' \
		'SOC_COLLATERAL_VCS_SRAM_MODEL_FILELIST=$(SOC_COLLATERAL_VCS_SRAM_MODEL_FILELIST)' \
		'SOC_COLLATERAL_VCS_SIM_FLAGS=$(SOC_COLLATERAL_VCS_SIM_FLAGS)' \
		'SIM_TOP_V=$(SOC_COLLATERAL_DIR)/SimTop.sv' \
		'SOC_COLLATERAL_VCS=$(SOC_COLLATERAL_VCS)' \
		'VCS=$(VCS)' \
		'VCS_HOME=$(VCS_HOME)' \
		'NUM_CORES=1' > "$(SOC_COLLATERAL_VCS_CONFIG_STAMP)"

soc-collateral-vcs-run: soc-collateral-vcs-emu
	@[ -n "$(BINARY)" ] || { echo "请通过 BINARY=/path/to/bin 指定程序"; exit 2; }
	@[ -x "$(SOC_COLLATERAL_VCS)" ] || { echo "缺少 VCS 仿真器: $(SOC_COLLATERAL_VCS)"; exit 2; }
	"$(SOC_COLLATERAL_VCS)" +workload="$(abspath $(BINARY))" +diff="$(REF_SO)" \
		+max-cycles=$(DIFFTEST_MAX_CYCLES) $(SOC_COLLATERAL_VCS_EXTRA_ARGS)

soc-collateral-clean:
	@rm -rf -- "$(SOC_COLLATERAL_BUILD_DIR)"
	@rm -f -- "$(SOC_COLLATERAL_VCS_CONFIG_STAMP)"

# Export Rocket-Chip generated DTS for the SoC
soc-dts: bootrom
	@rm -rf "$(SOC_DTS_OUT_DIR)"
	@mkdir -p "$(SOC_DTS_OUT_DIR)"
	mill -i superscalar.runMain freechips.rocketchip.diplomacy.Main \
		--dir "$(SOC_DTS_OUT_DIR)" \
		--top "$(SOC_DTS_TOP)" \
		--config "$(SOC_DTS_CONFIG)"
	@echo "DTS exported to: $(SOC_DTS_FILE)"

# Build Difftest simulator with Verilator
emu: sim-verilog
	@$(MAKE) -C difftest emu \
		WITH_CHISELDB=0 \
		WITH_CONSTANTIN=0 \
		EMU_TRACE=$(EMU_TRACE) \
		NOOP_HOME=$(NOOP_HOME) \
		BUILD_DIR=$(PWD)/build \
		SIM_TOP_V=$(PWD)/build/SimTop.sv \
		NUM_CORES=1

# Build the native Synopsys VCS Difftest simulator.  The Difftest VCS flow
# expects a tb_top wrapper and produces build/simv instead of a Verilator emu.
vcs-emu: sim-verilog
	@$(VCS_CLEAN_ENV) $(if $(VCS_HOME),VCS_HOME="$(VCS_HOME)",) $(MAKE) -C difftest simv \
		WITH_CHISELDB=0 \
		WITH_CONSTANTIN=0 \
		VCS="$(VCS)" \
		NOOP_HOME=$(NOOP_HOME) \
		BUILD_DIR=$(PWD)/build \
		SIM_TOP_V=$(PWD)/build/SimTop.sv \
		NUM_CORES=1

# Remove only the native VCS build products for the core-level simulator.
# Generated RTL and workload images remain available for the next build.
vcs-clean:
	@$(MAKE) -C difftest vcs-clean \
		NOOP_HOME=$(PWD)/build \
		BUILD_DIR=$(PWD)/build

soc-emu: soc-sim-verilog
	@$(MAKE) -C difftest emu \
		WITH_CHISELDB=0 \
		WITH_CONSTANTIN=0 \
		EMU_TRACE=$(EMU_TRACE) \
		NOOP_HOME=$(PWD)/build/soc \
		BUILD_DIR=$(PWD)/build/soc/build \
		SIM_TOP_V=$(PWD)/build/soc/SimTop.sv \
		RTL_INCLUDE="$(PWD)/build/soc/uart_blackboxes.f" \
		NUM_CORES=1 \
		WITH_DRAMSIM3=$(WITH_DRAMSIM3) \
		DRAMSIM3_HOME="$(DRAMSIM3_HOME)"
	@mkdir -p "$(dir $(SOC_EMU_CONFIG_STAMP))"
	@printf '%s\n' \
		'CORE_CONFIG=$(CORE_CONFIG)' \
		'STORAGE=$(STORAGE)' \
		'WITH_DRAMSIM3=$(WITH_DRAMSIM3)' \
		'DRAMSIM3_HOME=$(SOC_DRAMSIM3_HOME_KEY)' \
		'SOC_DIFFTEST_CONFIG=$(SOC_DIFFTEST_CONFIG)' \
		'EMU_TRACE=$(EMU_TRACE)' > "$(SOC_EMU_CONFIG_STAMP)"

# Build the SoC-level Difftest simulator with native Synopsys VCS.
soc-vcs-emu: soc-sim-verilog
	@$(VCS_CLEAN_ENV) $(if $(VCS_HOME),VCS_HOME="$(VCS_HOME)",) $(MAKE) -C difftest simv \
		WITH_CHISELDB=0 \
		WITH_CONSTANTIN=0 \
		VCS="$(VCS)" \
		NOOP_HOME=$(PWD)/build/soc \
		BUILD_DIR=$(PWD)/build/soc/build \
		SIM_TOP_V=$(PWD)/build/soc/SimTop.sv \
		RTL_INCLUDE="$(PWD)/build/soc/uart_blackboxes.f" \
		NUM_CORES=1 \
		WITH_DRAMSIM3=$(WITH_DRAMSIM3) \
		DRAMSIM3_HOME="$(DRAMSIM3_HOME)"

# Remove only the native VCS build products for the SoC-level simulator.
# This deliberately keeps build/soc/SimTop.sv and generated RTL intact.
soc-vcs-clean:
	@$(MAKE) -C difftest vcs-clean \
		NOOP_HOME=$(PWD)/build/soc \
		BUILD_DIR=$(PWD)/build/soc/build

# Ensure test targets do not reuse an emulator built with another memory model.
soc-emu-config-check: FORCE
	@set -e; \
	 expected="$$(printf '%s\n' \
		'CORE_CONFIG=$(CORE_CONFIG)' \
		'STORAGE=$(STORAGE)' \
		'WITH_DRAMSIM3=$(WITH_DRAMSIM3)' \
		'DRAMSIM3_HOME=$(SOC_DRAMSIM3_HOME_KEY)' \
		'SOC_DIFFTEST_CONFIG=$(SOC_DIFFTEST_CONFIG)' \
		'EMU_TRACE=$(EMU_TRACE)')"; \
	actual="$$(cat "$(SOC_EMU_CONFIG_STAMP)" 2>/dev/null || true)"; \
	if [ ! -x "$(SOC_EMU)" ] || [ "$$expected" != "$$actual" ]; then \
		echo "SoC 仿真器配置变化，重新构建 $(SOC_EMU)"; \
		$(MAKE) WITH_DRAMSIM3="$(WITH_DRAMSIM3)" \
			CORE_CONFIG="$(CORE_CONFIG)" \
			STORAGE="$(STORAGE)" \
			DRAMSIM3_HOME="$(DRAMSIM3_HOME)" \
			SOC_DIFFTEST_CONFIG="$(SOC_DIFFTEST_CONFIG)" \
			EMU_TRACE="$(EMU_TRACE)" soc-emu; \
	fi

# Generate the hardware-memory SoC RTL consumed by p2e-runner.  The regular
# soc-emu target remains DPI-backed for Verilator; this target exposes the
# 256-bit external memory AXI port required by the P2E DDR shell.
soc-emu-p2e: bootrom
	@mkdir -p build/soc/p2e
	NOOP_HOME="$(PWD)/build/soc/p2e" mill superscalar.runMain top.GenerateSocSimTop --storage "$(STORAGE)" --target-dir build/soc/p2e \
		--difftest-config "$(SOC_DIFFTEST_CONFIG)" --hardware-memory

emu-run: emu
	@[ -n "$(BINARY)" ] || { echo "请通过 BINARY=/path/to/bin 指定程序"; exit 2; }
	@[ -x "$(EMU)" ] || { echo "缺少仿真器: $(EMU)"; exit 2; }
	@[ -f "$(REF_SO)" ] || { echo "缺少参考模型: $(REF_SO)"; exit 2; }
	"$(EMU)" -i "$(abspath $(BINARY))" --diff "$(REF_SO)" -C "$(DIFFTEST_MAX_CYCLES)" $(DIFFTEST_EMU_ARGS)

emu-run-debug: emu
	@[ -n "$(BINARY)" ] || { echo "请通过 BINARY=/path/to/bin 指定程序"; exit 2; }
	@[ -x "$(EMU)" ] || { echo "缺少仿真器: $(EMU)"; exit 2; }
	@[ -f "$(REF_SO)" ] || { echo "缺少参考模型: $(REF_SO)"; exit 2; }
	"$(EMU)" -i "$(abspath $(BINARY))" --diff "$(REF_SO)" -C "$(DIFFTEST_MAX_CYCLES)" \
		--dump-wave-full --wave-path "$(DIFFTEST_WAVE_PATH)" $(DIFFTEST_EMU_ARGS)

soc-emu-run: soc-emu
	@[ -n "$(BINARY)" ] || { echo "请通过 BINARY=/path/to/bin 指定程序"; exit 2; }
	@[ -x "$(SOC_EMU)" ] || { echo "缺少仿真器: $(SOC_EMU)"; exit 2; }
	@[ -f "$(REF_SO)" ] || { echo "缺少参考模型: $(REF_SO)"; exit 2; }
	"$(SOC_EMU)" -i "$(abspath $(BINARY))" --diff "$(REF_SO)" -C "$(DIFFTEST_MAX_CYCLES)" \
		$(DIFFTEST_EMU_ARGS) -- $(SOC_UART_SIM_ARGS)

soc-emu-run-debug: soc-emu
	@[ -n "$(BINARY)" ] || { echo "请通过 BINARY=/path/to/bin 指定程序"; exit 2; }
	@[ -x "$(SOC_EMU)" ] || { echo "缺少仿真器: $(SOC_EMU)"; exit 2; }
	@[ -f "$(REF_SO)" ] || { echo "缺少参考模型: $(REF_SO)"; exit 2; }
	"$(SOC_EMU)" -i "$(abspath $(BINARY))" --diff "$(REF_SO)" -C "$(DIFFTEST_MAX_CYCLES)" \
		--dump-wave-full --wave-path "$(SOC_DIFFTEST_WAVE_PATH)" \
		$(DIFFTEST_EMU_ARGS) -- $(SOC_UART_SIM_ARGS)

# Build Linux Image for the Superscalar SoC
linux-image:
	@[ -d "$(LINUX_WORKDIR)" ] || { echo "缺少 Linux 源码目录: $(LINUX_WORKDIR)"; exit 2; }
	@[ -f "$(LINUX_CONFIG_FRAGMENT)" ] || { echo "缺少 Linux 配置片段: $(LINUX_CONFIG_FRAGMENT)"; exit 2; }
	$(MAKE) -C "$(LINUX_WORKDIR)" ARCH=riscv CROSS_COMPILE="$(LINUX_CROSS_COMPILE)" defconfig
	ARCH=riscv CROSS_COMPILE="$(LINUX_CROSS_COMPILE)" \
		"$(LINUX_WORKDIR)/scripts/kconfig/merge_config.sh" -m \
		-O "$(LINUX_WORKDIR)" "$(LINUX_WORKDIR)/.config" "$(LINUX_CONFIG_FRAGMENT)"
	"$(LINUX_WORKDIR)/scripts/config" --file "$(LINUX_WORKDIR)/.config" \
		-e NONPORTABLE \
		-d PORTABLE \
		-d EFI \
		-d EFI_STUB \
		-d EFI_GENERIC_STUB \
		-d EFI_PARAMS_FROM_FDT \
		-d EFI_RUNTIME_WRAPPERS \
		-d RISCV_ISA_C
	$(MAKE) -C "$(LINUX_WORKDIR)" ARCH=riscv CROSS_COMPILE="$(LINUX_CROSS_COMPILE)" olddefconfig
	$(MAKE) -C "$(LINUX_WORKDIR)" ARCH=riscv CROSS_COMPILE="$(LINUX_CROSS_COMPILE)" -j"$(shell nproc)" Image
	@echo "Linux Image ready: $(LINUX_IMAGE)"

# Build OpenSBI fw_payload.bin with the generated Linux Image.
# By default embed the SoC DTB in build/soc/dts; pass FW_FDT_PATH=/abs/path/to/file.dtb to override it.
opensbi-payload: linux-image
	@[ -d "$(OPENSBI_WORKDIR)" ] || { echo "缺少 OpenSBI 源码目录: $(OPENSBI_WORKDIR)"; exit 2; }
	@[ -f "$(LINUX_IMAGE)" ] || { echo "缺少 Linux Image: $(LINUX_IMAGE)"; exit 2; }
	@[ -f "$(if $(FW_FDT_PATH),$(abspath $(FW_FDT_PATH)),$(SOC_DTB_FILE))" ] || { echo "缺少 DTB: $(if $(FW_FDT_PATH),$(abspath $(FW_FDT_PATH)),$(SOC_DTB_FILE))"; echo "请先准备 build/soc/dts 下的 DTB，或显式传 FW_FDT_PATH=/abs/path/to/file.dtb"; exit 2; }
	$(MAKE) -C "$(OPENSBI_WORKDIR)" clean
	$(MAKE) -C "$(OPENSBI_WORKDIR)" \
		PLATFORM="$(OPENSBI_PLATFORM)" \
		CROSS_COMPILE="$(OPENSBI_CROSS_COMPILE)" \
		PLATFORM_RISCV_XLEN="$(OPENSBI_RISCV_XLEN)" \
		PLATFORM_RISCV_ISA="$(OPENSBI_RISCV_ISA)" \
		FW_PAYLOAD_PATH="$(LINUX_IMAGE)" \
		FW_FDT_PATH="$(if $(FW_FDT_PATH),$(abspath $(FW_FDT_PATH)),$(SOC_DTB_FILE))" \
		-j"$(shell nproc)"
	@echo "OpenSBI payload ready: $(OPENSBI_PAYLOAD)"

linux-payload: opensbi-payload

# Run rv64ui riscv-tests and collect failures
riscv-test-rv64ui:
	$(call run_riscv_group,rv64ui,$(RV64UI_TESTS))

# Run rv64ui riscv-tests with the SoC simulator and collect failures
soc-riscv-test-rv64ui: soc-emu-config-check
soc-riscv-test-rv64ui: EMU := $(SOC_EMU)
soc-riscv-test-rv64ui: RISCV_TEST_OUT_DIR := $(SOC_RISCV_TEST_OUT_DIR)
soc-riscv-test-rv64ui:
	$(call run_riscv_group,rv64ui,$(RV64UI_TESTS))

# Run rv64um riscv-tests and collect failures
riscv-test-rv64um:
	$(call run_riscv_group,rv64um,$(RV64UM_TESTS))

# Run rv64um riscv-tests with the SoC simulator and collect failures
soc-riscv-test-rv64um: soc-emu-config-check
soc-riscv-test-rv64um: EMU := $(SOC_EMU)
soc-riscv-test-rv64um: RISCV_TEST_OUT_DIR := $(SOC_RISCV_TEST_OUT_DIR)
soc-riscv-test-rv64um:
	$(call run_riscv_group,rv64um,$(RV64UM_TESTS))

# Run rv64ui + rv64um riscv-tests and collect failures
riscv-test-rv64:
	$(call run_riscv_group,rv64,$(RV64UI_TESTS) $(RV64UM_TESTS))

# Run rv64ui + rv64um riscv-tests with the SoC simulator and collect failures
soc-riscv-test-rv64: soc-emu-config-check
soc-riscv-test-rv64: EMU := $(SOC_EMU)
soc-riscv-test-rv64: RISCV_TEST_OUT_DIR := $(SOC_RISCV_TEST_OUT_DIR)
soc-riscv-test-rv64:
	$(call run_riscv_group,rv64,$(RV64UI_TESTS) $(RV64UM_TESTS))

# Run any riscv-test subgroup matched by file prefix, e.g. rv64ui-p / rv64ui-v / rv64ua-v
riscv-test-%: FORCE
	$(call run_riscv_group,$*,$(call find_riscv_tests,$*))

# Run any riscv-test subgroup with the SoC simulator, e.g. rv64ui-p / rv64ui-v / rv64ua-v
soc-riscv-test-%: soc-emu-config-check FORCE
soc-riscv-test-%: EMU := $(SOC_EMU)
soc-riscv-test-%: RISCV_TEST_OUT_DIR := $(SOC_RISCV_TEST_OUT_DIR)
soc-riscv-test-%: FORCE
	$(call run_riscv_group,$*,$(call find_riscv_tests,$*))

# Run riscv-tests with the split Chipyard-style collateral simulator.  This
# uses the same PASS/FAIL accounting as the regular SoC emulator, while the
# collateral target supplies the generated split RTL and memory wrappers.
soc-collateral-riscv-test-rv64ui: soc-collateral-emu-config-check
soc-collateral-riscv-test-rv64ui: EMU := $(SOC_COLLATERAL_EMU)
soc-collateral-riscv-test-rv64ui: RISCV_TEST_OUT_DIR := $(SOC_COLLATERAL_RISCV_TEST_OUT_DIR)
soc-collateral-riscv-test-rv64ui:
	$(call run_riscv_group,rv64ui,$(RV64UI_TESTS))

soc-collateral-riscv-test-rv64um: soc-collateral-emu-config-check
soc-collateral-riscv-test-rv64um: EMU := $(SOC_COLLATERAL_EMU)
soc-collateral-riscv-test-rv64um: RISCV_TEST_OUT_DIR := $(SOC_COLLATERAL_RISCV_TEST_OUT_DIR)
soc-collateral-riscv-test-rv64um:
	$(call run_riscv_group,rv64um,$(RV64UM_TESTS))

soc-collateral-riscv-test-rv64: soc-collateral-emu-config-check
soc-collateral-riscv-test-rv64: EMU := $(SOC_COLLATERAL_EMU)
soc-collateral-riscv-test-rv64: RISCV_TEST_OUT_DIR := $(SOC_COLLATERAL_RISCV_TEST_OUT_DIR)
soc-collateral-riscv-test-rv64:
	$(call run_riscv_group,rv64,$(RV64UI_TESTS) $(RV64UM_TESTS))

# Run any collateral subgroup matched by file prefix, e.g. rv64ui-p.
soc-collateral-riscv-test-%: soc-collateral-emu-config-check FORCE
	$(call run_riscv_group,$*,$(call find_riscv_tests,$*))
soc-collateral-riscv-test-%: EMU := $(SOC_COLLATERAL_EMU)
soc-collateral-riscv-test-%: RISCV_TEST_OUT_DIR := $(SOC_COLLATERAL_RISCV_TEST_OUT_DIR)

# Run any riscv-test subgroup with the native SoC VCS simulator.  The VCS
# simulator must already exist; build it with `make soc-vcs-emu` first.
soc-vcs-riscv-test-%: FORCE
	$(call run_vcs_riscv_group,$*,$(call find_riscv_tests,$*))

# rv64 is a logical group made up of the rv64ui and rv64um test files.
# Keep this explicit rule before the generic prefix rule above.
soc-vcs-riscv-test-rv64: FORCE
	$(call run_vcs_riscv_group,rv64,$(RV64UI_TESTS) $(RV64UM_TESTS))

# Collateral VCS batch targets build the split-RTL simulator first and default
# to Difftest against the sibling xs-env NEMU shared object when available.
soc-collateral-vcs-riscv-test-rv64: soc-collateral-vcs-emu FORCE
	$(call run_vcs_riscv_group,rv64,$(RV64UI_TESTS) $(RV64UM_TESTS))

soc-collateral-vcs-riscv-test-rv64ui: soc-collateral-vcs-emu FORCE
	$(call run_vcs_riscv_group,rv64ui,$(RV64UI_TESTS))

soc-collateral-vcs-riscv-test-rv64um: soc-collateral-vcs-emu FORCE
	$(call run_vcs_riscv_group,rv64um,$(RV64UM_TESTS))

soc-collateral-vcs-riscv-test-%: SOC_VCS := $(SOC_COLLATERAL_VCS)
soc-collateral-vcs-riscv-test-%: SOC_VCS_DIFF := $(SOC_COLLATERAL_VCS_DIFF)
soc-collateral-vcs-riscv-test-%: SOC_VCS_REF_SO := $(SOC_COLLATERAL_VCS_REF_SO)
soc-collateral-vcs-riscv-test-%: SOC_VCS_TEST_MAX_CYCLES := $(SOC_COLLATERAL_VCS_TEST_MAX_CYCLES)
soc-collateral-vcs-riscv-test-%: SOC_VCS_EXTRA_ARGS := $(SOC_COLLATERAL_VCS_EXTRA_ARGS)
soc-collateral-vcs-riscv-test-%: SOC_VCS_RISCV_TEST_OUT_DIR := $(SOC_COLLATERAL_VCS_RISCV_TEST_OUT_DIR)
soc-collateral-vcs-riscv-test-%: soc-collateral-vcs-emu FORCE
	$(call run_vcs_riscv_group,$*,$(call find_riscv_tests,$*))

# Print the latest failure list for a riscv-test group
riscv-test-errors:
	@group="$(if $(GROUP),$(GROUP),$(RISCV_TEST_ERROR_GROUP))"; \
	if [ -f "$(RISCV_TEST_OUT_DIR)/$$group.fail" ]; then \
		cat "$(RISCV_TEST_OUT_DIR)/$$group.fail"; \
	else \
		echo "没有找到 $(RISCV_TEST_OUT_DIR)/$$group.fail，请先执行 make riscv-test-$$group"; \
	fi

# Print the latest failure list for a SoC riscv-test group
soc-riscv-test-errors:
	@group="$(if $(GROUP),$(GROUP),$(RISCV_TEST_ERROR_GROUP))"; \
	if [ -f "$(SOC_RISCV_TEST_OUT_DIR)/$$group.fail" ]; then \
		cat "$(SOC_RISCV_TEST_OUT_DIR)/$$group.fail"; \
	else \
		echo "没有找到 $(SOC_RISCV_TEST_OUT_DIR)/$$group.fail，请先执行 make soc-riscv-test-$$group"; \
	fi

# Print the latest failure list for a collateral riscv-test group
soc-collateral-riscv-test-errors:
	@group="$(if $(GROUP),$(GROUP),$(RISCV_TEST_ERROR_GROUP))"; \
	if [ -f "$(SOC_COLLATERAL_RISCV_TEST_OUT_DIR)/$$group.fail" ]; then \
		cat "$(SOC_COLLATERAL_RISCV_TEST_OUT_DIR)/$$group.fail"; \
	else \
		echo "没有找到 $(SOC_COLLATERAL_RISCV_TEST_OUT_DIR)/$$group.fail，请先执行 make soc-collateral-riscv-test-$$group"; \
	fi

# Print the latest failure list for a collateral VCS riscv-test group
soc-collateral-vcs-riscv-test-errors:
	@group="$(if $(GROUP),$(GROUP),$(RISCV_TEST_ERROR_GROUP))"; \
	if [ -f "$(SOC_COLLATERAL_VCS_RISCV_TEST_OUT_DIR)/$$group.fail" ]; then \
		cat "$(SOC_COLLATERAL_VCS_RISCV_TEST_OUT_DIR)/$$group.fail"; \
	else \
		echo "没有找到 $(SOC_COLLATERAL_VCS_RISCV_TEST_OUT_DIR)/$$group.fail，请先执行 make soc-collateral-vcs-riscv-test-$$group"; \
	fi

# Print the latest failure list for a SoC VCS riscv-test group
soc-vcs-riscv-test-errors:
	@group="$(if $(GROUP),$(GROUP),$(RISCV_TEST_ERROR_GROUP))"; \
	if [ -f "$(SOC_VCS_RISCV_TEST_OUT_DIR)/$$group.fail" ]; then \
		cat "$(SOC_VCS_RISCV_TEST_OUT_DIR)/$$group.fail"; \
	else \
		echo "没有找到 $(SOC_VCS_RISCV_TEST_OUT_DIR)/$$group.fail，请先执行 make soc-vcs-riscv-test-$$group"; \
	fi

# ===== Vendored Chipyard Integration =====

chipyard-sync:
	./generators/superscalar/chipyard-1.13.0/sync-into-local-chipyard.sh

chipyard-compile: chipyard-sync
	./chipyard.sh compile

chipyard-verilog: chipyard-sync
	./chipyard.sh verilog

chipyard-sim: chipyard-sync
	./chipyard.sh sim

chipyard-run: chipyard-sync
	@[ -n "$(BINARY)" ] || { echo "请通过 BINARY=/path/to/elf 指定程序"; exit 2; }
	./chipyard.sh run-binary "$(BINARY)"

chipyard-run-fast: chipyard-sync
	@[ -n "$(BINARY)" ] || { echo "请通过 BINARY=/path/to/elf 指定程序"; exit 2; }
	./chipyard.sh run-binary-fast "$(BINARY)"

chipyard-run-debug: chipyard-sync
	@[ -n "$(BINARY)" ] || { echo "请通过 BINARY=/path/to/elf 指定程序"; exit 2; }
	./chipyard.sh run-binary-debug "$(BINARY)"

# 显示帮助信息
help:
	@echo "可用的 Make 目标："
	@echo ""
	@echo "Chisel 编译和测试："
	@echo "  make compile       - 编译 Chisel 代码"
	@echo "  make test          - 运行所有测试"
	@echo "  make test-core     - 运行核心测试"
	@echo "  make verilog       - 生成 Verilog"
	@echo "  make format        - 格式化代码"
	@echo ""
	@echo "Verilator 仿真："
	@echo "  make sim           - 生成 Verilog 并编译仿真器"
	@echo "  make sim-run       - 编译并运行仿真器"
	@echo "  make sim-clean     - 清理仿真文件"
	@echo "  make vcs-clean     - 清理 core-level VCS 生成物"
	@echo "  make soc-vcs-clean - 清理 SoC-level VCS 生成物"
	@echo ""
	@echo "Difftest 集成："
	@echo "  make sim-verilog STORAGE=reg|sram   - 生成裸核 SimTop Verilog"
	@echo "  make emu           - 构建裸核 Difftest 仿真器"
	@echo "  make vcs-emu VCS=/path/to/vcs VCS_HOME=/path/to/vcs - 生成 RTL 并构建 VCS Difftest simv"
	@echo "  make emu-run BINARY=<bin>           - 运行裸核 Difftest 仿真"
	@echo "  make emu-run-debug BINARY=<bin>     - 运行裸核 Difftest 仿真并导出波形"
	@echo "  make linux-image                    - 构建 Superscalar Linux Image"
	@echo "  make opensbi-payload                - 用 Linux Image + SoC DTB 构建 OpenSBI fw_payload.bin"
	@echo "  make linux-payload                  - 一键构建 Linux Image + SoC DTB + OpenSBI fw_payload.bin"
	@echo "      可选: FW_FDT_PATH=/abs/path/to/file.dtb  - 用指定 DTB 覆盖默认 SoC DTB"
	@echo "  make bootrom                         - 编译项目私有 BootROM 镜像"
	@echo "  make soc-sim-verilog STORAGE=reg|sram - 生成 SoC 级 SimTop Verilog"
	@echo "  make soc-sim-collateral STORAGE=reg|sram - 生成 Chipyard 风格 collateral 和行为 SRAM wrapper"
	@echo "  make soc-sim-collateral-rtl STORAGE=reg|sram - 只生成 split RTL、FIRRTL 和 seq_mems.json"
	@echo "  make soc-sim-collateral-macros SOC_COLLATERAL_MACRO_MODE=synflops - 生成行为级 memory wrapper"
	@echo "      可选 SOC_COLLATERAL_MACRO_ARGS='--library /path/to/library.mdf.json --use-compiler'"
	@echo "  make soc-tsmc28-sram-library STORAGE=sram - 为当前 superscalar 生成 TSMC28 UHD SRAM 宏和 MDF"
	@echo "  make soc-collateral-vcs-emu STORAGE=sram SOC_COLLATERAL_SRAM_TECH=tsmc28 - 使用 TSMC28 宏和 TT 模型构建 VCS Difftest"
	@echo "      可选 SOC_COLLATERAL_TSMC28_ROOT=/path/to/TSMC28/SRAM"
	@echo "      TSMC28 功能仿真默认带 +notimingcheck；物理时序检查应在 STA/SDF 流程完成"
	@echo "  make soc-sim-collateral-lint - 用 Verilator 检查完整 collateral 的模块连接"
	@echo "  make soc-sim-collateral-clean - 清理 collateral 的 MacroCompiler 产物"
	@echo "  make soc-emu STORAGE=reg|sram       - 构建 SoC 级 Difftest 仿真器"
	@echo "  make soc-vcs-emu VCS=/path/to/vcs VCS_HOME=/path/to/vcs - 生成 SoC RTL 并构建 VCS simv"
	@echo "  make soc-emu-p2e                    - 生成带外部 DDR AXI 的 P2E SoC RTL"
	@echo "  make soc-emu WITH_DRAMSIM3=1 DRAMSIM3_HOME=... - 启用 DRAMSim3"
	@echo "  make soc-emu-run BINARY=<bin>       - 运行 SoC 级 Difftest 仿真"
	@echo "  make soc-emu-run-debug BINARY=<bin> - 运行 SoC 级 Difftest 仿真并导出波形"
	@echo "  make soc-collateral-emu STORAGE=reg|sram - 构建 split collateral Difftest 仿真器"
	@echo "  make soc-collateral-emu-config-check STORAGE=reg|sram - 检查并按配置复用 collateral 仿真器"
	@echo "  make soc-collateral-riscv-test-rv64 STORAGE=sram - 运行 collateral 版全部 rv64 测试"
	@echo "  make soc-collateral-riscv-test-rv64ui STORAGE=sram - 运行 collateral 版 rv64ui 测试"
	@echo "  make soc-collateral-riscv-test-rv64um STORAGE=sram - 运行 collateral 版 rv64um 测试"
	@echo "  make soc-collateral-riscv-test-rv64ui-p STORAGE=sram - 运行 collateral 版子分组"
	@echo "  make soc-collateral-riscv-test-errors GROUP=rv64ui-p - 输出 collateral 失败列表"
	@echo "  make soc-collateral-vcs-riscv-test-rv64 STORAGE=sram - 构建并用 VCS+Difftest 跑全部 rv64 测试"
	@echo "  make soc-collateral-vcs-riscv-test-rv64ui STORAGE=sram - 构建并用 VCS+Difftest 跑 rv64ui 测试"
	@echo "  make soc-collateral-vcs-riscv-test-rv64um STORAGE=sram - 构建并用 VCS+Difftest 跑 rv64um 测试"
	@echo "  make soc-collateral-vcs-riscv-test-rv64ui-p STORAGE=sram - 构建并用 VCS+Difftest 跑指定子组"
	@echo "  make soc-collateral-vcs-riscv-test-errors GROUP=rv64ui-p - 输出 collateral VCS 失败列表"
	@echo "  make riscv-test-rv64ui - 运行 workload/riscv-tests/isa 下的全部 rv64ui 测试"
	@echo "  make soc-riscv-test-rv64ui          - 运行 SoC 级 rv64ui 测试"
	@echo "  make riscv-test-rv64um - 运行 workload/riscv-tests/isa 下的全部 rv64um 测试"
	@echo "  make soc-riscv-test-rv64um          - 运行 SoC 级 rv64um 测试"
	@echo "  make riscv-test-rv64ui-p            - 运行任意更细分前缀分组，例如 rv64ui-p / rv64ui-v / rv64ua-v"
	@echo "  make soc-riscv-test-rv64ui-v        - SoC 级运行任意更细分前缀分组"
	@echo "  make soc-vcs-riscv-test-rv64um     - 用 VCS 批量运行 SoC rv64um 测试（默认 no-diff）"
	@echo "  make soc-vcs-riscv-test-rv64um SOC_VCS_DIFF=1 - 用 VCS 批量运行并启用差分"
	@echo "  make riscv-test-rv64   - 运行 rv64ui + rv64um，并汇总失败项"
	@echo "  make soc-riscv-test-rv64            - 运行 SoC 级 rv64ui + rv64um，并汇总失败项"
	@echo "  make riscv-test-errors GROUP=rv64ui-p      - 输出指定分组的失败列表，默认 GROUP=rv64"
	@echo "  make soc-riscv-test-errors GROUP=rv64ui-v  - 输出指定 SoC 分组的失败列表，默认 GROUP=rv64"
	@echo ""
	@echo "Vendored Chipyard："
	@echo "  make chipyard-sync                   - 同步根目录源码到 vendored Chipyard 的 generators/superscalar"
	@echo "  ./chipyard.sh sim                    - 在根目录直接构建 SuperscalarChipyardConfig 仿真器"
	@echo "  ./chipyard.sh run-binary <elf>       - 在根目录直接运行 Chipyard Verilator 仿真"
	@echo "  make chipyard-compile                - 编译 vendored Chipyard"
	@echo "  make chipyard-verilog                - 生成 SuperscalarChipyardConfig 的 Verilog"
	@echo "  make chipyard-sim                    - 构建 SuperscalarChipyardConfig 仿真器"
	@echo "  make chipyard-run BINARY=<elf>       - 运行指定 ELF"
	@echo ""
	@echo "清理："
	@echo "  make clean         - 清理 Chisel 构建文件"
	@echo "  make help          - 显示此帮助信息"
