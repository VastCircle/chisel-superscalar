.section .text.entry,"ax"
.global _start
.option norvc
_start:
#ifdef USE_SV39
  li t0, 0x80004000
  li t1, 512
0:
  sd zero, 0(t0)
  addi t0, t0, 8
  addi t1, t1, -1
  bnez t1, 0b
  li t0, 0x80004000
  li t1, 0x200000cf
  sd t1, 16(t0)
  li t2, 2816
  add t2, t0, t2
  sd t1, 0(t2)
  li t0, 0x3fffffff
  csrw pmpaddr0, t0
  li t0, 0xf
  csrw pmpcfg0, t0
  sfence.vma
  li t0, 0x8000000000080004
  csrw satp, t0
  li t0, 0x800
  csrw mstatus, t0
  la t0, s_mode_start
  csrw mepc, t0
  mret
s_mode_start:
  li a0, 0xffffffd801c53a00
#else
  li a0, 0x81c53a00
#endif
  mv t1, a0
  li t2, 32
0:
  sd zero, 0(t1)
  addi t1, t1, 8
  addi t2, t2, -1
  bnez t2, 0b
  li a5, 0x30000
  sw a5, 0(a0)
  sd a0, 64(a0)
  sw zero, 128(a0)
#ifdef EVICT_CACHE
  li t0, 1000
#else
  li t0, 100000
#endif
1:
#ifdef EVICT_CACHE
  li t3, 0x80080000
  li t4, 0x800a0000
4:
  ld t5, 0(t3)
  addi t3, t3, 64
  bne t3, t4, 4b
  fence rw,rw
#endif
#ifdef WORD_PAIR
  li t1, 1025
  li t2, 1024
  li t3, -2
  subw a5, t1, t2
  and a5, a5, t3
  sw a5, 0(a0)
  subw a5, t2, a5
  sw a5, 4(a0)
  lw t4, 0(a0)
  addi t4, t4, 1
  sw t4, 0(a0)
  lw a5, 4(a0)
  bne a5, t2, 3f
#else
  # Match irq_modify_status's partial stores and repeated load of flags.
  lw a5, 136(a0)
  lw a3, 128(a0)
  ld a4, 64(a0)
  li a2, 0x31600
  sw a2, 128(a0)
  lw a1, 0(a4)
  li a5, -44048
  and a5, a1, a5
  sw a5, 0(a4)
  lw a5, 128(a0)
  bne a5, a2, 3f
#endif
  addi t0, t0, -1
  bnez t0, 1b
  li a0, 0
  .word 0x0005006b
2: j 2b
3:
  li a0, 1
  .word 0x0005006b
  j 2b
