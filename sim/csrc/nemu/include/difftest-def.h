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

#ifndef __DIFFTEST_DEF_H__
#define __DIFFTEST_DEF_H__

#include <stdint.h>
#include <macro.h>
#include <generated/autoconf.h>

#define __EXPORT __attribute__((visibility("default")))
enum { DIFFTEST_TO_DUT, DIFFTEST_TO_REF };

#if defined(CONFIG_ISA_x86)
# define DIFFTEST_REG_SIZE (sizeof(uint32_t) * 9) // GPRs + pc
#elif defined(CONFIG_ISA_mips32)
# define DIFFTEST_REG_SIZE (sizeof(uint32_t) * 38) // GPRs + status + lo + hi + badvaddr + cause + pc
#elif defined(CONFIG_ISA_riscv)
#define RISCV_GPR_TYPE MUXDEF(CONFIG_RV64, uint64_t, uint32_t)
#define RISCV_GPR_NUM  MUXDEF(CONFIG_RVE , 16, 32)
// GPRs + pc + 8个重要的CSR (mstatus, mtvec, mepc, mcause, satp, mie, mip, mscratch)
#define DIFFTEST_REG_SIZE (sizeof(RISCV_GPR_TYPE) * (RISCV_GPR_NUM + 1 + 8))
#elif defined(CONFIG_ISA_loongarch32r)
# define DIFFTEST_REG_SIZE (sizeof(uint32_t) * 33) // GPRs + pc
#else
# error Unsupport ISA
#endif

// RISC-V difftest上下文结构体，与CPU_state保持一致
typedef struct {
  RISCV_GPR_TYPE gpr[RISCV_GPR_NUM];
  RISCV_GPR_TYPE pc;
  
  // 重要的CSR寄存器
  RISCV_GPR_TYPE mstatus;
  RISCV_GPR_TYPE mtvec;
  RISCV_GPR_TYPE mepc;
  RISCV_GPR_TYPE mcause;
  RISCV_GPR_TYPE satp;
  RISCV_GPR_TYPE mie;
  RISCV_GPR_TYPE mip;
  RISCV_GPR_TYPE mscratch;
} riscv_difftest_context_t;

// 编译时检查，确保difftest上下文结构体与CPU_state兼容
// #ifdef CONFIG_ISA_riscv
// _Static_assert(sizeof(riscv_difftest_context_t) == DIFFTEST_REG_SIZE, 
//                "difftest context size mismatch");
// _Static_assert(offsetof(riscv_difftest_context_t, pc) == sizeof(RISCV_GPR_TYPE) * RISCV_GPR_NUM,
//                "pc offset mismatch in difftest context");
// _Static_assert(offsetof(riscv_difftest_context_t, mstatus) == sizeof(RISCV_GPR_TYPE) * (RISCV_GPR_NUM + 1),
//                "mstatus offset mismatch in difftest context");
// #endif

#endif
