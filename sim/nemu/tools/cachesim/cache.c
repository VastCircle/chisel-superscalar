#include "common.h"
#include <inttypes.h>
#include <string.h>

static struct count_t {
  uint64_t w_cycle;
  uint64_t r_cycle;
  uint64_t r_hit;
  uint64_t r_miss;
  uint64_t w_hit;
  uint64_t w_miss;
} cnt;

static struct a_cnt_t {
  struct count_t inst;
  struct count_t mem;
} a_cnt;


static uint64_t global_cnt = 0;

void global_cnt_increase() {
  global_cnt++;
}

void log_rate(uintptr_t addr) {
  global_cnt_increase();
    log_write("%8lx %lf\n",addr,(a_cnt.inst.r_miss * 1.0 / (a_cnt.inst.r_hit + a_cnt.inst.r_miss)));
}

void cnt_increase(cnt_type_t cnt_type,uint8_t cnt_value,bool is_inst) {
  switch (cnt_type) {
    case r_cycle:
      if (is_inst) {
        a_cnt.inst.r_cycle += cnt_value;
      }
      else {
        a_cnt.mem.r_cycle += cnt_value;
      }
      break;
    case w_cycle: 
      if (is_inst) {
        a_cnt.inst.w_cycle += cnt_value;
      }
      else {
        a_cnt.mem.w_cycle += cnt_value;
      }
      break;
    case read_hit:
      if (is_inst) {
        a_cnt.inst.r_hit += cnt_value;
      }
      else {
        a_cnt.mem.r_hit += cnt_value;
      }
      break;
    case read_miss:
      if (is_inst) {
        a_cnt.inst.r_miss += cnt_value;
      }
      else {
        a_cnt.mem.r_miss += cnt_value;
      }
      break;
    case write_hit:
      a_cnt.mem.w_hit += cnt_value;
      break;
    case write_miss:
      a_cnt.mem.w_miss += cnt_value;
      break;
    default:
      break;
  }
}


struct _CacheLine {
  uint32_t valid:1;
  uint32_t dirty:1;
  uint32_t tag;
};

typedef struct CacheLine {
  struct _CacheLine c;
  uint8_t *data;
} CacheLine;

CacheLine  *cache;


//typedef enum {lru = 0,fifo,lfu,random} replace_algorithm_t;
//替换算法
uint16_t random_get_cache_line(uint16_t cache_addr);
uint16_t fifo_get_cache_line(uint16_t cache_addr);
uint16_t lfu_get_cache_line(uint16_t cache_addr);
uint16_t lur_get_cache_line(uint16_t cache_addr);

int16_t check_cache_hit(uintptr_t tag, uint16_t cache_addr);
uint16_t get_cache_line(uint16_t cache_addr);

void mem_write(uintptr_t block_num,uintptr_t tag, const uint8_t *buf);
void mem_read(uintptr_t block_num, uintptr_t tag, const uint8_t *buf,bool is_inst);


// TODO: implement the following functions
uint32_t cache_read(uintptr_t addr,bool is_inst) {
  //log_write("begin read addr %lx \r\n",addr);
  uint16_t    cache_addr = get_cache_addr(addr);
  assert(cache_addr >= 0 && cache_addr < get_group_num());
  uintptr_t  cache_tag  = addr >> get_tag_offset();
  int16_t   hit_cache_line = check_cache_hit(cache_tag,cache_addr);
  if (hit_cache_line == -1) {
    int16_t block_num = get_cache_line(cache_addr);
    assert(block_num >= 0 && block_num < CONFIG_BLOCK_NUMBER);
    if (cache[block_num].c.dirty) {
      mem_write(cache_addr,cache[block_num].c.tag,cache[block_num].data);
      cnt_increase(r_cycle,6,is_inst);
      cache[block_num].c.dirty = 0;
    }
    mem_read(cache_addr,cache_tag,cache[block_num].data,is_inst);
    cnt_increase(r_cycle,25,is_inst);
    cache[block_num].c.valid = 1;
    cache[block_num].c.tag = cache_tag;
    cache[block_num].c.dirty = 0;
    //log_write("read ok ret data = %x\n",*(uint32_t *)(cache[block_num].data + GET_ADDR_OPPSET(addr)));
    cnt_increase(read_miss,1,is_inst);
    return *(uint32_t *)(cache[block_num].data + GET_ADDR_OPPSET(addr));
  }
  assert(hit_cache_line >= 0 && hit_cache_line < CONFIG_BLOCK_NUMBER);
  cnt_increase(read_hit,1,is_inst);
  //log_write("read hit %d\r\n",hit_cache_line);
  return *(uint32_t *)(cache[hit_cache_line].data + GET_ADDR_OPPSET(addr)) ;
}

void cache_write(uintptr_t addr, uint32_t data, uint32_t wmask) {
  uint16_t    cache_addr = get_cache_addr(addr);
  uintptr_t  cache_tag  = addr >> get_tag_offset();
  uintptr_t write_addr = addr >> CONFIG_CACHE_BSIZE_BITS;
  //log_write("begin write addr = %lx\n",write_addr);
  //123450 二进制 
  int16_t    hit_cache_line = check_cache_hit(cache_tag,cache_addr);
  if (hit_cache_line == -1) {
    int16_t block_num = get_cache_line(cache_addr);
    assert(block_num >= 0 && block_num < CONFIG_BLOCK_NUMBER);
    if (cache[block_num].c.dirty) {
      mem_write(cache_addr,cache[block_num].c.tag,cache[block_num].data);
      cnt_increase(w_cycle,6,0);
    }
    mem_read(cache_addr,cache_tag,cache[block_num].data,0);
    cnt_increase(w_cycle,25,0);
    cache[block_num].c.tag = cache_tag;
    cache[block_num].c.dirty = 1;
    cache[block_num].c.valid = 1;
    uint32_t write_data = ((*(uint32_t *)(cache[block_num].data + (GET_ADDR_OPPSET(addr)))) & ~wmask) | (wmask & data);
    memcpy(cache[block_num].data + (GET_ADDR_OPPSET(addr)),&write_data,4);
    cnt_increase(write_miss,1,0);
  }
  else {
    //log_write("write hit %d\r\n",hit_cache_line);

    assert(hit_cache_line >= 0 && hit_cache_line < CONFIG_BLOCK_NUMBER);
    uint32_t write_data = ((*(uint32_t *)(cache[hit_cache_line].data + (GET_ADDR_OPPSET(addr)))) & ~wmask) | (wmask & data);
    memcpy(cache[hit_cache_line].data + (GET_ADDR_OPPSET(addr)),&write_data,4);
    cache[hit_cache_line].c.dirty = 1;
    cnt_increase(write_hit,1,0);
  }
  //log_write("stop write data = %x\n",data);
}

void init_cache() {
  log_write("block_width = %d\n",block_width);
  log_write("block_num_bits = %d\n",block_num_bits);
  log_write("replace_algorim = %d\n",replace_algorim);
  log_write("grounp_num_bits = %d\n",grounp_num_bits);
  log_write("origin_type = %d\n",origin_type);

  cache = (CacheLine *)malloc(sizeof(CacheLine) * CONFIG_BLOCK_NUMBER);
  for (int i = 0 ; i < CONFIG_BLOCK_NUMBER; i++) {
    cache[i].c.valid = 0;
    cache[i].c.dirty = 0;
    cache[i].c.tag = 0;
    cache[i].data = (uint8_t *)malloc(sizeof(uint8_t) * CONFIG_BLOCK_SIZE);
  }
}

int16_t check_cache_hit(uintptr_t tag, uint16_t cache_addr) {
  uint16_t cache_addr_begin = cache_addr * (CONFIG_BLOCK_NUMBER / get_group_num());
  //log_write("cache_addr_begin = %x\n",cache_addr_begin);
  for (int i = 0; i < CONFIG_BLOCK_NUMBER / get_group_num() ; i++) {
    if (cache[cache_addr_begin + i].c.valid && cache[cache_addr_begin + i].c.tag == tag) {
      return cache_addr_begin  + i;
    }
  }
  return -1;
}

uint16_t get_cache_line(uint16_t cache_addr) {
  uint16_t cache_addr_begin = cache_addr * (CONFIG_BLOCK_NUMBER / get_group_num());
  for (int i = 0; i < CONFIG_BLOCK_NUMBER / get_group_num(); i++) {
    if (!cache[cache_addr_begin + i].c.valid) {
      return i + cache_addr_begin;
    }
  }
  if (origin_type == Direct) {
    return cache_addr;
  }

 switch (replace_algorim) {
    case LRU:
      return lur_get_cache_line(cache_addr_begin);
    case FIFO:
      return fifo_get_cache_line(cache_addr_begin);
    case LFU:
      return lfu_get_cache_line(cache_addr_begin);
    case Random:
      return random_get_cache_line(cache_addr_begin);
    default:
      return -1;
  }
  
  // #if defined(CONFIG_ALGO_LRU)
  //   return lur_get_cache_line(cache_addr_begin);
  // #elif defined(CONFIG_ALGO_FIFO)
  //   return fifo_get_cache_line(cache_addr_begin);
  // #elif defined(CONFIG_ALGO_LFU)
  //   return lfu_get_cache_line(cache_addr_begin);
  // #elif defined(CONFIG_ALGO_Random)
  //   return random_get_cache_line(cache_addr_begin);
  // #endif
}

//算法
void display_statistic(void) {
  // printf("Cycle: %ld\n", a_cnt.inst.r_cycle);
  // printf("Hit: %ld\n", a_cnt.inst.r_hit + a_cnt.mem.r_hit + a_cnt.mem.w_hit);
  // printf("Miss: %ld\n", a_cnt.inst.r_miss + a_cnt.mem.r_miss + a_cnt.mem.w_miss);

  printf("\r\n %7ld  %7ld %7ld  \r\n",
     a_cnt.inst.r_hit,
     a_cnt.inst.r_miss,
     a_cnt.inst.r_cycle 
     );

  log_write("\r\nicache cnt  | %7ld | %7ld | %7.2f%% \r\nicache time | %7ld | %7ld |AMAT : %.4lf \r\n",
     a_cnt.inst.r_hit,
     a_cnt.inst.r_miss,
     a_cnt.inst.r_hit * 100.0 / (a_cnt.inst.r_hit + a_cnt.inst.r_miss),
     a_cnt.inst.r_hit * 1,
     a_cnt.inst.r_cycle - a_cnt.inst.r_hit,
     (a_cnt.inst.r_cycle) * 1.0 / (a_cnt.inst.r_hit + a_cnt.inst.r_miss)
     );

 printf(" %7ld  %7ld  "
         " %7ld  %7ld  "
         " %7ld  %7ld  ",
     a_cnt.mem.r_hit,
     a_cnt.mem.r_miss,
     a_cnt.mem.w_hit,
     a_cnt.mem.w_miss,
     a_cnt.mem.r_cycle ,
     a_cnt.mem.w_cycle
     );

  log_write("\r\ndcache rcnt  | %7ld | %7ld | %7.2f%% "
      "\r\ndcache wcnt  | %7ld | %7ld | %7.2f%% "
      "\r\ndcache cnt   | %7ld | %7ld | %7.2f%% "
      "\r\ncache rtime  | %7ld | %7ld |AMAT : %.4lf"
      "\r\ncache wtime  | %7ld | %7ld |AMAT : %.4lf"
      "\r\ncache time   | %7ld | %7ld |AMAT : %.4lf\r\n",
     a_cnt.mem.r_hit,
     a_cnt.mem.r_miss,
     a_cnt.mem.r_hit * 100.0 / (a_cnt.mem.r_hit + a_cnt.mem.r_miss),
     a_cnt.mem.w_hit,
     a_cnt.mem.w_miss,
     a_cnt.mem.w_hit * 100.0 / (a_cnt.mem.w_hit + a_cnt.mem.w_miss),
     a_cnt.mem.w_hit + a_cnt.mem.r_hit,
     a_cnt.mem.w_miss + a_cnt.mem.r_miss,
    (a_cnt.mem.w_hit + a_cnt.mem.r_hit) * 100.0 / (a_cnt.mem.r_hit + a_cnt.mem.r_miss + a_cnt.mem.w_hit + a_cnt.mem.w_miss),
     a_cnt.mem.r_hit * 1,
     a_cnt.mem.r_cycle - a_cnt.mem.r_hit,
     (a_cnt.mem.r_cycle) * 1.0 / (a_cnt.mem.r_hit + a_cnt.mem.r_miss),
     a_cnt.mem.w_hit * 1,
     a_cnt.mem.w_cycle - a_cnt.mem.w_hit,
     (a_cnt.mem.w_cycle) * 1.0 / (a_cnt.mem.r_hit + a_cnt.mem.r_miss),
     (a_cnt.mem.w_hit + a_cnt.mem.r_hit)* 1,
     a_cnt.mem.r_cycle + a_cnt.mem.w_cycle - a_cnt.mem.w_hit - a_cnt.mem.r_hit,
     (a_cnt.mem.r_cycle + a_cnt.mem.w_cycle) * 1.0 / (a_cnt.mem.r_hit + a_cnt.mem.r_miss + a_cnt.mem.w_hit + a_cnt.mem.w_miss)
     );

  for (int i = 0; i < CONFIG_BLOCK_NUMBER; i++) {
    free(cache[i].data);
  }
  free(cache);
  fclose(log_fp);
}
