#define DRAM_BASE 0x80000000

.option push
.option norvc

.section .text.start, "ax", @progbits
.globl _start
_start:
  j boot

.section .text.hang, "ax", @progbits
.globl _hang
_hang:
boot:
  addi t0, zero, 1
  slli t0, t0, 31
  csrr a0, mhartid
  la a1, _dtb
  jalr zero, 0(t0)

.section .rodata.dtb, "a", @progbits
.globl _dtb
.align 5, 0
_dtb:
.ascii "DTB goes here"

.option pop
