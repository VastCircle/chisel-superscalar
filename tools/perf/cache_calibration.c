// Two identical, checked load windows: first cold, then warm.
#include <stdint.h>
#include <stdio.h>

static const volatile uint64_t data[8] __attribute__((aligned(64))) = {
  1, 2, 3, 4, 5, 6, 7, 8
};

static void marker(unsigned value)
{
  volatile uint32_t *tx = (volatile uint32_t *)0x10000000UL;
  asm volatile("fence iorw, iorw" ::: "memory");
  while (*tx & (1u << 31)) {}
  *tx = value;
  asm volatile("fence iorw, iorw" ::: "memory");
}

static __attribute__((noinline)) uint64_t sum_line(void)
{
  uint64_t sum = 0;
  for (unsigned i = 0; i < 128; i++)
    sum += data[i & 7];
  return sum;
}

int main(void)
{
  uint64_t sums[2];
  for (unsigned phase = 0; phase < 2; phase++) {
    marker(2);
    uint64_t sum = sum_line();
    marker(3);
    sums[phase] = sum;
    printf("CACHE_CAL phase=%u sum=%lu expected=576\n", phase, (unsigned long)sum);
  }
  if (sums[0] != 576 || sums[1] != 576)
    return 1;
  printf("CACHE_CAL PASS\n");
  return 0;
}
