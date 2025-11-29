#!/bin/bash

# 前端测试运行脚本
# 用于快速编译和运行前端 C 后端测试

set -e  # 遇到错误时退出

# 颜色定义
RED='\033[0;31m'
GREEN='\033[0;32m'
YELLOW='\033[1;33m'
BLUE='\033[0;34m'
NC='\033[0m' # No Color

# 打印带颜色的消息
print_info() {
    echo -e "${BLUE}[INFO]${NC} $1"
}

print_success() {
    echo -e "${GREEN}[SUCCESS]${NC} $1"
}

print_warning() {
    echo -e "${YELLOW}[WARNING]${NC} $1"
}

print_error() {
    echo -e "${RED}[ERROR]${NC} $1"
}

# 显示帮助信息
show_help() {
    echo "前端测试运行脚本"
    echo "================"
    echo ""
    echo "用法: $0 [选项] [测试类型]"
    echo ""
    echo "测试类型:"
    echo "  c        - 运行 C 后端测试（默认）"
    echo "  mock     - 运行 Mock 后端测试"
    echo "  exec     - 运行执行后端测试"
    echo "  all      - 运行所有测试"
    echo ""
    echo "选项:"
    echo "  -w, --wave     启用波形跟踪"
    echo "  -c, --clean    运行前先清理"
    echo "  -g, --generate 重新生成 Verilog"
    echo "  -h, --help     显示此帮助信息"
    echo ""
    echo "示例:"
    echo "  $0                    # 运行 C 后端测试"
    echo "  $0 -w c              # 运行 C 后端测试并启用波形"
    echo "  $0 -c -g all         # 清理、生成、运行所有测试"
    echo ""
}

# 检查依赖
check_dependencies() {
    print_info "检查依赖..."
    
    if ! command -v verilator &> /dev/null; then
        print_error "Verilator 未安装或不在 PATH 中"
        exit 1
    fi
    
    if ! command -v g++ &> /dev/null; then
        print_error "g++ 未安装或不在 PATH 中"
        exit 1
    fi
    
    print_success "依赖检查通过"
}

# 生成 Verilog
generate_verilog() {
    print_info "生成前端 Verilog..."
    
    cd ..
    if ! sbt "runMain superscalar.frontend.FrontendTopForCppTestMain" > /dev/null 2>&1; then
        print_error "Verilog 生成失败"
        exit 1
    fi
    cd sim
    
    print_success "Verilog 生成完成"
}

# 检查 Verilog 文件
check_verilog() {
    VERILOG_FILE="../generated/FrontendTopForCppTest.sv"
    
    if [ ! -f "$VERILOG_FILE" ]; then
        print_warning "Verilog 文件不存在: $VERILOG_FILE"
        print_info "尝试生成 Verilog..."
        generate_verilog
    else
        print_info "找到 Verilog 文件: $VERILOG_FILE"
    fi
}

# 构建测试
build_test() {
    local test_type=$1
    local makefile="Makefile.frontend"
    
    print_info "构建 $test_type 测试..."
    
    if ! make -f $makefile "build_frontend/frontend_${test_type}_backend"; then
        print_error "$test_type 测试构建失败"
        exit 1
    fi
    
    print_success "$test_type 测试构建完成"
}

# 运行测试
run_test() {
    local test_type=$1
    local enable_wave=$2
    
    print_info "运行 $test_type 测试..."
    
    cd build_frontend
    
    local cmd="./frontend_${test_type}_backend"
    if [ "$enable_wave" = "true" ]; then
        cmd="$cmd -w"
        print_info "波形跟踪已启用"
    fi
    
    print_info "执行命令: $cmd"
    echo "========================================"
    
    if ! $cmd; then
        print_error "$test_type 测试运行失败"
        cd ..
        exit 1
    fi
    
    cd ..
    print_success "$test_type 测试运行完成"
    
    if [ "$enable_wave" = "true" ]; then
        local wave_file="build_frontend/frontend_${test_type}_backend.vcd"
        if [ -f "$wave_file" ]; then
            print_success "波形文件已生成: $wave_file"
        fi
    fi
}

# 主函数
main() {
    local test_type="c"
    local enable_wave=false
    local clean_first=false
    local generate_first=false
    
    # 解析命令行参数
    while [[ $# -gt 0 ]]; do
        case $1 in
            -w|--wave)
                enable_wave=true
                shift
                ;;
            -c|--clean)
                clean_first=true
                shift
                ;;
            -g|--generate)
                generate_first=true
                shift
                ;;
            -h|--help)
                show_help
                exit 0
                ;;
            c|mock|exec|all)
                test_type=$1
                shift
                ;;
            *)
                print_error "未知参数: $1"
                show_help
                exit 1
                ;;
        esac
    done
    
    print_info "前端测试运行脚本启动"
    print_info "测试类型: $test_type"
    print_info "波形跟踪: $enable_wave"
    
    # 检查依赖
    check_dependencies
    
    # 清理（如果需要）
    if [ "$clean_first" = "true" ]; then
        print_info "清理构建文件..."
        make -f Makefile.frontend clean
        print_success "清理完成"
    fi
    
    # 生成 Verilog（如果需要）
    if [ "$generate_first" = "true" ]; then
        generate_verilog
    else
        check_verilog
    fi
    
    # 运行测试
    if [ "$test_type" = "all" ]; then
        for t in c mock exec; do
            build_test $t
            run_test $t $enable_wave
            echo ""
        done
        print_success "所有测试完成"
    else
        build_test $test_type
        run_test $test_type $enable_wave
    fi
    
    print_success "脚本执行完成"
}

# 运行主函数
main "$@"
