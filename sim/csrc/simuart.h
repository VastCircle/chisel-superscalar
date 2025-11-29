#ifndef SIMUART_H
#define SIMUART_H

#include <string>
#include <fstream>

/**
 * SimUART - 用于 Verilator 仿真的 UART 模型
 * 
 * 通过 DPI-C 接口与 Verilog 代码交互，将字符输出到终端。
 * 可选择性地将输出记录到文件中。
 */
class SimUART {
private:
    std::string output_buffer;  // 输出缓冲区（用于测试和调试）
    std::ofstream log_file;     // 日志文件
    bool log_enabled;           // 是否启用日志
    
public:
    /**
     * 构造函数
     */
    SimUART();
    
    /**
     * 析构函数
     */
    ~SimUART();
    
    /**
     * 输出单个字符
     * @param ch 要输出的字符
     */
    void putchar(char ch);
    
    /**
     * 输出字符串
     * @param str 要输出的字符串
     */
    void puts(const char *str);
    
    /**
     * 刷新输出缓冲
     */
    void flush();
    
    /**
     * 启用日志记录到文件
     * @param filename 日志文件名
     * @return 成功返回 true，失败返回 false
     */
    bool enable_logging(const char *filename);
    
    /**
     * 禁用日志记录
     */
    void disable_logging();
    
    /**
     * 获取输出缓冲区内容（用于测试）
     * @return 输出缓冲区的引用
     */
    const std::string& get_output() const;
    
    /**
     * 清空输出缓冲区
     */
    void clear_output();
};

// DPI-C 接口函数（由 Verilog 调用）
extern "C" {
    void uart_putchar(char ch);
}

#endif // SIMUART_H

