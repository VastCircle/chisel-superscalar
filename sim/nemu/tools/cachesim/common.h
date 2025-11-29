#ifndef __COMMON_H__
#define __COMMON_H__

#include <stdint.h>
#include <stdlib.h>
#include <stdio.h>
#include <assert.h>
#include "debug.h"

#define exp2(x) (1 << (x))
#define mask_with_len(x) (exp2(x) - 1)

#define CONFIG_SDRAM_BASE 0xa0000000
#define CONFIG_FLASH_BASE 0x30000000

#define MEM_ADDR_BITS 32 
#define OTHER_ADDR_BITS 28
//#define MEM_SIZE (1ULL << MEM_ADDR_BITS) // 1MB
#define MEM_SIZE   (1ULL << 28) // 1MB
#define SDRAM_SIZE (1ULL << 29) // 1MB
#define FLASH_SIZE (1ULL << 28) // 1MB
#define BLOCK_WIDTH  block_width  // 64B
//#define BLOCK_WIDTH  2  // 64B
#define BLOCK_SIZE exp2(BLOCK_WIDTH)

typedef enum {w_cycle,r_cycle,read_hit,read_miss,write_hit,write_miss} cnt_type_t;
// 连接方式
#define CONFIG_ORG_DIRECT 
//#define CONFIG_ORG_GROUNP 
//#define CONFIG_ORG_FULL

// 替换算法
//#define CONFIG_ALGO_LRU 1
#define CONFIG_ALGO_Random
// grounp number, 几组, 
#define CONFIG_GROUNP_NUM_BITS grounp_num_bits
//#define CONFIG_GROUNP_NUM_BITS 0x00000002
// block size
#define CONFIG_CACHE_BSIZE_BITS BLOCK_WIDTH 
// block number
#define CONFIG_CACHE_BNUM_BITS block_num_bits
//#define CONFIG_CACHE_BNUM_BITS 0x00000004

#define CONFIG_BLOCK_SIZE   (1 << CONFIG_CACHE_BSIZE_BITS)
#define CONFIG_BLOCK_NUMBER (1 << CONFIG_CACHE_BNUM_BITS)

// #if defined(CONFIG_ORG_DIRECT)
// #define CONFIG_GROUNP_NUM   CONFIG_BLOCK_NUMBER
// #elif defined(CONFIG_ORG_GROUNP)
// #define CONFIG_GROUNP_NUM   (1 << CONFIG_GROUNP_NUM_BITS)
// #elif defined(CONFIG_ORG_FULL)
// #define CONFIG_GROUNP_NUM   1
// #endif


#define GET_ADDR_OPPSET(addr) ((addr & mask_with_len(CONFIG_CACHE_BSIZE_BITS)) & ~0x03)


// #if  defined(CONFIG_ORG_DIRECT)
// //#define TAG_BITS   (MEM_ADDR_BITS - CONFIG_CACHE_BSIZE_BITS - CONFIG_CACHE_BNUM_BITS)
// #define TAG_OFFSET  (CONFIG_CACHE_BSIZE_BITS + CONFIG_CACHE_BNUM_BITS)
// #define GET_CACHE_ADDR(addr) (addr >> CONFIG_CACHE_BSIZE_BITS) & mask_with_len(CONFIG_CACHE_BNUM_BITS)
// #elif defined(CONFIG_ORG_GROUNP)
// //#define TAG_BITS (MEM_ADDR_BITS - CONFIG_CACHE_BSIZE_BITS - CONFIG_GROUNP_NUM_BITS)
// #define TAG_OFFSET  (CONFIG_CACHE_BSIZE_BITS + CONFIG_GROUNP_NUM_BITS)
// #define GET_CACHE_ADDR(addr) (addr >> CONFIG_CACHE_BSIZE_BITS) & mask_with_len(CONFIG_GROUNP_NUM_BITS)
// #elif defined(CONFIG_ORG_FULL)
// //#define TAG_BITS (MEM_ADDR_BITS - CONFIG_CACHE_BSIZE_BITS)
// #define TAG_OFFSET  (CONFIG_CACHE_BSIZE_BITS  )
// #define GET_CACHE_ADDR(addr) 0
// #endif

// #if defined (CONFIG_ALGO_LRU)
// #define ALG "Least Recently Used"
// #elif defined (CONFIG_ALGO_FIFO)
// #define ALG "First In, First Out"
// #elif defined (CONFIG_ALGO_LFU)
// #define ALG "Least Frequently Used"
// #elif defined (CONFIG_ALGO_Random)
// #define ALG "Random Replacement"
// #else 
// #define ALG "none"
// #endif

extern uint16_t block_width;
extern uint16_t block_num_bits;
extern uint16_t replace_algorim;
extern uint16_t grounp_num_bits;
extern uint16_t origin_type;

typedef enum origin_type {
  Direct,
  Group,
  Full
} origin_type_t;

typedef enum replace_algorim {
  LRU,
  FIFO,
  LFU,
  Random
} replace_algorim_t;

//组
inline uint16_t get_group_num () {
  switch (origin_type) {
    case Direct:
      return CONFIG_BLOCK_NUMBER;
    case Group:
      return (1 << CONFIG_GROUNP_NUM_BITS);
    case Full:
      return 1;
    default:
      return -1;
  }
}
inline uint16_t get_cache_addr(uintptr_t addr) {
  switch(origin_type) {
    case Direct:
      return (addr >> CONFIG_CACHE_BSIZE_BITS) & mask_with_len(CONFIG_CACHE_BNUM_BITS);
    case Group:
      return (addr >> CONFIG_CACHE_BSIZE_BITS) & mask_with_len(CONFIG_GROUNP_NUM_BITS);
    case Full:
      return 0;
    default:
      return -1;
  }
}

inline uint8_t get_tag_offset() {
  switch(origin_type) {
    case Direct:
      return CONFIG_CACHE_BSIZE_BITS + CONFIG_CACHE_BNUM_BITS;
    case Group:
      return CONFIG_CACHE_BSIZE_BITS + CONFIG_GROUNP_NUM_BITS;
    case Full:
      return CONFIG_CACHE_BSIZE_BITS;
    default:
      return -1;
  }
}


extern FILE *log_fp;

typedef uint8_t bool;
#define true 1
#define false 0

void cnt_increase(cnt_type_t cnt_type,uint8_t cnt_value,bool is_inst);
void global_cnt_increase();
void log_rate(uintptr_t addr);

#endif
