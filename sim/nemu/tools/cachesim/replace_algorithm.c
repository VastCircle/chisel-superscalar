#include "common.h"

uint16_t reg = 0x1;
uint16_t lfsr_calculate(uint16_t *reg) {
    // 把最低位顶了,最高位用异或的结果填充
    uint16_t x = *reg;
    uint16_t x1 = (x << 15) >> 15; //0位
    uint16_t x2 = (x << 13) >> 15; //2位
    uint16_t x3 = (x << 12) >> 15; //3位
    uint16_t x4 = (x << 10) >> 15; //5位
    uint16_t res = x1 ^ x2 ^ x3 ^ x4;
    x = (x >> 1) + (res << 15);
    return x;
}

uint16_t random_get_cache_line(uint16_t cache_addr) {
  reg = lfsr_calculate(&reg);
  return cache_addr + (reg % (CONFIG_BLOCK_NUMBER / get_group_num()));
}

uint16_t fifo_get_cache_line(uint16_t cache_addr) {return 0;}
uint16_t lfu_get_cache_line(uint16_t cache_addr) {return 0;}
uint16_t lur_get_cache_line(uint16_t cache_addr) {return 0;}