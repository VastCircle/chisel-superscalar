// Verilator 仿真主程序 - 使用 SimDRAM
#include <verilated.h>
#include "VSuperscalarCoreWithSimDRAM.h"
#include "simdram.h"
#include "debug.h"
#include <iostream>
#include <string>
#include <vector>
#include <sstream>

// 全局变量
static VSuperscalarCoreWithSimDRAM *top;
static VerilatedContext *contextp;
static SimDRAM *simdram;
static uint64_t sim_time = 0;
static uint64_t cycle_count = 0;
static bool is_running = false;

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
    contextp->timeInc(1);
    sim_time++;
    
    // 下降沿
    top->clock = 0;
    top->eval();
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
    std::cout << "\n=== 命令列表 ===" << std::endl;
    std::cout << "  c [N]          - 运行 N 个周期（默认一直运行）" << std::endl;
    std::cout << "  s [N]          - 单步执行 N 个周期（默认1个）" << std::endl;
    std::cout << "  info r         - 显示寄存器状态（需要调试接口支持）" << std::endl;
    std::cout << "  info w         - 显示监视点" << std::endl;
    std::cout << "  x ADDR [N]     - 查看内存，ADDR 为地址，N 为字数（默认4）" << std::endl;
    std::cout << "  load FILE [ADDR] - 加载程序文件到内存" << std::endl;
    std::cout << "                     支持 .bin（二进制）和 .hex（十六进制文本）" << std::endl;
    std::cout << "                     ADDR 为基地址（默认 0x80000000）" << std::endl;
    std::cout << "  q              - 退出" << std::endl;
    std::cout << "  help, h        - 显示此帮助" << std::endl;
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
        
        // 每 10000 个周期打印一次进度
        if (executed % 10000 == 0) {
            std::cout << "  已执行 " << executed << " 个周期 (总计: " << cycle_count << ")" << std::endl;
        }
    }
    
    std::cout << "✓ 执行完成：" << executed << " 个周期 (总计: " << cycle_count << ")" << std::endl;
    is_running = false;
}

// 命令：s (step)
void cmd_s(int n) {
    std::cout << "单步执行 " << n << " 个周期" << std::endl;
    for (int i = 0; i < n && !contextp->gotFinish(); i++) {
        single_cycle();
        std::cout << "  周期 #" << cycle_count 
                  << " | PC: 0x" << std::hex << (uint64_t)top->io_debug_pc << std::dec
                  << std::endl;
    }
}

// 命令：info
void cmd_info(const std::string& subcmd) {
    if (subcmd == "r") {
        std::cout << "\n=== 寄存器状态 ===" << std::endl;
        std::cout << "PC  = 0x" << std::hex << (uint64_t)top->io_debug_pc << std::dec << std::endl;
        std::cout << "注：需要在设计中添加更多调试接口以读取完整的寄存器状态" << std::endl;
        std::cout << std::endl;
    } else if (subcmd == "w") {
        std::cout << "监视点功能待实现" << std::endl;
    } else {
        std::cout << "未知的 info 子命令：" << subcmd << std::endl;
        std::cout << "可用子命令：r (寄存器), w (监视点)" << std::endl;
    }
}

// 命令：x (examine memory)
void cmd_x(uint64_t addr, int n) {
    std::cout << "\n内存内容 @ 0x" << std::hex << addr << std::dec << ":" << std::endl;
    
    for (int i = 0; i < n; i++) {
        if (i % 4 == 0) {
            std::cout << "  0x" << std::hex << std::setw(8) << std::setfill('0') << (addr + i*8) << ": ";
        }
        
        uint64_t data = simdram->read_dword(addr + i*8);
        std::cout << std::hex << std::setw(16) << std::setfill('0') << data << " ";
        
        if ((i + 1) % 4 == 0) {
            std::cout << std::endl;
        }
    }
    
    if (n % 4 != 0) {
        std::cout << std::endl;
    }
    
    std::cout << std::dec << std::endl;
}

// 命令：load
void cmd_load(const std::string& filename, uint64_t addr) {
    std::cout << "加载文件: " << filename << " -> 0x" << std::hex << addr << std::dec << std::endl;
    
    // 根据文件扩展名判断类型
    bool success = false;
    if (filename.substr(filename.find_last_of(".") + 1) == "hex") {
        success = simdram->load_hex(filename.c_str(), addr);
    } else {
        success = simdram->load_image(filename.c_str(), addr);
    }
    
    if (success) {
        std::cout << "✓ 文件加载成功" << std::endl;
        // 显示加载的前几条指令
        std::cout << "\n前 8 条指令:" << std::endl;
        for (int i = 0; i < 8; i++) {
            uint32_t inst = simdram->read_word(addr + i * 4);
            std::cout << "  [" << i << "] 0x" << std::hex << std::setw(8) << std::setfill('0') 
                      << inst << std::dec << std::endl;
        }
        std::cout << std::endl;
    } else {
        std::cout << "✗ 文件加载失败" << std::endl;
    }
}

// 命令：q (quit)
void cmd_q() {
    std::cout << "\n退出仿真 (总周期数: " << cycle_count << ")" << std::endl;
    contextp->gotFinish(true);
}

// 主循环
void main_loop() {
    std::string line;
    
    while (!contextp->gotFinish()) {
        std::cout << "(simdram) ";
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
        
        try {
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
                    std::cout << "x 命令需要地址参数，例如：x 0x80000000 8" << std::endl;
                }
            }
            else if (cmd == "load") {
                if (tokens.size() > 1) {
                    uint64_t addr = 0x80000000;
                    if (tokens.size() > 2) {
                        addr = std::stoull(tokens[2], nullptr, 0);
                    }
                    cmd_load(tokens[1], addr);
                } else {
                    std::cout << "load 命令需要文件名，例如：load program.bin 0x80000000" << std::endl;
                }
            }
            else if (cmd == "q") {
                cmd_q();
                break;
            }
            else {
                std::cout << "未知命令：" << cmd << " (输入 help 查看帮助)" << std::endl;
            }
        } catch (const std::exception& e) {
            std::cout << "错误：" << e.what() << std::endl;
        }
    }
}

int main(int argc, char **argv) {
    // 初始化 Verilator
    contextp = new VerilatedContext;
    contextp->commandArgs(argc, argv);
    contextp->traceEverOn(true);
    
    // 创建顶层模块
    top = new VSuperscalarCoreWithSimDRAM(contextp);
    
    // 初始化 SimDRAM
    simdram = new SimDRAM(128 * 1024 * 1024);  // 128MB
    
    std::cout << "========================================" << std::endl;
    std::cout << " 超标量处理器仿真器 (SimDRAM)" << std::endl;
    std::cout << "========================================" << std::endl;
    std::cout << "内存大小: 128 MB" << std::endl;
    std::cout << "输入 'help' 查看命令列表" << std::endl;
    std::cout << std::endl;
    
    // 复位
    reset();
    
    // 检查命令行参数
    if (argc > 1) {
        std::cout << "自动加载程序: " << argv[1] << std::endl;
        uint64_t load_addr = 0x80000000;
        if (argc > 2) {
            load_addr = std::stoull(argv[2], nullptr, 0);
        }
        cmd_load(argv[1], load_addr);
    }
    
    // 进入主循环
    main_loop();
    
    // 清理
    top->final();
    delete top;
    delete contextp;
    delete simdram;
    
    return 0;
}

