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

#include <memory/host.h>
#include <memory/paddr.h>
#include <device/mmio.h>
#include <isa.h>

#include "utils.h"

#if   defined(CONFIG_PMEM_MALLOC)
static uint8_t *pmem = NULL;
#else // CONFIG_PMEM_GARRAY
static uint8_t pmem[CONFIG_MSIZE]  PG_ALIGN = {};//memory 

#endif

#if CONFIG_YSYXSOC
static uint8_t sram[CONFIG_SMSIZE]   PG_ALIGN = {};  //sram 
static uint8_t sdram[CONFIG_SDMSIZE] PG_ALIGN = {};//sdram
#endif


uint8_t* guest_to_host(paddr_t paddr) { 
  #ifdef CONFIG_YSYXSOC
  if (likely(in_pmem(paddr))) {
    return pmem + paddr - CONFIG_MBASE;
  } 
  else if (likely(in_sram(paddr))) {
    return sram + paddr - CONFIG_SMBASE;
  } 
  else if (likely(in_sdram(paddr))) {
    return sdram + paddr - CONFIG_SDMBASE;
  } 
  else {
    return 0;
    //panic("address = " FMT_PADDR " is out of bound of memory at pc = " FMT_WORD, paddr, cpu.pc);
  }
  #else
  return pmem + paddr - CONFIG_MBASE; 
  #endif
}

paddr_t host_to_guest(uint8_t *haddr) { return haddr - pmem + CONFIG_MBASE; }



void printf_mtrace(paddr_t addr,int len,word_t data,int wr);

static word_t pmem_read(paddr_t addr, int len) {
  word_t ret = host_read(guest_to_host(addr), len);
  return ret;
}

static void pmem_write(paddr_t addr, int len, word_t data) {
  host_write(guest_to_host(addr), len, data);
}


#ifdef CONFIG_TARGET_NATIVE_ELF
//为了防止报错,先注释掉
 static void out_of_bound(paddr_t addr) {
   panic("address = " FMT_PADDR " is out of bound of pmem [" FMT_PADDR ", " FMT_PADDR "] at pc = " FMT_WORD,
       addr, PMEM_LEFT, PMEM_RIGHT, cpu.pc);
 }
#endif

void init_mem() {
#if   defined(CONFIG_PMEM_MALLOC)
  pmem = malloc(CONFIG_MSIZE);
  assert(pmem);
#endif
#ifdef CONFIG_MEM_RANDOM
  uint32_t *p = (uint32_t *)pmem;
  int i;
  for (i = 0; i < (int) (CONFIG_MSIZE / sizeof(p[0])); i ++) {
    p[i] = rand();
  }
#endif
  Log("physical memory area [" FMT_PADDR ", " FMT_PADDR "]", PMEM_LEFT, PMEM_RIGHT);
}


word_t paddr_read(paddr_t addr, int len) {
  word_t read_data;

#ifdef CONFIG_YSYXSOC
  if (likely(in_pmem(addr) || in_sram(addr) || in_sdram(addr)) ) { 
    read_data = pmem_read(addr, len);
    return read_data;
  }
#else
  if (likely(in_pmem(addr))) { 
    read_data = pmem_read(addr, len);
    return read_data;
  }
#endif

  IFDEF(CONFIG_DEVICE, return mmio_read(addr, len));
  IFDEF (CONFIG_TARGET_NATIVE_ELF,out_of_bound(addr));
  return 0;
}

void paddr_write(paddr_t addr, int len, word_t data) {

#ifdef CONFIG_YSYXSOC
  if (likely(in_pmem(addr) || in_sram(addr) || in_sdram(addr)) ) { 
    pmem_write(addr, len, data);
    return ;
  }
#else
  if (likely(in_pmem(addr))) { 
    pmem_write(addr, len, data);  
    return ;
  }

#endif

#ifdef CONFIG_MTRACE_COND
     printf_mtrace(addr,len,data,1);
#endif

  IFDEF(CONFIG_DEVICE, mmio_write(addr, len, data); return);
  IFDEF (CONFIG_TARGET_NATIVE_ELF,out_of_bound(addr));
  return;

}




