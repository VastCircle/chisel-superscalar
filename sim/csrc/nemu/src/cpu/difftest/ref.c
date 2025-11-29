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

#include <isa.h>
#include <cpu/cpu.h>
#include <difftest-def.h>
#include <memory/paddr.h>
#include "debug.h"

//这里的代码是nemu作为ref来说的
// 这里是nemu 和 npc 做对比 , 所以nemu 需要提供这些接口
// 在DUT host memory的`buf`和REF guest memory的`addr`之间拷贝`n`字节,
// `direction`指定拷贝的方向, `DIFFTEST_TO_DUT`表示往DUT拷贝, `DIFFTEST_TO_REF`表示往REF拷贝
__EXPORT void difftest_memcpy(paddr_t addr, void *buf, size_t n, bool direction) {

     if (direction == DIFFTEST_TO_DUT)   {
       memcpy(buf,guest_to_host(addr),n);
      }
     else {
       memcpy(guest_to_host(addr),buf,n);
     }

}

__EXPORT void difftest_regcpy(void *dut, bool direction) {
#ifdef CONFIG_ISA_riscv
     // 使用结构化的寄存器复制，确保与difftest上下文一致
     riscv_difftest_context_t *ctx = (riscv_difftest_context_t *)dut;
     
     if (direction == DIFFTEST_TO_DUT) { 
       // 从NEMU复制到DUT
       for (int i = 0; i < RISCV_GPR_NUM; i++) {
         ctx->gpr[i] = cpu.gpr[i];
       }
       ctx->pc = cpu.pc;
       ctx->mstatus = cpu.mstatus;
       ctx->mtvec = cpu.mtvec;
       ctx->mepc = cpu.mepc;
       ctx->mcause = cpu.mcause;
       ctx->satp = cpu.satp;
       ctx->mie = cpu.mie;
       ctx->mip = cpu.mip;
       ctx->mscratch = cpu.mscratch;
     } else {
       // 从DUT复制到NEMU
       for (int i = 0; i < RISCV_GPR_NUM; i++) {
         cpu.gpr[i] = ctx->gpr[i];
       }
       cpu.pc = ctx->pc;
       cpu.mstatus = ctx->mstatus;
       cpu.mtvec = ctx->mtvec;
       cpu.mepc = ctx->mepc;
       cpu.mcause = ctx->mcause;
       cpu.satp = ctx->satp;
       cpu.mie = ctx->mie;
       cpu.mip = ctx->mip;
       cpu.mscratch = ctx->mscratch;
     }
#else
     // 其他ISA的fallback
     if (direction == DIFFTEST_TO_DUT) { 
       memcpy(dut,&cpu,sizeof(cpu));
     }
     else  
       memcpy(&cpu,dut,sizeof(cpu));
#endif
}

__EXPORT void difftest_exec(uint64_t n) {
  cpu_exec(n);
   // assert(0);
}

__EXPORT void difftest_raise_intr(word_t NO) {

}

__EXPORT void difftest_init(int port) {
  void init_mem();
  init_mem();
  /* Perform ISA dependent initialization. */
  init_isa();
}
