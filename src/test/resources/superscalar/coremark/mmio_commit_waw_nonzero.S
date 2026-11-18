// Complement the TXDATA (zero) regression with TXCTRL readback (one).
// Expect GOOD TRAP with Difftest enabled, including in batch mode.
  .section .text.init
  .globl _start
_start:
  li a4, 0x10000000
  li t0, 1
  sw t0, 8(a4)
  fence iorw, iorw
  li t2, 64
  li t4, 1
  slli t4, t4, 32
  li a0, 0x47
loop:
  lw a5, 8(a4)
  slli a3, a5, 32
  bne a3, t4, fail
  andi a5, a0, 255
  addi t2, t2, -1
  bnez t2, loop
  li a0, 0
  .word 0x0005006b
fail:
  li a0, 1
  .word 0x0005006b
1: j 1b
