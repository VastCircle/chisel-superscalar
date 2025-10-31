# Verilator 仿真 Makefile

# 配置
VERILATOR = verilator
VERILATOR_FLAGS = --cc --exe --build --trace
VERILATOR_FLAGS += -Wall -Wno-fatal
VERILATOR_FLAGS += --top-module SuperscalarCoreWithMem
VERILATOR_FLAGS += -I../generated

# 目录
VERILOG_DIR = ../generated
CSRC_DIR = csrc
BUILD_DIR = build
OBJ_DIR = $(BUILD_DIR)/obj_dir

# 源文件
VERILOG_SRCS = $(VERILOG_DIR)/SuperscalarCoreWithMem.sv
CPP_SRCS = $(CSRC_DIR)/sim_main_simdram.cpp \
           $(CSRC_DIR)/memory.cpp \
           $(CSRC_DIR)/simdram.cpp \
           $(CSRC_DIR)/debug.cpp

# 目标
TARGET = $(BUILD_DIR)/simulation

# C++ 编译选项
CXXFLAGS = -std=c++14 -Wall -g -O2

.PHONY: all sim clean run help

all: sim

# 编译仿真器
sim: $(VERILOG_SRCS) $(CPP_SRCS)
	@echo "编译 Verilator 仿真器..."
	@mkdir -p $(BUILD_DIR)
	$(VERILATOR) $(VERILATOR_FLAGS) \
		-CFLAGS "$(CXXFLAGS)" \
		--Mdir $(OBJ_DIR) \
		-o ../../$(TARGET) \
		$(VERILOG_SRCS) \
		$(CPP_SRCS)
	@echo "仿真器编译完成: $(TARGET)"

# 运行仿真
run: sim
	@echo "启动仿真器..."
	$(TARGET)

# 运行带波形输出
run-trace: sim
	@echo "启动仿真器（生成波形）..."
	$(TARGET) +trace

# 清理
clean:
	rm -rf $(BUILD_DIR)
	@echo "清理完成"

# 帮助
help:
	@echo "Verilator 仿真 Makefile"
	@echo ""
	@echo "目标："
	@echo "  make sim         - 编译仿真器"
	@echo "  make run         - 编译并运行仿真器"
	@echo "  make run-trace   - 编译并运行仿真器（生成波形）"
	@echo "  make clean       - 清理编译产物"
	@echo "  make help        - 显示此帮助"
	@echo ""
	@echo "生成的 Verilog 文件应在: $(VERILOG_DIR)/"
	@echo "仿真器可执行文件: $(TARGET)"

.DEFAULT_GOAL := sim

