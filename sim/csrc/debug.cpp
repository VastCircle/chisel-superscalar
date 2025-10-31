#include "debug.h"
#include <iostream>
#include <iomanip>
#include <cstdarg>
#include <ctime>

int Debugger::add_watchpoint(const std::string& expr) {
    Watchpoint wp;
    wp.id = next_wp_id++;
    wp.expr = expr;
    wp.old_value = 0;
    wp.enabled = true;
    watchpoints.push_back(wp);
    std::cout << "添加监视点 " << wp.id << ": " << expr << std::endl;
    return wp.id;
}

bool Debugger::delete_watchpoint(int id) {
    for (auto it = watchpoints.begin(); it != watchpoints.end(); ++it) {
        if (it->id == id) {
            watchpoints.erase(it);
            std::cout << "删除监视点 " << id << std::endl;
            return true;
        }
    }
    std::cout << "监视点 " << id << " 不存在" << std::endl;
    return false;
}

void Debugger::list_watchpoints() {
    if (watchpoints.empty()) {
        std::cout << "没有监视点" << std::endl;
        return;
    }
    
    std::cout << "监视点列表：" << std::endl;
    for (const auto& wp : watchpoints) {
        std::cout << "  " << wp.id << ": " << wp.expr;
        if (!wp.enabled) {
            std::cout << " (禁用)";
        }
        std::cout << std::endl;
    }
}

bool Debugger::check_watchpoints() {
    // TODO: 实现监视点检查逻辑
    return false;
}

void Debugger::print_registers(const std::vector<RegInfo>& regs) {
    std::cout << "=== 寄存器状态 ===" << std::endl;
    for (size_t i = 0; i < regs.size(); i++) {
        std::cout << std::setw(6) << std::left << regs[i].name << " = 0x"
                  << std::hex << std::setw(16) << std::setfill('0') << regs[i].value
                  << std::dec << std::setfill(' ');
        
        if ((i + 1) % 4 == 0) {
            std::cout << std::endl;
        } else {
            std::cout << "  ";
        }
    }
    if (regs.size() % 4 != 0) {
        std::cout << std::endl;
    }
}

void Debugger::print_memory_hex(uint64_t addr, uint8_t* data, int len) {
    std::cout << "内存 0x" << std::hex << addr << std::dec << ":" << std::endl;
    
    for (int i = 0; i < len; i += 16) {
        std::cout << "0x" << std::hex << std::setw(8) << std::setfill('0') 
                  << (addr + i) << ": ";
        
        // 打印十六进制
        for (int j = 0; j < 16 && (i + j) < len; j++) {
            std::cout << std::hex << std::setw(2) << std::setfill('0') 
                      << (int)data[i + j] << " ";
            if (j == 7) std::cout << " ";
        }
        
        // 打印 ASCII
        std::cout << " |";
        for (int j = 0; j < 16 && (i + j) < len; j++) {
            char c = data[i + j];
            if (c >= 32 && c <= 126) {
                std::cout << c;
            } else {
                std::cout << ".";
            }
        }
        std::cout << "|" << std::endl;
    }
    std::cout << std::dec;
}

std::string Debugger::disassemble(uint32_t inst) {
    // 简单的反汇编（待完善）
    char buf[64];
    snprintf(buf, sizeof(buf), "0x%08x", inst);
    return std::string(buf);
}

void log_message(LogLevel level, const char* fmt, ...) {
    const char* level_str[] = {
        ANSI_COLOR_CYAN "DEBUG" ANSI_COLOR_RESET,
        ANSI_COLOR_GREEN "INFO" ANSI_COLOR_RESET,
        ANSI_COLOR_YELLOW "WARN" ANSI_COLOR_RESET,
        ANSI_COLOR_RED "ERROR" ANSI_COLOR_RESET
    };
    
    time_t now = time(nullptr);
    struct tm* timeinfo = localtime(&now);
    char time_buf[32];
    strftime(time_buf, sizeof(time_buf), "%H:%M:%S", timeinfo);
    
    printf("[%s][%s] ", time_buf, level_str[level]);
    
    va_list args;
    va_start(args, fmt);
    vprintf(fmt, args);
    va_end(args);
    
    printf("\n");
}

