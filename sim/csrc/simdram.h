#ifndef SIMDRAM_H
#define SIMDRAM_H

#include <cstdint>
#include <cstddef>
#include <iomanip>

/**
 * SimDRAM - 用于 Verilator 仿真的内存模型
 * 
 * 通过 DPI-C 接口与 Verilog 代码交互，提供内存读写功能。
 * 支持加载二进制镜像和 hex 格式的程序文件。
 */
class SimDRAM {
private:
    uint8_t *mem;
    size_t mem_size;
    
public:
    /**
     * 构造函数
     * @param size 内存大小（字节），默认 128MB
     */
    SimDRAM(size_t size = 128 * 1024 * 1024);
    
    /**
     * 析构函数
     */
    ~SimDRAM();
    
    /**
     * 读取 64 位数据
     * @param addr 地址
     * @return 读取的数据
     */
    uint64_t read(uint64_t addr);
    
    /**
     * 写入 64 位数据
     * @param addr 地址
     * @param data 要写入的数据
     * @param mask 字节掩码（8位），bit i 为 1 表示写入字节 i
     */
    void write(uint64_t addr, uint64_t data, uint8_t mask);
    
    /**
     * 从二进制文件加载镜像
     * @param filename 文件名
     * @param base_addr 加载基地址，默认 0x80000000
     * @return 成功返回 true，失败返回 false
     */
    bool load_image(const char *filename, uint64_t base_addr = 0x80000000);
    
    /**
     * 从 hex 文件加载程序（每行一个 32 位十六进制数）
     * @param filename 文件名
     * @param base_addr 加载基地址，默认 0x80000000
     * @return 成功返回 true，失败返回 false
     */
    bool load_hex(const char *filename, uint64_t base_addr = 0x80000000);
    
    /**
     * 转储内存内容（用于调试）
     * @param addr 起始地址
     * @param len 长度（字节）
     */
    void dump_memory(uint64_t addr, size_t len);
    
    /**
     * 读取单个字节
     */
    uint8_t read_byte(uint64_t addr);
    
    /**
     * 读取半字（16位）
     */
    uint16_t read_half(uint64_t addr);
    
    /**
     * 读取字（32位）
     */
    uint32_t read_word(uint64_t addr);
    
    /**
     * 读取双字（64位）
     */
    uint64_t read_dword(uint64_t addr);
    
    /**
     * 获取内存指针（谨慎使用）
     */
    uint8_t* get_mem() { return mem; }
    
    /**
     * 获取内存大小
     */
    size_t get_size() const { return mem_size; }
};

// DPI-C 接口函数（由 Verilog 调用）
extern "C" {
    long long simdram_read(long long addr);
    void simdram_write(long long addr, long long data, char mask);
}

#endif // SIMDRAM_H

