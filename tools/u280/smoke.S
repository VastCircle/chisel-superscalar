/* Minimal UART + HTIF test. No NEMU-specific trap instruction or runtime. */
.section .text.init
.globl _start
_start:
  li t0, 0x10000000
  li t1, 0x10001
  sw t1, 8(t0)                 /* TX enable, empty-FIFO watermark */
  la t2, message
1:
  lbu t3, 0(t2)
  beqz t3, 3f
2:
  lw t4, 0(t0)
  bltz t4, 2b                  /* Wait for TX FIFO space */
  sw t3, 0(t0)
  addi t2, t2, 1
  j 1b
3:
  lw t4, 20(t0)                /* Wait for TX FIFO to become empty */
  andi t4, t4, 1
  beqz t4, 3b
  lw t4, 24(t0)                /* Allow the last serialized frame to drain */
  addi t4, t4, 1
  slli t4, t4, 4
5:
  addi t4, t4, -1
  bnez t4, 5b
  fence rw, rw
  la t0, tohost
  li t1, 1                     /* HTIF exit status 0 */
  sd t1, 0(t0)
  fence rw, rw                  /* Publish completion through the store buffer */
4:
  j 4b

.section .rodata
message:
  .asciz "SUPERSCALAR U280 UART PASS\n"

.section .tohost,"aw",@progbits
.balign 64
.globl tohost
tohost: .dword 0
.balign 64
.globl fromhost
fromhost: .dword 0
