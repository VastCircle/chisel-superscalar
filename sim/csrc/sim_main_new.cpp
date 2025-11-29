// Verilator 仿真主程序 - 集成 SimDRAM 和 UART
#include <verilated.h>
#include <verilated_vcd_c.h>
#include "VSuperscalarCoreWithSimPeripherals.h"
#include "simdram.h"
#include "simuart.h"
#include <iostream>
#include <string>
#include <vector>
#include <sstream>
#include <iomanip>

// 全局变量
static VSuperscalarCoreWithSimPeripherals *top;
static VerilatedContext *contextp;
static VerilatedVcdC *tfp = nullptr;
static SimDRAM *simdram;
static SimUART *uart;
static uint64_t sim_time = 0;
static uint64_t cycle_count = 0;
static bool is_running = false;
static bool wave_enabled = false;

// 命令处理函数声明
void cmd_help();
void cmd_c(int n = -1);
void cmd_s(int n = 1);
void cmd_info(const std::string& subcmd);
void cmd_x(uint64_t addr, int n = 4);
void cmd_load(const std::string& filename, uint64_t addr = 0x80000000);
void cmd_q();

// 时钟周期
void single_cycle() {
    // 上升沿
    top->clock = 1;
    top->eval();
    if (wave_enabled && tfp) tfp->dump(sim_time);
    contextp->timeInc(1);
    sim_time++;
    
    // 下降沿
    top->clock = 0;
    top->eval();
    if (wave_enabled && tfp) tfp->dump(sim_time);
    contextp->timeInc(1);
    sim_time++;
    
    cycle_count++;
}

// 复位处理器
void reset(int n = 10) {
    top->reset = 1;
    for (int i = 0; i < n; i++) {
        single_cycle();
    }
    top->reset = 0;
    std::cout << "✓ 处理器已复位" << std::endl;
}

// 执行 n 个时钟周期
void execute_cycles(int n) {
    for (int i = 0; i < n && !contextp->gotFinish(); i++) {
        single_cycle();
    }
}

// 命令行解析
std::vector<std::string> parse_command(const std::string& line) {
    std::vector<std::string> tokens;
    std::istringstream iss(line);
    std::string token;
    while (iss >> token) {
        tokens.push_back(token);
    }
    return tokens;
}

// 命令：help
void cmd_help() {
    std::cout << "\n命令列表：" << std::endl;
    std::cout << "  c [N]              - 运行 N 个周期（默认一直运行）" << std::endl;
    std::cout << "  s [N]              - 单步执行 N 个周期（默认1）" << std::endl;
    std::cout << "  info r             - 显示寄存器状态" << std::endl;
    std::cout << "  info w             - 显示监视点" << std::endl;
    std::cout << "  x ADDR [N]         - 查看内存，N 为字数（默认4）" << std::endl;
    std::cout << "  load FILE [ADDR]   - 加载程序到内存（默认地址 0x80000000）" << std::endl;
    std::cout << "  q                  - 退出" << std::endl;
    std::cout << "  help               - 显示此帮助" << std::endl;
    std::cout << std::endl;
}

// 命令：c (continue)
void cmd_c(int n) {
    is_running = true;
    int executed = 0;
    
    std::cout << (n > 0 ? "运行 " + std::to_string(n) + " 个周期..." : "持续运行...") << std::endl;
    
    while (is_running && !contextp->gotFinish()) {
        single_cycle();
        executed++;
        
        if (n > 0 && executed >= n) {
            break;
        }
        
        // 每10000个周期打印一次进度
        if (executed % 10000 == 0) {
            std::cout << "已执行 " << executed << " 个周期..." << std::endl;
        }
    }
    
    std::cout << "✓ 已执行 " << executed << " 个周期，总周期数: " << cycle_count << std::endl;
    is_running = false;
}

// 命令：s (step)
void cmd_s(int n) {
    std::cout << "单步执行 " << n << " 个周期" << std::endl;
    for (int i = 0; i < n && !contextp->gotFinish(); i++) {
        single_cycle();
        
        // 显示当前 PC
        std::cout << "周期 " << cycle_count 
                  << ", PC = 0x" << std::hex << (uint64_t)top->io_debug_pc << std::dec 
                  << std::endl;
    }
}

// 命令：info
void cmd_info(const std::string& subcmd) {
    if (subcmd == "r") {
        std::cout << "\n=== 寄存器状态 ===" << std::endl;
        std::cout << "PC  = 0x" << std::hex << (uint64_t)top->io_debug_pc << std::dec << std::endl;
        std::cout << "周期数 = " << cycle_count << std::endl;
        std::cout << "\n注：需要在设计中添加更多调试接口以读取所有寄存器" << std::endl;
    } else if (subcmd == "w") {
        std::cout << "监视点功能待实现" << std::endl;
    } else {
        std::cout << "未知的 info 子命令：" << subcmd << std::endl;
    }
}

// 命令：x (examine memory)
void cmd_x(uint64_t addr, int n) {
    std::cout << "\n查看内存 @ 0x" << std::hex << addr << std::dec << ":" << std::endl;
    simdram->dump_memory(addr, n * 4);
}

// 命令：load (load program)
void cmd_load(const std::string& filename, uint64_t addr) {
    // 检测文件类型（C++17 兼容）
    bool is_hex = filename.size() >= 4 && 
                  filename.substr(filename.size() - 4) == ".hex";
    
    if (is_hex) {
        if (simdram->load_hex(filename.c_str(), addr)) {
            std::cout << "✓ 程序已加载" << std::endl;
        }
    } else {
        if (simdram->load_image(filename.c_str(), addr)) {
            std::cout << "✓ 程序已加载" << std::endl;
        }
    }
}

// 命令：q (quit)
void cmd_q() {
    std::cout << "退出仿真" << std::endl;
    std::cout << "总周期数: " << cycle_count << std::endl;
    contextp->gotFinish(true);
}

// 主循环
void main_loop() {
    std::string line;
    
    while (!contextp->gotFinish()) {
        std::cout << "(sim) ";
        if (!std::getline(std::cin, line)) {
            break;
        }
        
        if (line.empty()) {
            continue;
        }
        
        auto tokens = parse_command(line);
        if (tokens.empty()) {
            continue;
        }
        
        std::string cmd = tokens[0];
        
        if (cmd == "help" || cmd == "h") {
            cmd_help();
        }
        else if (cmd == "c") {
            int n = -1;
            if (tokens.size() > 1) {
                n = std::stoi(tokens[1]);
            }
            cmd_c(n);
        }
        else if (cmd == "s") {
            int n = 1;
            if (tokens.size() > 1) {
                n = std::stoi(tokens[1]);
            }
            cmd_s(n);
        }
        else if (cmd == "info") {
            if (tokens.size() > 1) {
                cmd_info(tokens[1]);
            } else {
                std::cout << "info 命令需要参数（r/w）" << std::endl;
            }
        }
        else if (cmd == "x") {
            if (tokens.size() > 1) {
                uint64_t addr = std::stoull(tokens[1], nullptr, 0);
                int n = 4;
                if (tokens.size() > 2) {
                    n = std::stoi(tokens[2]);
                }
                cmd_x(addr, n);
            } else {
                std::cout << "x 命令需要地址参数" << std::endl;
            }
        }
        else if (cmd == "load") {
            if (tokens.size() > 1) {
                std::string filename = tokens[1];
                uint64_t addr = 0x80000000;
                if (tokens.size() > 2) {
                    addr = std::stoull(tokens[2], nullptr, 0);
                }
                cmd_load(filename, addr);
            } else {
                std::cout << "load 命令需要文件名参数" << std::endl;
            }
        }
        else if (cmd == "q" || cmd == "quit") {
            cmd_q();
            break;
        }
        else {
            std::cout << "未知命令：" << cmd << " (输入 help 查看帮助)" << std::endl;
        }
    }
}

void print_banner() {
    std::cout << "\n";
    std::cout << "========================================" << std::endl;
    std::cout << "  超标量处理器仿真器 v2.0" << std::endl;
    std::cout << "  带 SimDRAM 和 UART 支持" << std::endl;
    std::cout << "========================================" << std::endl;
    std::cout << std::endl;
    std::cout << "功能特性:" << std::endl;
    std::cout << "  • SimDRAM: 128MB 内存模拟" << std::endl;
    std::cout << "  • UART: 串口输出到终端" << std::endl;
    std::cout << "  • 交互式调试界面" << std::endl;
    std::cout << std::endl;
    std::cout << "内存映射:" << std::endl;
    std::cout << "  0x80000000 - 0x87FFFFFF: 内存 (128MB)" << std::endl;
    std::cout << "  0x10000000 - 0x100000FF: UART" << std::endl;
    std::cout << std::endl;
    std::cout << "输入 'help' 查看命令列表" << std::endl;
    std::cout << std::endl;
}

int main(int argc, char **argv) {
    // 解析命令行参数
    bool enable_wave = false;
    const char *program_file = nullptr;
    uint64_t load_addr = 0x80000000;
    
    for (int i = 1; i < argc; i++) {
        std::string arg = argv[i];
        if (arg == "-w" || arg == "--wave") {
            enable_wave = true;
        } else if (arg == "-a" || arg == "--addr") {
            if (i + 1 < argc) {
                load_addr = std::stoull(argv[++i], nullptr, 0);
            }
        } else if (!program_file) {
            program_file = argv[i];
        }
    }
    
    // 初始化 Verilator
    contextp = new VerilatedContext;
    contextp->commandArgs(argc, argv);
    contextp->traceEverOn(true);
    
    // 创建顶层模块
    top = new VSuperscalarCoreWithSimPeripherals(contextp);
    
    // 初始化 SimDRAM
    simdram = new SimDRAM(128 * 1024 * 1024);
    
    // 初始化 UART
    uart = new SimUART();
    
    // 启用波形跟踪
    if (enable_wave) {
        tfp = new VerilatedVcdC;
        top->trace(tfp, 99);
        tfp->open("wave.vcd");
        wave_enabled = true;
        std::cout << "✓ 波形跟踪已启用: wave.vcd" << std::endl;
    }
    
    // 打印横幅
    print_banner();
    
    // 加载程序
    if (program_file) {
        std::string filename = program_file;
        bool is_hex = filename.size() >= 4 && 
                      filename.substr(filename.size() - 4) == ".hex";
        
        if (is_hex) {
            simdram->load_hex(program_file, load_addr);
        } else {
            simdram->load_image(program_file, load_addr);
        }
    } else {
        std::cout << "提示：未指定程序文件，使用 'load' 命令加载程序" << std::endl;
    }
    
    // 复位
    reset();
    
    std::cout << "\n--- UART 输出开始 ---\n" << std::endl;
    
    // 进入主循环
    main_loop();
    
    std::cout << "\n--- UART 输出结束 ---\n" << std::endl;
    
    // 清理
    top->final();
    if (tfp) {
        tfp->close();
        delete tfp;
    }
    delete top;
    delete contextp;
    delete simdram;
    delete uart;
    
    return 0;
}

