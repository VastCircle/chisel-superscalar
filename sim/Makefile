# Makefile for Frontend Testing with C Backend
# 专门用于前端测试的 Makefile
# 项目配置
TOP_MODULE = FrontendTopForCppTest
VERILOG_FILE = ../generated/$(TOP_MODULE).sv
BUILD_DIR = build_frontend
OBJ_DIR = $(BUILD_DIR)/obj_dir

# Verilator 配置
VERILATOR = verilator
VERILATOR_FLAGS = \
	--cc \
	--exe \
	--build \
	--top-module $(TOP_MODULE) \
	-O3 \
	--x-assign fast \
	--x-initial fast \
	--noassert \
	--trace \
	--threads 4 \
	-Wno-fatal \
	-Wno-WIDTH \
	-Wno-UNUSED \
	-Wno-BLKSEQ \
	-Wno-CASEINCOMPLETE

# C++ 配置
CXX = g++
CXXFLAGS = -std=c++17 -O3 -Wall -g
INCLUDES = -I$(OBJ_DIR) -I/usr/share/verilator/include

# 测试程序
TESTS = \
	frontend_nemu_backend

# 后端模块源文件
BACKEND_SRCS = \
	csrc/backend/cpu.c \
	csrc/backend/decode.c \
	csrc/backend/exec.c \
	csrc/backend/memory.c

# 目标
.PHONY: all clean run-c run-mock run-exec run-nemu wave-c wave-mock wave-exec wave-nemu help generate

all: $(addprefix $(BUILD_DIR)/, $(TESTS))

# 生成 Verilog（如果需要）
generate:
	@echo "========================================"
	@echo "生成前端 Verilog..."
	@echo "========================================"
	@cd .. && sbt "runMain superscalar.frontend.FrontendTopForCppTestMain"
	@echo "✓ Verilog 生成完成"



# 构建 NEMU 风格后端测试
$(BUILD_DIR)/frontend_nemu_backend: $(VERILOG_FILE) csrc/frontend_with_nemu_backend.cpp $(BACKEND_SRCS)
	@echo "========================================"
	@echo "构建前端 NEMU 风格后端测试..."
	@echo "========================================"
	@mkdir -p $(BUILD_DIR)
	$(VERILATOR) $(VERILATOR_FLAGS) \
		-CFLAGS "$(CXXFLAGS)" \
		-Mdir $(OBJ_DIR)_nemu \
		-o ../../frontend_nemu_backend \
		$(VERILOG_FILE) \
		../../csrc/frontend_with_nemu_backend.cpp \
		$(addprefix ../../, $(BACKEND_SRCS))
	@echo "✓ NEMU 风格后端测试构建完成"

run-nemu: $(BUILD_DIR)/frontend_nemu_backend
	@echo "运行前端 NEMU 风格后端测试..."
	@./frontend_nemu_backend

wave-nemu: $(BUILD_DIR)/frontend_nemu_backend
	@echo "运行前端 NEMU 风格后端测试（启用波形）..."
	@./frontend_nemu_backend -w


# 清理
clean:
	@echo "清理前端测试构建文件..."
	@rm -rf $(BUILD_DIR)
	@echo "✓ 清理完成"

# 帮助信息
help:
	@echo "前端测试 Makefile"
	@echo "=================="
	@echo ""
	@echo "构建目标："
	@echo "  all                    - 构建所有测试程序"
	@echo "  frontend_c_backend     - 构建 C 后端测试"
	@echo "  frontend_mock_backend  - 构建 Mock 后端测试"
	@echo "  frontend_exec_backend  - 构建执行后端测试"
	@echo ""
	@echo "运行目标："
	@echo "  run-c                  - 运行 C 后端测试"
	@echo "  run-mock               - 运行 Mock 后端测试"
	@echo "  run-exec               - 运行执行后端测试"
	@echo "  test-all               - 运行所有测试"
	@echo ""
	@echo "波形跟踪："
	@echo "  wave-c                 - 运行 C 后端测试（启用波形）"
	@echo "  wave-mock              - 运行 Mock 后端测试（启用波形）"
	@echo "  wave-exec              - 运行执行后端测试（启用波形）"
	@echo ""
	@echo "其他："
	@echo "  generate               - 生成前端 Verilog"
	@echo "  clean                  - 清理构建文件"
	@echo "  help                   - 显示此帮助信息"
	@echo ""
	@echo "使用示例："
	@echo "  make -f Makefile.frontend all      # 构建所有测试"
	@echo "  make -f Makefile.frontend run-c    # 运行 C 后端测试"
	@echo "  make -f Makefile.frontend wave-c   # 运行 C 后端测试并生成波形"
	@echo ""
	@echo "注意："
	@echo "  - 确保已经生成了 FrontendTopForCppTest.sv"
	@echo "  - 波形文件将保存在 build_frontend/ 目录下"
	@echo "  - 如果遇到编译错误，请检查 Verilog 文件路径"

