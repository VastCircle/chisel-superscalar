#!/bin/bash

# Chisel 超标量处理器快速开始脚本

set -e

echo "=========================================="
echo "  Chisel 超标量处理器 - 快速开始"
echo "=========================================="
echo ""

# 检查 SBT 是否安装
if ! command -v sbt &> /dev/null; then
    echo "错误: 未找到 SBT，请先安装 SBT"
    echo "访问: https://www.scala-sbt.org/download.html"
    exit 1
fi

# 编译项目
echo "步骤 1/3: 编译项目..."
sbt compile

echo ""
echo "步骤 2/3: 运行测试..."
sbt "testOnly superscalar.CoreTest"

echo ""
echo "步骤 3/3: 生成 Verilog..."
sbt "runMain superscalar.GenerateVerilog"

echo ""
echo "=========================================="
echo "  ✓ 完成！"
echo "=========================================="
echo ""
echo "生成的 Verilog 文件位于: generated/"
echo ""
echo "后续步骤："
echo "  - 查看 generated/SuperscalarCoreWithMem.v"
echo "  - 修改 src/main/scala/superscalar/Config.scala 调整配置"
echo "  - 运行 'make test' 执行更多测试"
echo "  - 阅读 BUILD_COMMANDS.md 了解详细信息"
echo ""

