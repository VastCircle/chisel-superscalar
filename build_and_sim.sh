#!/bin/bash
# 一键构建和运行仿真脚本

set -e

echo "========================================"
echo "超标量处理器 - 构建和仿真脚本"
echo "========================================"
echo ""

# 步骤 1: 生成 Verilog
echo "步骤 1/3: 生成 Verilog 代码..."
sbt "runMain superscalar.GenerateVerilogSim"
echo ""

# 检查 Verilog 是否生成成功
if [ ! -f "generated/SuperscalarCoreWithSimPeripherals.sv" ]; then
    echo "错误：Verilog 代码生成失败"
    exit 1
fi

# 步骤 2: 构建仿真器
echo "步骤 2/3: 构建 Verilator 仿真器..."
cd sim

# 使用新的 Makefile
if [ -f "Makefile.new" ]; then
    cp Makefile.new Makefile
fi

make clean
make

echo ""

# 步骤 3: 运行仿真
echo "步骤 3/3: 运行仿真器..."
echo ""

# 检查是否指定了程序文件
if [ $# -gt 0 ]; then
    echo "加载程序: $1"
    ./build/simulation "$@"
else
    echo "进入交互模式（未指定程序文件）"
    echo "提示：使用 'load' 命令加载程序"
    echo ""
    ./build/simulation
fi

