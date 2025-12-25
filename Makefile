# Makefile for Chisel Superscalar Processor

SBT = sbt
CHISEL_FLAGS = 

.PHONY: all compile test verilog clean help sim sim-run sim-clean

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
	mill superscalar.runMain top.GenerateSimTop --target-dir build

# Build Difftest simulator with Verilator
emu: sim-verilog
	@$(MAKE) -C difftest emu \
		WITH_CHISELDB=0 \
		WITH_CONSTANTIN=0 \
		BUILD_DIR=$(PWD)/build \
		SIM_TOP_V=$(PWD)/build/SimTop.sv \
		NUM_CORES=1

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
	@echo "  make sim-verilog   - 生成 SimTop Verilog"
	@echo "  make emu           - 构建 Difftest 仿真器"
	@echo ""
	@echo "清理："
	@echo "  make clean         - 清理 Chisel 构建文件"
	@echo "  make help          - 显示此帮助信息"

