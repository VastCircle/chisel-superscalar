// Verilator 仿真主程序 - 类似 NEMU 的交互式调试器
#include <verilated.h>
#include "VSuperscalarCoreWithMem.h"
#include "memory.h"
#include "debug.h"
#include <iostream>
#include <string>
#include <vector>
#include <sstream>

// 全局变量
static VSuperscalarCoreWithMem *top;
static VerilatedContext *contextp;
static Memory *memory;
static uint64_t sim_time = 0;
static uint64_t inst_count = 0;
static bool is_running = false;

// 命令处理函数声明
void cmd_help();
void cmd_c(int n = -1);
void cmd_s(int n = 1);
void cmd_info(const std::string& subcmd);
void cmd_x(uint64_t addr, int n = 4);
void cmd_q();

// 时钟周期
void single_cycle() {
    // 上升沿
    top->clock = 1;
    top->eval();
    contextp->timeInc(1);
    sim_time++;
    
    // 下降沿
    top->clock = 0;
    top->eval();
    contextp->timeInc(1);
    sim_time++;
}

// 复位处理器
void reset(int n = 10) {
    top->reset = 1;
    for (int i = 0; i < n; i++) {
        single_cycle();
    }
    top->reset = 0;
    std::cout << "处理器已复位" << std::endl;
}

// 执行 n 个时钟周期
void execute_cycles(int n) {
    for (int i = 0; i < n && !contextp->gotFinish(); i++) {
        single_cycle();
        
        // 检测是否有指令提交（简化版，根据实际信号调整）
        // if (top->io_commit_valid) {
        //     inst_count++;
        // }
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
    std::cout << "命令列表：" << std::endl;
    std::cout << "  c [N]          - 运行 N 条指令（默认一直运行）" << std::endl;
    std::cout << "  s [N]          - 单步执行 N 条指令（默认1条）" << std::endl;
    std::cout << "  info r         - 显示寄存器状态" << std::endl;
    std::cout << "  info w         - 显示监视点" << std::endl;
    std::cout << "  x ADDR [N]     - 查看内存，N 为字数（默认4）" << std::endl;
    std::cout << "  q              - 退出" << std::endl;
    std::cout << "  help           - 显示此帮助" << std::endl;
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
        
        // 每1000个周期打印一次进度
        if (executed % 1000 == 0) {
            std::cout << "已执行 " << executed << " 个周期..." << std::endl;
        }
    }
    
    std::cout << "已执行 " << executed << " 个周期" << std::endl;
    is_running = false;
}

// 命令：s (step)
void cmd_s(int n) {
    std::cout << "单步执行 " << n << " 个周期" << std::endl;
    for (int i = 0; i < n && !contextp->gotFinish(); i++) {
        single_cycle();
        std::cout << "周期 " << (sim_time/2) << std::endl;
    }
}

// 命令：info
void cmd_info(const std::string& subcmd) {
    if (subcmd == "r") {
        std::cout << "=== 寄存器状态 ===" << std::endl;
        // 这里需要根据你的设计添加寄存器读取逻辑
        // 例如：如果有调试接口
        std::cout << "PC  = 0x" << std::hex << 0 << std::dec << std::endl;
        std::cout << "注：需要在设计中添加调试接口以读取寄存器" << std::endl;
    } else if (subcmd == "w") {
        std::cout << "监视点功能待实现" << std::endl;
    } else {
        std::cout << "未知的 info 子命令：" << subcmd << std::endl;
    }
}

// 命令：x (examine memory)
void cmd_x(uint64_t addr, int n) {
    std::cout << "查看内存 0x" << std::hex << addr << std::dec << ":" << std::endl;
    for (int i = 0; i < n; i++) {
        if (i % 4 == 0) {
            std::cout << "0x" << std::hex << (addr + i*4) << ": ";
        }
        // 这里需要添加内存读取逻辑
        std::cout << "00000000 ";
        if ((i + 1) % 4 == 0) {
            std::cout << std::endl;
        }
    }
    std::cout << std::dec << std::endl;
}

// 命令：q (quit)
void cmd_q() {
    std::cout << "退出仿真" << std::endl;
    contextp->gotFinish(true);
}

// 主循环
void main_loop() {
    std::string line;
    
    while (!contextp->gotFinish()) {
        std::cout << "(nemu) ";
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
        else if (cmd == "q") {
            cmd_q();
            break;
        }
        else {
            std::cout << "未知命令：" << cmd << " (输入 help 查看帮助)" << std::endl;
        }
    }
}

int main(int argc, char **argv) {
    // 初始化 Verilator
    contextp = new VerilatedContext;
    contextp->commandArgs(argc, argv);
    contextp->traceEverOn(true);
    
    // 创建顶层模块
    top = new VSuperscalarCoreWithMem(contextp);
    
    // 初始化内存
    memory = new Memory();
    
    std::cout << "========================================" << std::endl;
    std::cout << "  超标量处理器仿真器 (类 NEMU 界面)" << std::endl;
    std::cout << "========================================" << std::endl;
    std::cout << "输入 'help' 查看命令列表" << std::endl;
    std::cout << std::endl;
    
    // 复位
    reset();
    
    // 进入主循环
    main_loop();
    
    // 清理
    top->final();
    delete top;
    delete contextp;
    delete memory;
    
    return 0;
}

