/**
 * CPU 状态管理 - 参照 NEMU 架构
 */

#include "cpu.h"
#include <stdio.h>
#include <string.h>

// 全局 CPU 状态
CPU_state cpu;

// RISC-V 寄存器名称
static const char *regsl[] = {
    "$0", "ra", "sp", "gp", "tp", "t0", "t1", "t2",
    "s0", "s1", "a0", "a1", "a2", "a3", "a4", "a5",
    "a6", "a7", "s2", "s3", "s4", "s5", "s6", "s7",
    "s8", "s9", "s10", "s11", "t3", "t4", "t5", "t6"
};

void init_cpu() {
    memset(&cpu, 0, sizeof(cpu));
    
    // 初始化 PC
    cpu.pc = RESET_VECTOR;
    
    // x0 寄存器总是 0
    cpu.gpr[0]._64 = 0;
    
    // 初始化为机器模式
    cpu.mode = MODE_M;
    
    printf("✓ CPU 初始化完成 (PC = 0x%lx)\n", cpu.pc);
}

void print_cpu_state() {
    printf("\n=== CPU 状态 ===\n");
    printf("PC: 0x%016lx  Mode: %s\n", 
           cpu.pc, 
           cpu.mode == MODE_M ? "M" : (cpu.mode == MODE_S ? "S" : "U"));
    
    printf("\n--- 通用寄存器 ---\n");
    for (int i = 0; i < 32; i++) {
        printf("%4s: 0x%016lx", regsl[i], cpu.gpr[i]._64);
        if (i % 4 == 3) printf("\n");
        else printf("  ");
    }
    
    printf("\n--- 统计信息 ---\n");
    printf("指令数: %lu  周期数: %lu\n", cpu.stats.inst_count, cpu.stats.cycle_count);
    printf("分支数: %lu  分支taken: %lu\n", cpu.stats.branch_count, cpu.stats.branch_taken);
    printf("预测正确: %lu  预测错误: %lu\n", cpu.stats.branch_pred_correct, cpu.stats.branch_pred_wrong);
    printf("重定向: %lu  提交: %lu\n", cpu.stats.redirect_count, cpu.stats.commit_count);
    
    if (cpu.stats.branch_count > 0) {
        double accuracy = (double)cpu.stats.branch_pred_correct / cpu.stats.branch_count * 100.0;
        printf("分支预测准确率: %.2f%%\n", accuracy);
    }
    
    if (cpu.stats.cycle_count > 0) {
        double ipc = (double)cpu.stats.inst_count / cpu.stats.cycle_count;
        printf("IPC: %.3f\n", ipc);
    }
}
