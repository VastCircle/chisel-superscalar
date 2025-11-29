#include "simdram.h"
#include <cstring>
#include <iostream>
#include <fstream>

// 全局内存实例
static SimDRAM *g_simdram = nullptr;

SimDRAM::SimDRAM(size_t size) : mem_size(size) {
    mem = new uint8_t[mem_size];
    std::memset(mem, 0, mem_size);
    g_simdram = this;
}

SimDRAM::~SimDRAM() {
    delete[] mem;
    g_simdram = nullptr;
}

uint64_t SimDRAM::read(uint64_t addr) {
    if (addr + 7 < mem_size) {
        return *(uint64_t*)(mem + addr);
    }
    return 0;
}

void SimDRAM::write(uint64_t addr, uint64_t data, uint8_t mask) {
    if (addr + 7 >= mem_size) {
        return;
    }
    
    // 根据 mask 写入字节
    for (int i = 0; i < 8; i++) {
        if (mask & (1 << i)) {
            mem[addr + i] = (data >> (i * 8)) & 0xFF;
        }
    }
}

bool SimDRAM::load_image(const char *filename, uint64_t base_addr) {
    std::ifstream file(filename, std::ios::binary | std::ios::ate);
    if (!file.is_open()) {
        std::cerr << "错误：无法打开镜像文件 " << filename << std::endl;
        return false;
    }
    
    std::streamsize size = file.tellg();
    file.seekg(0, std::ios::beg);
    
    if (base_addr + size > mem_size) {
        std::cerr << "错误：镜像文件过大，无法加载到地址 0x" 
                  << std::hex << base_addr << std::dec << std::endl;
        return false;
    }
    
    if (!file.read((char*)(mem + base_addr), size)) {
        std::cerr << "错误：读取镜像文件失败" << std::endl;
        return false;
    }
    
    std::cout << "✓ 成功加载镜像文件: " << filename << std::endl;
    std::cout << "  大小: " << size << " 字节" << std::endl;
    std::cout << "  基地址: 0x" << std::hex << base_addr << std::dec << std::endl;
    
    return true;
}

bool SimDRAM::load_hex(const char *filename, uint64_t base_addr) {
    std::ifstream file(filename);
    if (!file.is_open()) {
        std::cerr << "错误：无法打开 hex 文件 " << filename << std::endl;
        return false;
    }
    
    uint64_t offset = 0;  // 相对于基地址的偏移
    std::string line;
    int line_num = 0;
    int inst_count = 0;
    
    while (std::getline(file, line)) {
        line_num++;
        // 移除前导空格
        size_t start = line.find_first_not_of(" \t\r");
        if (start == std::string::npos) continue;
        line = line.substr(start);
        
        // 跳过空行和注释
        if (line.empty() || line[0] == '#' || line[0] == '/') {
            continue;
        }
        
        try {
            uint32_t data = std::stoul(line, nullptr, 16);
            if (offset + 3 < mem_size) {
                *(uint32_t*)(mem + offset) = data;
                offset += 4;
                inst_count++;
            } else {
                std::cerr << "警告：hex 文件数据超出内存范围，第 " 
                          << line_num << " 行" << std::endl;
                break;
            }
        } catch (const std::exception& e) {
            std::cerr << "警告：无法解析第 " << line_num << " 行: " << line << std::endl;
        }
    }
    
    std::cout << "✓ 成功加载 hex 文件: " << filename << std::endl;
    std::cout << "  指令数: " << inst_count << std::endl;
    std::cout << "  加载到: 0x" << std::hex << base_addr << " (实际内存偏移 0x0)" << std::dec << std::endl;
    
    return true;
}

void SimDRAM::dump_memory(uint64_t addr, size_t len) {
    std::cout << "内存转储 @ 0x" << std::hex << addr << ":" << std::endl;
    
    for (size_t i = 0; i < len; i += 16) {
        std::cout << std::hex << std::setw(8) << std::setfill('0') << (addr + i) << ": ";
        
        // 十六进制显示
        for (size_t j = 0; j < 16 && (i + j) < len; j++) {
            if (addr + i + j < mem_size) {
                std::cout << std::hex << std::setw(2) << std::setfill('0') 
                          << (int)mem[addr + i + j] << " ";
            } else {
                std::cout << "-- ";
            }
        }
        
        std::cout << " | ";
        
        // ASCII 显示
        for (size_t j = 0; j < 16 && (i + j) < len; j++) {
            if (addr + i + j < mem_size) {
                uint8_t c = mem[addr + i + j];
                std::cout << (isprint(c) ? (char)c : '.');
            }
        }
        
        std::cout << std::endl;
    }
    std::cout << std::dec;
}

uint8_t SimDRAM::read_byte(uint64_t addr) {
    return (addr < mem_size) ? mem[addr] : 0;
}

uint16_t SimDRAM::read_half(uint64_t addr) {
    return (addr + 1 < mem_size) ? *(uint16_t*)(mem + addr) : 0;
}

uint32_t SimDRAM::read_word(uint64_t addr) {
    return (addr + 3 < mem_size) ? *(uint32_t*)(mem + addr) : 0;
}

uint64_t SimDRAM::read_dword(uint64_t addr) {
    return (addr + 7 < mem_size) ? *(uint64_t*)(mem + addr) : 0;
}

// DPI-C 接口函数
extern "C" {
    long long simdram_read(long long addr) {
        if (g_simdram) {
            // 将物理地址映射到内存偏移
            // 0x80000000 -> offset 0
            uint64_t offset = addr & 0x7FFFFFFF;  // 去掉最高位
            return g_simdram->read(offset);
        }
        return 0;
    }
    
    void simdram_write(long long addr, long long data, char mask) {
        if (g_simdram) {
            // 将物理地址映射到内存偏移
            uint64_t offset = addr & 0x7FFFFFFF;
            g_simdram->write(offset, data, mask);
        }
    }
}

