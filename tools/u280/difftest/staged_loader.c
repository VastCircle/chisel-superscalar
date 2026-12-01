/* CPU-assisted DDR loader for the shell's 1 MiB PCIe BAR.
 * Shared lines are explicitly evicted: this BAR is not cache coherent.
 * The host verifies every transferred byte and aborts on a mismatch.
 * The current FPGA has a replacement-policy wiring issue; this is a boot
 * bring-up helper, and a successful full readback is required before boot.
 * Scratch [0x80080000,0x800a0000) must remain outside loaded destinations.
 */
typedef unsigned long u64;
static volatile u64 *const command = (void *)0x80001000UL;
static volatile u64 *const ack = (void *)0x80001040UL;
static volatile u64 *const buffer = (void *)0x80010000UL;

static inline void fence(void) { __asm__ volatile("fence rw,rw" ::: "memory"); }
static void evict_set(void) {
  u64 scratch;
  for (u64 p = 0x80081000UL; p < 0x80089000UL; p += 4096) {
    __asm__ volatile("ld %0,0(%1)" : "=r"(scratch) : "r"(p) : "memory");
    __asm__ volatile("ld %0,64(%1)" : "=r"(scratch) : "r"(p) : "memory");
  }
  fence();
}
static void evict_all(void) {
  u64 scratch;
  fence();
  for (u64 p = 0x80080000UL; p < 0x800a0000UL; p += 64) {
    __asm__ volatile("ld %0,0(%1)" : "=r"(scratch) : "r"(p) : "memory");
  }
  fence();
}
void loader_main(void) {
  u64 previous = 0;
  for (;;) {
    evict_set();
    u64 sequence = command[0];
    if (!sequence || sequence == previous) continue;
    evict_all();
    u64 address = command[1], count = command[2], operation = command[3];
    volatile u64 *destination = (void *)address;
    if (operation == 3) {
      ack[1] = 0;
      ack[0] = sequence;
      for (u64 i = 0; i < 10000; i++) __asm__ volatile("nop" ::: "memory");
      evict_all();
      evict_all();
      fence();
      __asm__ volatile("1: j 1b" ::: "memory");
      __builtin_unreachable();
    }
    if (address < 0x80100000UL || count > 65536 || (count & 7)) {
      ack[1] = 0xbad;
    } else {
      if (operation == 1)
        for (u64 i = 0; i < count / 8; i++) destination[i] = buffer[i];
      else
        for (u64 i = 0; i < count / 8; i++) buffer[i] = destination[i];
      evict_all();
      ack[1] = 0;
    }
    ack[0] = sequence;
    for (u64 i = 0; i < 1000; i++) __asm__ volatile("nop" ::: "memory");
    evict_set();
    previous = sequence;
  }
}
__asm__(".section .text.entry,\"ax\"\n.global _start\n_start:\n"
        "li sp,0x8007f000\ncall loader_main\n1: j 1b\n");
