# Makefile for Chisel Superscalar Processor

SBT = sbt
CHISEL_FLAGS = 
NOOP_HOME ?= $(CURDIR)
EMU ?= $(CURDIR)/build/verilator-compile/emu
SOC_EMU ?= $(CURDIR)/build/soc/build/verilator-compile/emu
REF_SO ?= $(CURDIR)/riscv64-nemu-interpreter-so
DIFFTEST_MAX_CYCLES ?= 10000000
DIFFTEST_WAVE_PATH ?= $(CURDIR)/build/latest.fst
SOC_DIFFTEST_WAVE_PATH ?= $(CURDIR)/build/soc/build/latest.fst
EMU_TRACE ?= fst
DIFFTEST_EMU_ARGS ?=
RISCV_TEST_DIR ?= $(CURDIR)/workload/riscv-tests/isa
RISCV_TEST_OUT_DIR ?= $(CURDIR)/build/riscv-tests
RISCV_TEST_MAX_CYCLES ?= 500000
RV64UI_TESTS := $(shell find $(RISCV_TEST_DIR) -maxdepth 1 -type f -name 'rv64ui-*' ! -name '*.dump' | sort)
RV64UM_TESTS := $(shell find $(RISCV_TEST_DIR) -maxdepth 1 -type f -name 'rv64um-*' ! -name '*.dump' | sort)

.PHONY: all compile test verilog clean help sim sim-run sim-clean \
		emu emu-run emu-run-debug soc-sim-verilog soc-emu soc-emu-run soc-emu-run-debug \
		riscv-test-rv64ui riscv-test-rv64um riscv-test-rv64 riscv-test-errors \
		chipyard-sync \
		chipyard-compile chipyard-verilog chipyard-sim chipyard-run \
		chipyard-run-fast chipyard-run-debug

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
	NOOP_HOME="$(NOOP_HOME)" mill superscalar.runMain top.GenerateSimTop --target-dir build

# Generate SoC-level SimTop Verilog for Difftest
soc-sim-verilog:
	NOOP_HOME="$(PWD)/build/soc" mill superscalar.runMain top.GenerateSocSimTop --target-dir build/soc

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

soc-emu: soc-sim-verilog
	@$(MAKE) -C difftest emu \
		WITH_CHISELDB=0 \
		WITH_CONSTANTIN=0 \
		EMU_TRACE=$(EMU_TRACE) \
		NOOP_HOME=$(PWD)/build/soc \
		BUILD_DIR=$(PWD)/build/soc/build \
		SIM_TOP_V=$(PWD)/build/soc/SimTop.sv \
		NUM_CORES=1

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
	"$(SOC_EMU)" -i "$(abspath $(BINARY))" --diff "$(REF_SO)" -C "$(DIFFTEST_MAX_CYCLES)" $(DIFFTEST_EMU_ARGS)

soc-emu-run-debug: soc-emu
	@[ -n "$(BINARY)" ] || { echo "请通过 BINARY=/path/to/bin 指定程序"; exit 2; }
	@[ -x "$(SOC_EMU)" ] || { echo "缺少仿真器: $(SOC_EMU)"; exit 2; }
	@[ -f "$(REF_SO)" ] || { echo "缺少参考模型: $(REF_SO)"; exit 2; }
	"$(SOC_EMU)" -i "$(abspath $(BINARY))" --diff "$(REF_SO)" -C "$(DIFFTEST_MAX_CYCLES)" \
		--dump-wave-full --wave-path "$(SOC_DIFFTEST_WAVE_PATH)" $(DIFFTEST_EMU_ARGS)

# Run rv64ui riscv-tests and collect failures
riscv-test-rv64ui:
	$(call run_riscv_group,rv64ui,$(RV64UI_TESTS))

# Run rv64um riscv-tests and collect failures
riscv-test-rv64um:
	$(call run_riscv_group,rv64um,$(RV64UM_TESTS))

# Run rv64ui + rv64um riscv-tests and collect failures
riscv-test-rv64:
	$(call run_riscv_group,rv64,$(RV64UI_TESTS) $(RV64UM_TESTS))

# Print the latest failure list from the combined rv64 run
riscv-test-errors:
	@if [ -f "$(RISCV_TEST_OUT_DIR)/rv64.fail" ]; then \
		cat "$(RISCV_TEST_OUT_DIR)/rv64.fail"; \
	else \
		echo "没有找到 $(RISCV_TEST_OUT_DIR)/rv64.fail，请先执行 make riscv-test-rv64"; \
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
	@echo ""
	@echo "Difftest 集成："
	@echo "  make sim-verilog   - 生成裸核 SimTop Verilog"
	@echo "  make emu           - 构建裸核 Difftest 仿真器"
	@echo "  make emu-run BINARY=<bin>           - 运行裸核 Difftest 仿真"
	@echo "  make emu-run-debug BINARY=<bin>     - 运行裸核 Difftest 仿真并导出波形"
	@echo "  make soc-sim-verilog                - 生成 SoC 级 SimTop Verilog"
	@echo "  make soc-emu                        - 构建 SoC 级 Difftest 仿真器"
	@echo "  make soc-emu-run BINARY=<bin>       - 运行 SoC 级 Difftest 仿真"
	@echo "  make soc-emu-run-debug BINARY=<bin> - 运行 SoC 级 Difftest 仿真并导出波形"
	@echo "  make riscv-test-rv64ui - 运行 workload/riscv-tests/isa 下的全部 rv64ui 测试"
	@echo "  make riscv-test-rv64um - 运行 workload/riscv-tests/isa 下的全部 rv64um 测试"
	@echo "  make riscv-test-rv64   - 运行 rv64ui + rv64um，并汇总失败项"
	@echo "  make riscv-test-errors - 输出最近一次 rv64ui + rv64um 的失败列表"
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
