#!/bin/bash

# 前端测试脚本 - C++ 模拟后端
#
# 用法：
#   ./test_frontend_cpp.sh              # 基本测试
#   ./test_frontend_cpp.sh -b           # 背压测试
#   ./test_frontend_cpp.sh -r           # 重定向测试
#   ./test_frontend_cpp.sh -w           # 生成波形
#   ./test_frontend_cpp.sh -b -r -w     # 组合测试
#   ./test_frontend_cpp.sh -n 500       # 指定接收指令数

set -e

echo "========================================="
echo "  前端测试 - C++ 模拟后端"
echo "========================================="
echo ""

# 颜色定义
GREEN='\033[0;32m'
YELLOW='\033[1;33m'
RED='\033[0;31m'
NC='\033[0m' # No Color

# 步骤 1: 生成 Verilog
echo -e "${YELLOW}[1/3] 生成 Verilog...${NC}"
mill superscalar.runMain superscalar.frontend.GenerateFrontendTopForCppTest

if [ $? -ne 0 ]; then
    echo -e "${RED}✗ Verilog 生成失败${NC}"
    exit 1
fi
echo -e "${GREEN}✓ Verilog 生成成功${NC}"
echo ""

# 步骤 2: 编译 Verilator 仿真
echo -e "${YELLOW}[2/3] 编译 Verilator 仿真...${NC}"
cd sim


# 检查生成的 Verilog 文件
if [ ! -f "../generated/FrontendTopForCppTest.sv" ]; then
    echo -e "${RED}✗ 找不到生成的 Verilog 文件${NC}"
    exit 1
fi


make wave-nemu


# 步骤 3: 运行测试
echo -e "${YELLOW}[3/3] 运行测试...${NC}"
echo ""

TEST_RESULT=$?

echo ""
if [ $TEST_RESULT -eq 0 ]; then
    echo -e "${GREEN}=========================================${NC}"
    echo -e "${GREEN}  测试完成${NC}"
    echo -e "${GREEN}=========================================${NC}"
else
    echo -e "${RED}=========================================${NC}"
    echo -e "${RED}  测试失败${NC}"
    echo -e "${RED}=========================================${NC}"
fi

# 如果生成了波形文件，提示用户
if [ -f "frontend_test.vcd" ]; then
    echo ""
    echo -e "${GREEN}波形文件已生成: sim/frontend_test.vcd${NC}"
    echo "查看波形: gtkwave sim/frontend_test.vcd"
fi

# 如果生成了 trace 文件，提示用户
if [ -f "frontend_trace.csv" ]; then
    echo -e "${GREEN}Trace 文件已生成: sim/frontend_trace.csv${NC}"
fi

cd ..
exit $TEST_RESULT
