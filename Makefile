# Makefile for Chisel Superscalar Processor

SBT = sbt
CHISEL_FLAGS = 
NOOP_HOME ?= $(CURDIR)
EMU ?= $(CURDIR)/build/verilator-compile/emu
SOC_EMU ?= $(CURDIR)/build/soc/build/verilator-compile/emu
REF_SO ?= $(CURDIR)/riscv64-nemu-interpreter-so
BOOTROM_DIR ?= $(CURDIR)/bootrom
BOOTROM_IMG ?= $(BOOTROM_DIR)/bootrom.img
DIFFTEST_MAX_CYCLES ?= 10000000
DIFFTEST_WAVE_PATH ?= $(CURDIR)/build/latest.fst
SOC_DIFFTEST_WAVE_PATH ?= $(CURDIR)/build/soc/build/latest.fst
EMU_TRACE ?= fst
DIFFTEST_EMU_ARGS ?=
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
RISCV_TEST_MAX_CYCLES ?= 500000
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
			emu emu-run emu-run-debug soc-sim-verilog soc-dts soc-emu soc-emu-p2e soc-emu-run soc-emu-run-debug \
		riscv-test-rv64ui riscv-test-rv64um riscv-test-rv64 riscv-test-errors \
		soc-riscv-test-rv64ui soc-riscv-test-rv64um soc-riscv-test-rv64 soc-riscv-test-errors \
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
soc-sim-verilog: bootrom
	NOOP_HOME="$(PWD)/build/soc" mill superscalar.runMain top.GenerateSocSimTop --target-dir build/soc \
		--difftest-config "$(SOC_DIFFTEST_CONFIG)"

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

soc-emu: soc-sim-verilog
	@$(MAKE) -C difftest emu \
		WITH_CHISELDB=0 \
		WITH_CONSTANTIN=0 \
		EMU_TRACE=$(EMU_TRACE) \
		NOOP_HOME=$(PWD)/build/soc \
		BUILD_DIR=$(PWD)/build/soc/build \
		SIM_TOP_V=$(PWD)/build/soc/SimTop.sv \
		RTL_INCLUDE="$(PWD)/build/soc/uart_blackboxes.f" \
		NUM_CORES=1

# Generate the hardware-memory SoC RTL consumed by p2e-runner.  The regular
# soc-emu target remains DPI-backed for Verilator; this target exposes the
# 256-bit external memory AXI port required by the P2E DDR shell.
soc-emu-p2e: bootrom
	@mkdir -p build/soc/p2e
	NOOP_HOME="$(PWD)/build/soc/p2e" mill superscalar.runMain top.GenerateSocSimTop --target-dir build/soc/p2e \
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
soc-riscv-test-rv64ui: EMU := $(SOC_EMU)
soc-riscv-test-rv64ui: RISCV_TEST_OUT_DIR := $(SOC_RISCV_TEST_OUT_DIR)
soc-riscv-test-rv64ui:
	$(call run_riscv_group,rv64ui,$(RV64UI_TESTS))

# Run rv64um riscv-tests and collect failures
riscv-test-rv64um:
	$(call run_riscv_group,rv64um,$(RV64UM_TESTS))

# Run rv64um riscv-tests with the SoC simulator and collect failures
soc-riscv-test-rv64um: EMU := $(SOC_EMU)
soc-riscv-test-rv64um: RISCV_TEST_OUT_DIR := $(SOC_RISCV_TEST_OUT_DIR)
soc-riscv-test-rv64um:
	$(call run_riscv_group,rv64um,$(RV64UM_TESTS))

# Run rv64ui + rv64um riscv-tests and collect failures
riscv-test-rv64:
	$(call run_riscv_group,rv64,$(RV64UI_TESTS) $(RV64UM_TESTS))

# Run rv64ui + rv64um riscv-tests with the SoC simulator and collect failures
soc-riscv-test-rv64: EMU := $(SOC_EMU)
soc-riscv-test-rv64: RISCV_TEST_OUT_DIR := $(SOC_RISCV_TEST_OUT_DIR)
soc-riscv-test-rv64:
	$(call run_riscv_group,rv64,$(RV64UI_TESTS) $(RV64UM_TESTS))

# Run any riscv-test subgroup matched by file prefix, e.g. rv64ui-p / rv64ui-v / rv64ua-v
riscv-test-%: FORCE
	$(call run_riscv_group,$*,$(call find_riscv_tests,$*))

# Run any riscv-test subgroup with the SoC simulator, e.g. rv64ui-p / rv64ui-v / rv64ua-v
soc-riscv-test-%: EMU := $(SOC_EMU)
soc-riscv-test-%: RISCV_TEST_OUT_DIR := $(SOC_RISCV_TEST_OUT_DIR)
soc-riscv-test-%: FORCE
	$(call run_riscv_group,$*,$(call find_riscv_tests,$*))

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
	@echo "  make linux-image                    - 构建 Superscalar Linux Image"
	@echo "  make opensbi-payload                - 用 Linux Image + SoC DTB 构建 OpenSBI fw_payload.bin"
	@echo "  make linux-payload                  - 一键构建 Linux Image + SoC DTB + OpenSBI fw_payload.bin"
	@echo "      可选: FW_FDT_PATH=/abs/path/to/file.dtb  - 用指定 DTB 覆盖默认 SoC DTB"
	@echo "  make bootrom                         - 编译项目私有 BootROM 镜像"
	@echo "  make soc-sim-verilog                - 生成 SoC 级 SimTop Verilog"
	@echo "  make soc-emu                        - 构建 SoC 级 Difftest 仿真器"
	@echo "  make soc-emu-p2e                    - 生成带外部 DDR AXI 的 P2E SoC RTL"
	@echo "  make soc-emu-run BINARY=<bin>       - 运行 SoC 级 Difftest 仿真"
	@echo "  make soc-emu-run-debug BINARY=<bin> - 运行 SoC 级 Difftest 仿真并导出波形"
	@echo "  make riscv-test-rv64ui - 运行 workload/riscv-tests/isa 下的全部 rv64ui 测试"
	@echo "  make soc-riscv-test-rv64ui          - 运行 SoC 级 rv64ui 测试"
	@echo "  make riscv-test-rv64um - 运行 workload/riscv-tests/isa 下的全部 rv64um 测试"
	@echo "  make soc-riscv-test-rv64um          - 运行 SoC 级 rv64um 测试"
	@echo "  make riscv-test-rv64ui-p            - 运行任意更细分前缀分组，例如 rv64ui-p / rv64ui-v / rv64ua-v"
	@echo "  make soc-riscv-test-rv64ui-v        - SoC 级运行任意更细分前缀分组"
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
