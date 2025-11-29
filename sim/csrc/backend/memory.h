/**
 * 内存管理定义 - 参照 NEMU 架构
 */

#ifndef __MEMORY_H__
#define __MEMORY_H__

#include <stdint.h>

#ifdef __cplusplus
extern "C" {
#endif

// 内存条目（简单哈希表实现）
typedef struct memory_entry {
    uint64_t addr;
    uint8_t data;
    struct memory_entry* next;
} memory_entry_t;

// 函数声明
void init_memory();
void cleanup_memory();
uint64_t memory_read(uint64_t addr, int len);
void memory_write(uint64_t addr, uint64_t data, int len);
void memory_dump(uint64_t addr, int len);

// 从bin文件加载内存
int load_binary_file(const char* filename, uint64_t load_addr);

#ifdef __cplusplus
}
#endif

#endif
