#include "simuart.h"
#include <iostream>
#include <cstdio>

// 全局 UART 实例
static SimUART *g_uart = nullptr;

SimUART::SimUART() : log_enabled(false) {
    g_uart = this;
}

SimUART::~SimUART() {
    flush();
    if (log_file.is_open()) {
        log_file.close();
    }
    g_uart = nullptr;
}

void SimUART::putchar(char ch) {
    // 输出到终端
    std::cout << ch << std::flush;
    
    // 记录到缓冲区
    output_buffer.push_back(ch);
    
    // 如果启用日志，写入日志文件
    if (log_enabled && log_file.is_open()) {
        log_file << ch << std::flush;
    }
}

void SimUART::puts(const char *str) {
    while (*str) {
        putchar(*str++);
    }
}

void SimUART::flush() {
    std::cout << std::flush;
    if (log_file.is_open()) {
        log_file << std::flush;
    }
}

bool SimUART::enable_logging(const char *filename) {
    if (log_file.is_open()) {
        log_file.close();
    }
    
    log_file.open(filename, std::ios::out | std::ios::trunc);
    if (!log_file.is_open()) {
        std::cerr << "错误：无法打开 UART 日志文件 " << filename << std::endl;
        return false;
    }
    
    log_enabled = true;
    std::cout << "✓ UART 日志已启用: " << filename << std::endl;
    return true;
}

void SimUART::disable_logging() {
    log_enabled = false;
    if (log_file.is_open()) {
        log_file.close();
    }
}

const std::string& SimUART::get_output() const {
    return output_buffer;
}

void SimUART::clear_output() {
    output_buffer.clear();
}

// DPI-C 接口函数
extern "C" {
    void uart_putchar(char ch) {
        if (g_uart) {
            g_uart->putchar(ch);
        } else {
            // 如果 UART 未初始化，直接输出到 stdout
            std::cout << ch << std::flush;
        }
    }
}

