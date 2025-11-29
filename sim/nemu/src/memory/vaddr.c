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
#include <memory/paddr.h>
#include "debug.h"
#include "../local-include/csr.h"

void printf_mtrace(paddr_t addr,int len,word_t data,int wr);

bool isa_pmp_check_permission(paddr_t addr, size_t len, int access_type) ;

#ifdef CONFIG_ITRACE_HEX
  void get_trace_val(vaddr_t addr, int len, word_t data, bool is_write,bool is_inst);
#endif

//void icache_run(paddr_t addr,int len);
//void icache_trace(paddr_t addr,int len);

word_t vaddr_ifetch(vaddr_t addr, int len) {
  int mmu_check = isa_mmu_check(addr, len, MEM_TYPE_IFETCH);
  paddr_t paddr;

  cpu.addr = addr; // 保存当前访问的虚拟地址
  if (mmu_check == MMU_DIRECT) {
    paddr = addr;
    if (!isa_pmp_check_permission(paddr, len, MEM_TYPE_IFETCH)) {
      extern jmp_buf env;
      longjmp(env, EXC_INSTRUCTION_ACCESS_FAULT); // PMP错误 -> 访问错误
    }
  } else if (mmu_check == MMU_TRANSLATE) {
    paddr = isa_mmu_translate(addr, len, MEM_TYPE_IFETCH);
    if (paddr == MEM_RET_PMP_FAIL) {
      extern jmp_buf env;
      longjmp(env, EXC_INSTRUCTION_ACCESS_FAULT); // PMP错误 -> 访问错误
    } else if (paddr == MEM_RET_PAGE_FAIL || paddr == MEM_RET_FAIL) {
      extern jmp_buf env;
      longjmp(env, EXC_INSTRUCTION_PAGE_FAULT); // 页表错误 -> 页错误
    }
  } else {
    extern jmp_buf env;
    longjmp(env, EXC_INSTRUCTION_ACCESS_FAULT);
  }
  
  return paddr_read(paddr, len);
}

word_t vaddr_read(vaddr_t addr, int len, bool is_lc) {
  int mmu_check = isa_mmu_check(addr, len, MEM_TYPE_READ);
  paddr_t paddr;
  cpu.addr = addr; // 保存当前访问的虚拟地址
  
  if (mmu_check == MMU_DIRECT) {
    paddr = addr;
    if (!isa_pmp_check_permission(paddr, len, MEM_TYPE_READ)) {
      extern jmp_buf env;
      longjmp(env, EXC_LOAD_ACCESS_FAULT); // PMP错误 -> 访问错误
    }
  } else if (mmu_check == MMU_TRANSLATE) {
    paddr = isa_mmu_translate(addr, len, MEM_TYPE_READ);
    if (paddr == MEM_RET_PMP_FAIL) {
      extern jmp_buf env;
      longjmp(env, EXC_LOAD_ACCESS_FAULT); // PMP错误 -> 访问错误
    } else if (paddr == MEM_RET_PAGE_FAIL || paddr == MEM_RET_FAIL) {
      extern jmp_buf env;
      longjmp(env, EXC_LOAD_PAGE_FAULT); // 页表错误 -> 页错误
    }
  } else {
    extern jmp_buf env;
    longjmp(env, EXC_LOAD_ACCESS_FAULT);
  }
  
  if (is_lc) {
    // printf("pc %x set lr_addr = %x\n", cpu.pc,paddr);
    cpu.lr_addr = paddr;
  }


  word_t rd_data = paddr_read(paddr, len);
  return rd_data;
}

bool vaddr_write(vaddr_t addr, int len, word_t data, bool is_sc) {
  int mmu_check = isa_mmu_check(addr, len, MEM_TYPE_WRITE);
  paddr_t paddr;

  cpu.addr = addr;

  
  if (mmu_check == MMU_DIRECT) {
    paddr = addr;
    if (!isa_pmp_check_permission(paddr, len, MEM_TYPE_WRITE)) {
      extern jmp_buf env;
      longjmp(env, EXC_STORE_AMO_ACCESS_FAULT); // PMP错误 -> 访问错误
    }
  } else if (mmu_check == MMU_TRANSLATE) {
    paddr = isa_mmu_translate(addr, len, MEM_TYPE_WRITE);
    if (paddr == MEM_RET_PMP_FAIL) {
      extern jmp_buf env;
      longjmp(env, EXC_STORE_AMO_ACCESS_FAULT); // PMP错误 -> 访问错误
    } else if (paddr == MEM_RET_PAGE_FAIL || paddr == MEM_RET_FAIL) {
      extern jmp_buf env;
      longjmp(env, EXC_STORE_PAGE_FAULT); // 页表错误 -> 页错误
    }
  } else {
    extern jmp_buf env;
    longjmp(env, EXC_STORE_AMO_ACCESS_FAULT);
  }
  
  if (is_sc) { // sc不管有没有成功都会清空预留地址
    if (cpu.lr_addr == paddr) { // 成功的情况
      cpu.lr_addr = (paddr_t)-1; // 清除预留地址
      // printf("sc success paddr %x\n", paddr);
    }
    else {
      cpu.lr_addr = (paddr_t)-1; // 清除预留地址
      return true;
    }
  }
  // 同一个核心的store 不会使得lr失效
  // else {
  //   if (lr_addr == paddr) { // 同一个
  //     lr_addr = (paddr_t)-1; // 清除预留地址
  //   }
  // }

  
  paddr_write(paddr, len, data);
  return 0;
}
