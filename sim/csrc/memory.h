#ifndef MEMORY_H
#define MEMORY_H

#include <cstdint>
#include <cstddef>
#include <cstring>

// 简单的内存模型
class Memory {
private:
    static const size_t MEM_SIZE = 128 * 1024 * 1024; // 128MB
    uint8_t *mem;
    
public:
    Memory() {
        mem = new uint8_t[MEM_SIZE];
        memset(mem, 0, MEM_SIZE);
    }
    
    ~Memory() {
        delete[] mem;
    }
    
    // 读写接口
    uint8_t read_byte(uint64_t addr) {
        if (addr < MEM_SIZE) {
            return mem[addr];
        }
        return 0;
    }
    
    uint16_t read_half(uint64_t addr) {
        if (addr + 1 < MEM_SIZE) {
            return *(uint16_t*)(mem + addr);
        }
        return 0;
    }
    
    uint32_t read_word(uint64_t addr) {
        if (addr + 3 < MEM_SIZE) {
            return *(uint32_t*)(mem + addr);
        }
        return 0;
    }
    
    uint64_t read_dword(uint64_t addr) {
        if (addr + 7 < MEM_SIZE) {
            return *(uint64_t*)(mem + addr);
        }
        return 0;
    }
    
    void write_byte(uint64_t addr, uint8_t data) {
        if (addr < MEM_SIZE) {
            mem[addr] = data;
        }
    }
    
    void write_half(uint64_t addr, uint16_t data) {
        if (addr + 1 < MEM_SIZE) {
            *(uint16_t*)(mem + addr) = data;
        }
    }
    
    void write_word(uint64_t addr, uint32_t data) {
        if (addr + 3 < MEM_SIZE) {
            *(uint32_t*)(mem + addr) = data;
        }
    }
    
    void write_dword(uint64_t addr, uint64_t data) {
        if (addr + 7 < MEM_SIZE) {
            *(uint64_t*)(mem + addr) = data;
        }
    }
    
    // 加载镜像文件
    bool load_image(const char *filename, uint64_t addr = 0x80000000);
    
    // 获取内存指针（用于 DPI）
    uint8_t* get_mem() { return mem; }
};

#endif

