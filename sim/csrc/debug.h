#ifndef DEBUG_H
#define DEBUG_H

#include <cstdint>
#include <string>
#include <vector>

// 调试信息结构
struct RegInfo {
    std::string name;
    uint64_t value;
};

// 监视点结构
struct Watchpoint {
    int id;
    std::string expr;
    uint64_t old_value;
    bool enabled;
};

// 调试器类
class Debugger {
private:
    std::vector<Watchpoint> watchpoints;
    int next_wp_id;
    
public:
    Debugger() : next_wp_id(1) {}
    
    // 监视点管理
    int add_watchpoint(const std::string& expr);
    bool delete_watchpoint(int id);
    void list_watchpoints();
    bool check_watchpoints();
    
    // 寄存器显示
    void print_registers(const std::vector<RegInfo>& regs);
    
    // 内存显示（十六进制格式）
    void print_memory_hex(uint64_t addr, uint8_t* data, int len);
    
    // 反汇编（待实现）
    std::string disassemble(uint32_t inst);
};

// 日志级别
enum LogLevel {
    LOG_DEBUG,
    LOG_INFO,
    LOG_WARN,
    LOG_ERROR
};

// 日志函数
void log_message(LogLevel level, const char* fmt, ...);

// ANSI 颜色代码
#define ANSI_COLOR_RED     "\x1b[31m"
#define ANSI_COLOR_GREEN   "\x1b[32m"
#define ANSI_COLOR_YELLOW  "\x1b[33m"
#define ANSI_COLOR_BLUE    "\x1b[34m"
#define ANSI_COLOR_MAGENTA "\x1b[35m"
#define ANSI_COLOR_CYAN    "\x1b[36m"
#define ANSI_COLOR_RESET   "\x1b[0m"

#endif

