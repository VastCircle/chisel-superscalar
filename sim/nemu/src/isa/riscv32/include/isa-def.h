/***************************************************************************************
* Copyright (c) 2014-2022 Zihao Yu, Nanjing University
*
* NEMU is licensed under Mulan PSL v2.
* You can use this software according to the terms and conditions of the Mulan PSL v2.
* You may obtain a copy of Mulan PSL v2 at:
*          http://license.coscl.org.cn/MulanPSL2
*
* THIS SOFTWARE IS PROVIDED ON AN "AS IS" BASIS, WITHOUT WARRANTIES OF ANY KIND,
* EITHER EXPRESS OR IMPLIED, INCLUDING BUT NOT LIMITED TO NON-INFRINGEMENT,
* MERCHANTABILITY OR FIT FOR A PARTICULAR PURPOSE.
*
* See the Mulan PSL v2 for more details.
***************************************************************************************/

#ifndef __ISA_RISCV_H__
#define __ISA_RISCV_H__

#include <common.h>

typedef enum {
  PRIV_U  = 0,  // User mode
  PRIV_S  = 1,  // Supervisor mode
  PRIV_M  = 3   // Machine mode
} priv_t;

typedef struct {
  word_t gpr[MUXDEF(CONFIG_RVE, 16, 32)];
  vaddr_t pc;
  word_t priv;
  // 重要的CSR寄存器，与difftest结构体保持一致
  word_t mstatus;
  word_t mtvec;
  word_t mepc;
  word_t mcause;
  word_t satp;
  word_t mie;
  word_t mip;
  word_t mscratch;
  word_t misa;  // ISA扩展寄存器
  word_t mideleg;
  word_t pmpaddr8;
  word_t pmpaddr7;
  word_t sip;
  word_t sie;
  word_t sscratch;
  word_t stvec;
  word_t sepc;     // S态异常PC
  word_t scause;   // S态异常原因
  word_t stval;    // S态陷阱值
  word_t time;
  word_t instret;
  word_t cycle;
  word_t medeleg;
  word_t mtval;
  word_t mhpmcounter3;
  word_t pmpcfg4;
  word_t pmpcfg3;
  word_t pmpcfg2;
  word_t pmpcfg1;
  word_t pmpaddr16;
  word_t pmpaddr6;
  word_t pmpaddr5;
  word_t pmpaddr4;
  word_t pmpaddr3;
  word_t pmpaddr2;
  word_t pmpaddr1;
  word_t pmpaddr0;
  word_t pmpcfg0;
  word_t mhartid;
  word_t mstatush;
  
  // 其他CSR使用动态数组存储
  struct {
    uint16_t addr;
    word_t value;
  } csr_extra[200];
  int csr_extra_count;
  
  // 系统状态
  bool intr;
  word_t NO;  // 异常号
  word_t inst;
  word_t addr;
  
  // LR/SC 原子操作保留
  bool lr_valid;    // LR 保留是否有效
  word_t lr_addr;   // LR 保留的地址
} MUXDEF(CONFIG_RV64, riscv64_CPU_state, riscv32_CPU_state);

// decode
typedef struct {
  union {
    uint32_t val;
  } inst;
} MUXDEF(CONFIG_RV64, riscv64_ISADecodeInfo, riscv32_ISADecodeInfo);

// #define isa_mmu_check(vaddr, len, type) (MMU_DIRECT)

#endif
