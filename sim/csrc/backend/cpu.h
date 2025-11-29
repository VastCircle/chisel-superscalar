/**
 * CPU 状态定义 - 参照 NEMU 架构
 */

#ifndef __CPU_H__
#define __CPU_H__

#include <stdint.h>
#include <stdbool.h>

#ifdef __cplusplus
extern "C" {
#endif

// RISC-V 寄存器定义
typedef union {
    uint64_t _64;
    uint32_t _32;
} rtlreg_t;

// CPU 状态结构
typedef struct {
    // 通用寄存器
    rtlreg_t gpr[32];
    
    // PC 寄存器
    uint64_t pc;
    
    // 特权模式
    uint8_t mode;
    
    // 统计信息
    struct {
        uint64_t inst_count;
        uint64_t cycle_count;
        uint64_t branch_count;
        uint64_t branch_taken;
        uint64_t branch_pred_correct;
        uint64_t branch_pred_wrong;
        uint64_t redirect_count;
        uint64_t commit_count;
    } stats;
    
} CPU_state;

// 全局 CPU 状态
extern CPU_state cpu;

// 寄存器访问宏
#define reg_l(i) (cpu.gpr[i]._64)
#define reg_w(i) (cpu.gpr[i]._32)

// 常量定义
#define RESET_VECTOR 0x80000000ULL
#define MODE_U 0
#define MODE_S 1
#define MODE_M 3

// 函数声明
void init_cpu();
void cpu_exec_step();
void print_cpu_state();

#ifdef __cplusplus
}
#endif

#endif
