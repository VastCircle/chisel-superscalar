// Regression for MMIO skip data when a younger instruction overwrites the
// same architectural destination in a four-wide commit group. Run with
// VCS + TSMC28 + NEMU Difftest and +uart_tx=0; expect 512 Gs and GOOD TRAP.
// The MMIO load's physical result must be used, not the group's final a5.
  .section .text.init
  .globl _start
_start:
  li a4, 0x10000000
  li t0, 1
  sw t0, 8(a4)
  fence iorw, iorw
  li t2, 512
  li a0, 0x47
loop:
  lw a5, 0(a4)
  slli a3, a5, 32
  bltz a3, loop
  andi a5, a0, 255
  sw a5, 0(a4)
  addi t2, t2, -1
  bnez t2, loop
  fence iorw, iorw
  li a0, 0
  .word 0x0005006b
1: j 1b
