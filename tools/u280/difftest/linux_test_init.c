#include <stddef.h>
#include <stdint.h>

enum {
  SYS_WRITE = 64,
  SYS_EXIT = 93,
};

static volatile uint64_t test_words[8192] __attribute__((aligned(4096)));

static inline long syscall3(long number, long arg0, long arg1, long arg2) {
  register long a0 asm("a0") = arg0;
  register long a1 asm("a1") = arg1;
  register long a2 asm("a2") = arg2;
  register long a7 asm("a7") = number;
  asm volatile("ecall" : "+r"(a0) : "r"(a1), "r"(a2), "r"(a7) : "memory");
  return a0;
}

static int write_all(const char *message, size_t length) {
  while (length != 0) {
    long written = syscall3(SYS_WRITE, 1, (long)message, (long)length);
    if (written <= 0) return -1;
    message += written;
    length -= (size_t)written;
  }
  return 0;
}

__attribute__((noreturn)) void _start(void) {
  int passed = 1;

  for (size_t i = 0; i < sizeof(test_words) / sizeof(test_words[0]); i++) {
    test_words[i] = UINT64_C(0x9e3779b97f4a7c15) ^
                    ((uint64_t)i * UINT64_C(0xd6e8feb86659fd93));
  }
  for (size_t i = sizeof(test_words) / sizeof(test_words[0]); i != 0; i--) {
    size_t index = i - 1;
    uint64_t expected = UINT64_C(0x9e3779b97f4a7c15) ^
                        ((uint64_t)index * UINT64_C(0xd6e8feb86659fd93));
    if (test_words[index] != expected) passed = 0;
  }

  volatile uint8_t *bytes = (volatile uint8_t *)test_words;
  bytes[4095] = 0x5a;
  bytes[4096] = 0xa5;
  if (bytes[4095] != 0x5a || bytes[4096] != 0xa5) passed = 0;

  if (passed) {
    static const char message[] = "[rv64-init] RV64IMA memory smoke PASS\n";
    if (write_all(message, sizeof(message) - 1) != 0) passed = 0;
  }
  if (!passed) {
    static const char message[] = "[rv64-init] RV64IMA memory smoke FAIL\n";
    write_all(message, sizeof(message) - 1);
  }
  syscall3(SYS_EXIT, passed ? 0 : 1, 0, 0);

  for (;;) asm volatile("j .");
}
