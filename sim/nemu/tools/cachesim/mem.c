#include <string.h>
#include "common.h"

static uint8_t sdram[SDRAM_SIZE];
static uint8_t sdram_diff[SDRAM_SIZE];
static uint8_t flash[SDRAM_SIZE];
static uint8_t flash_diff[SDRAM_SIZE];
static uint8_t mem[MEM_SIZE];
static uint8_t mem_diff[MEM_SIZE];

static inline bool in_sdram(uintptr_t addr) {
  return addr - CONFIG_SDRAM_BASE < SDRAM_SIZE;
}
static inline bool in_flash(uintptr_t addr) {
  return addr - CONFIG_FLASH_BASE < FLASH_SIZE;
}



uint8_t* guest_to_host(uintptr_t addr) { 
  if (in_sdram(addr)) {
    return sdram + addr - CONFIG_SDRAM_BASE;
  } 
  else if (in_flash(addr)) {
    return flash + addr - CONFIG_FLASH_BASE;
  }
  else {
    return mem + (addr & mask_with_len(OTHER_ADDR_BITS)); 
  }
}

void init_mem(void) {
  int i;
  // for (i = 0; i < MEM_SIZE; i ++) {
  //   mem[i] = rand() & 0xff;
  // }

  // for (i = 0; i < SDRAM_SIZE; i ++) {
  //   sdram[i] = rand() & 0xff;
  // }
  // for (i = 0; i < FLASH_SIZE; i ++) {
  //   flash[i] = rand() & 0xff;
  // }
  memcpy(mem_diff, mem, MEM_SIZE);
  memcpy(sdram_diff, sdram, SDRAM_SIZE);
  memcpy(flash_diff, flash, FLASH_SIZE);
}

void mem_read(uintptr_t block_num,uintptr_t tag, uint8_t *buf,bool is_inst) {
  //log_write("read addr %lx",((tag << TAG_OFFSET) + (block_num << BLOCK_WIDTH)));
  uintptr_t addr =  ((tag << get_tag_offset()) + (block_num << BLOCK_WIDTH));
  memcpy(buf, guest_to_host(addr), BLOCK_SIZE);
  //cycle_increase(25);
  //cnt_increase(cycle,25,is_inst);
}

void mem_write(uintptr_t block_num,uintptr_t tag, const uint8_t *buf) {
  //log_write("write addr %lx",((tag << TAG_OFFSET) + (block_num << BLOCK_WIDTH)));
  // for (int i = 0; i < BLOCK_SIZE; i ++) {
  //   //log_write(" %x",buf[i]);
  // }
    //log_write("\r\n ");
  uintptr_t addr =  ((tag << get_tag_offset()) + (block_num << BLOCK_WIDTH));
  memcpy(guest_to_host(addr), buf, BLOCK_SIZE);
  //cnt_increase(cycle,6,0);
  //cycle_increase(6);
}

uint32_t mem_uncache_read(uintptr_t addr) {
  uint32_t *p = (uint32_t *)guest_to_host(addr & ~0x3);
  return *p;
}

void mem_uncache_write(uintptr_t addr, uint32_t data, uint32_t wmask) {
  uint32_t *p =  (uint32_t *)guest_to_host(addr & ~0x3);
  *p = (*p & ~wmask) | (data & wmask);
}
