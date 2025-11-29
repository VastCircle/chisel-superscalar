#!/bin/bash

# 前端测试 - 使用 bin 文件
# 用法示例：
#   ./run_with_bin.sh program.bin           # 加载到默认地址 0x80000000
#   ./run_with_bin.sh program.bin -w        # 加载并启用波形
#   ./run_with_bin.sh program.bin -a 0x80000000  # 指定加载地址

set -e

# 检查参数
if [ $# -lt 1 ]; then
    echo "用法: $0 <bin_file> [options]"
    echo "选项:"
    echo "  -w, --wave          启用波形输出"
    echo "  -a, --addr <addr>   指定加载地址（默认：0x80000000）"
    exit 1
fi

BIN_FILE=$1
shift

# 检查文件是否存在
if [ ! -f "$BIN_FILE" ]; then
    echo "错误：文件不存在: $BIN_FILE"
    exit 1
fi

# 构建项目（如果需要）
if [ ! -f "frontend_nemu_backend" ]; then
    echo "构建测试程序..."
    ./test_frontend_cpp.sh
fi

# 运行测试
echo "========================================="
echo "  前端测试 - 加载 bin 文件"
echo "========================================="
echo "文件: $BIN_FILE"
echo ""

./frontend_nemu_backend -f "$BIN_FILE" "$@"
