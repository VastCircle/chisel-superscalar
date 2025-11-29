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
#include <cpu/difftest.h>
#include "../local-include/reg.h"
#include "../local-include/csr.h"

bool isa_difftest_checkregs(CPU_state *ref_r, vaddr_t pc) {
  int i;
  for (i = 0; i < 32; i++) {
    if (gpr(i) != ref_r->gpr[i])
      return false;
  }

  if (cpu.pc != ref_r->pc) {
    return false;
  }
  if (cpu.mstatus != ref_r->mstatus) {
    return false;
  }
  if (cpu.mtvec != ref_r->mtvec) {
    return false;
  }
  if (cpu.mepc != ref_r->mepc) {
    return false;
  }
  if (cpu.mcause != ref_r->mcause) {
    return false;
  }
  if (cpu.satp != ref_r->satp) {
    return false;
  }
  if (cpu.misa != ref_r->misa) {
    return false;
  }

  if (cpu.pmpaddr6 != ref_r->pmpaddr6) {
    return false;
  }

  if (cpu.pmpaddr16 != ref_r->pmpaddr16) {
    return false;
  }
  if (cpu.pmpcfg1 != ref_r->pmpcfg1) {
    return false;
  }
  if (cpu.pmpcfg2 != ref_r->pmpcfg2) {
    return false;
  }
  if (cpu.pmpcfg3 != ref_r->pmpcfg3) {
    return false;
  }
  if (cpu.pmpcfg4 != ref_r->pmpcfg4) {
    return false;
  }
  if (cpu.mhpmcounter3 != ref_r->mhpmcounter3) {
    return false;
  }
  if (cpu.mtval != ref_r->mtval) {
    return false;
  }
  if (cpu.stvec != ref_r->stvec) {
    return false;
  }
  if (cpu.sscratch != ref_r->sscratch) {
    return false;
  }
  if (cpu.sie != ref_r->sie) {
    return false;
  }
  if (cpu.sip != ref_r->sip) {
    return false;
  }
  if (cpu.mie != ref_r->mie) {
    return false;
  }
  if (cpu.mip != ref_r->mip) {
    return false;
  }

  if (cpu.pmpaddr7 != ref_r->pmpaddr7) {
    return false;
  }
  if (cpu.pmpaddr8 != ref_r->pmpaddr8) {
    return false;
  }
  if (cpu.mideleg != ref_r->mideleg) {
    return false;
  }
  if (cpu.priv != ref_r->priv) {
    return false;
  }
  if (cpu.scause != ref_r->scause) {
    return false;
  }

  if (cpu.stvec != ref_r->stvec) {
    return false;
  }

  if (cpu.stval != ref_r->stval) {
    return false;
  }

  if (cpu.sepc != ref_r->sepc) {
    return false;
  }
  if (cpu.time != ref_r->time) {
    return false;
  }


  // if (cpu.cycle != ref_r->cycle) {
  //   return false;
  // }

  return true;
}

void isa_difftest_attach() {
}
