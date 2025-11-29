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
#include "local-include/reg.h"

const char *regs[] = {
  "$0", "ra", "sp", "gp", "tp", "t0", "t1", "t2",
  "s0", "s1", "a0", "a1", "a2", "a3", "a4", "a5",
  "a6", "a7", "s2", "s3", "s4", "s5", "s6", "s7",
  "s8", "s9", "s10", "s11", "t3", "t4", "t5", "t6"
};

// const char *csrs[] = {
//   "mstatus","mip","mie","mcause","mtvec","mtval","mepc","mscratch"
// };

#define REG_NUM ARRLEN(regs)

void isa_reg_display() {
  int i;
  for (i = 0; i < REG_NUM; i++) {
    printf("%-14s0x%08x\r\n",reg_name(i),gpr(i));
  }
}

word_t isa_reg_str2val(const char *s, bool *success) {
  int i;
  for (i = 0; i < REG_NUM; i++) {
    if (strcmp(s,reg_name(i)) == 0) {
      *success  = true;
      return gpr(i);
    }
  }
      *success  = false;
  return 0;
}


void isa_reg_display_difftest(CPU_state *ref) {
  int i;
  for (i = 0; i < sizeof(cpu.gpr)/4; i++) {
     printf("%s%-14s0x%08x  0x%08x\r\n",
      (cpu.gpr[i] != ref->gpr[i]) ?ANSI_FMT("-->",ANSI_FG_RED) :ANSI_FMT("-->",ANSI_FG_GREEN)
      ,reg_name(i),gpr(i),ref->gpr[i]);
  }
  printf("%spc            0x%08x  0x%08x\r\n",
  (cpu.gpr[i] != ref->gpr[i]) ?ANSI_FMT("-->",ANSI_FG_RED) :ANSI_FMT("-->",ANSI_FG_GREEN),
  cpu.pc,ref->pc);


}

