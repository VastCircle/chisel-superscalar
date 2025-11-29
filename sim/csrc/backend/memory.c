/**
 * 内存管理实现 - 参照 NEMU 架构
 */

#include "memory.h"
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <assert.h>

extern "C" {

#define MEMORY_HASH_SIZE 1024
#define MEMORY_HASH_MASK (MEMORY_HASH_SIZE - 1)

// 内存哈希表
static memory_entry_t* memory_table[MEMORY_HASH_SIZE];

// 哈希函数
static inline uint32_t memory_hash(uint64_t addr) {
    return (addr >> 3) & MEMORY_HASH_MASK;
}

// 初始化内存系统
void init_memory() {
    memset(memory_table, 0, sizeof(memory_table));
    printf("[Memory] 内存系统初始化完成\n");
}

// 清理内存系统
void cleanup_memory() {
    for (int i = 0; i < MEMORY_HASH_SIZE; i++) {
        memory_entry_t* entry = memory_table[i];
        while (entry) {
            memory_entry_t* next = entry->next;
            free(entry);
            entry = next;
        }
        memory_table[i] = NULL;
    }
    printf("[Memory] 内存系统清理完成\n");
}

// 查找内存条目
static memory_entry_t* find_memory_entry(uint64_t addr) {
    uint32_t hash = memory_hash(addr);
    memory_entry_t* entry = memory_table[hash];
    
    while (entry) {
        if (entry->addr == addr) {
            return entry;
        }
        entry = entry->next;
    }
    return NULL;
}

// 创建内存条目
static memory_entry_t* create_memory_entry(uint64_t addr, uint8_t data) {
    memory_entry_t* entry = (memory_entry_t*)malloc(sizeof(memory_entry_t));
    assert(entry != NULL);
    
    entry->addr = addr;
    entry->data = data;
    entry->next = NULL;
    
    return entry;
}

// 读取单字节
static uint8_t memory_read_byte(uint64_t addr) {
    memory_entry_t* entry = find_memory_entry(addr);
    if (entry) {
        return entry->data;
    }
    // 未初始化的内存返回0
    return 0;
}

// 写入单字节
static void memory_write_byte(uint64_t addr, uint8_t data) {
    memory_entry_t* entry = find_memory_entry(addr);
    
    if (entry) {
        // 更新现有条目
        entry->data = data;
    } else {
        // 创建新条目
        uint32_t hash = memory_hash(addr);
        entry = create_memory_entry(addr, data);
        entry->next = memory_table[hash];
        memory_table[hash] = entry;
    }
}

// 内存读取
uint64_t memory_read(uint64_t addr, int len) {
    assert(len > 0 && len <= 8);
    
    uint64_t result = 0;
    for (int i = 0; i < len; i++) {
        uint8_t byte = memory_read_byte(addr + i);
        result |= ((uint64_t)byte) << (i * 8);
    }
    
    return result;
}

// 内存写入
void memory_write(uint64_t addr, uint64_t data, int len) {
    assert(len > 0 && len <= 8);
    
    for (int i = 0; i < len; i++) {
        uint8_t byte = (data >> (i * 8)) & 0xFF;
        memory_write_byte(addr + i, byte);
    }
}

// 内存转储（调试用）
void memory_dump(uint64_t addr, int len) {
    printf("[Memory] 内存转储 0x%016lx - 0x%016lx:\n", addr, addr + len - 1);
    
    for (int i = 0; i < len; i += 16) {
        printf("0x%016lx: ", addr + i);
        
        // 打印十六进制
        for (int j = 0; j < 16 && i + j < len; j++) {
            uint8_t byte = memory_read_byte(addr + i + j);
            printf("%02x ", byte);
        }
        
        // 填充空格
        for (int j = len - i; j < 16; j++) {
            printf("   ");
        }
        
        // 打印ASCII
        printf(" |");
        for (int j = 0; j < 16 && i + j < len; j++) {
            uint8_t byte = memory_read_byte(addr + i + j);
            if (byte >= 32 && byte <= 126) {
                printf("%c", byte);
            } else {
                printf(".");
            }
        }
        printf("|\n");
    }
}

// DPI-C 导出函数：供 Verilog 调用的内存读取函数
// 这个函数会被 Verilator 生成的代码调用
extern "C" long long memory_read_dpi(long long addr, int len) {
    return (long long)memory_read((uint64_t)addr, len);
}

// 从bin文件加载内存
// 返回值：成功返回加载的字节数，失败返回-1
int load_binary_file(const char* filename, uint64_t load_addr) {
    FILE* fp = fopen(filename, "rb");
    if (!fp) {
        printf("[Memory] 错误：无法打开文件 %s\n", filename);
        return -1;
    }
    
    // 获取文件大小
    fseek(fp, 0, SEEK_END);
    long file_size = ftell(fp);
    fseek(fp, 0, SEEK_SET);
    
    if (file_size <= 0) {
        printf("[Memory] 错误：文件为空或无法获取文件大小\n");
        fclose(fp);
        return -1;
    }
    
    printf("[Memory] 正在加载 %s (%ld 字节) 到地址 0x%016lx\n", 
           filename, file_size, load_addr);
    
    // 读取并写入内存
    uint8_t buffer[4096];
    size_t bytes_loaded = 0;
    size_t bytes_read;
    
    while ((bytes_read = fread(buffer, 1, sizeof(buffer), fp)) > 0) {
        for (size_t i = 0; i < bytes_read; i++) {
            memory_write_byte(load_addr + bytes_loaded + i, buffer[i]);
        }
        bytes_loaded += bytes_read;
    }
    
    fclose(fp);
    
    printf("[Memory] ✓ 成功加载 %zu 字节\n", bytes_loaded);
    
    // 显示前几条指令
    printf("[Memory] 前4条指令:\n");
    for (int i = 0; i < 4; i++) {
        uint32_t inst = (uint32_t)memory_read(load_addr + i * 4, 4);
        printf("  [%d] 0x%016lx: 0x%08x\n", i, load_addr + i * 4, inst);
    }
    
    return (int)bytes_loaded;
}

} // extern "C"
