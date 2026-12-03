// Bare-metal direct-JAL recovery checks; NEMU verifies architectural state.
  .section .text.init
  .globl _start
  .option norelax
  .option norvc
_start:
  li t0, 0x10000000
  li t1, 1
  sw t1, 8(t0)
  li t1, 2
  sw t1, 0(t0)                 // STX measurement window
  fence iorw, iorw
  li s0, 0

  jal ra, near_function
return_near:
  la t3, return_near
  bne ra, t3, fail

  .balign 8
  beq zero, zero, taken_path
  jal zero, fail               // Younger wrong-path JAL must not retire.
taken_path:
  addi s0, s0, 5

  .option rvc
  .balign 8
  c.nop
  c.nop
  c.nop
  .option norvc
edge_jal:
  jal ra, edge_function        // Starts at the last parcel of a fetch block.
return_edge:
  la t3, return_edge
  bne ra, t3, fail

  .option rvc
  c.j compressed_target
  .option norvc
  jal zero, fail
compressed_target:
  addi s0, s0, 11

  .balign 8
  bne zero, zero, fail
  jal ra, near_function        // Earlier not-taken branch in the same block.
return_second:
  la t3, return_second
  bne ra, t3, fail

  li s2, 4
backward_loop:
  addi s0, s0, 1
  addi s2, s2, -1
  beq s2, zero, loop_done
  jal zero, backward_loop
loop_done:
  jal ra, far_function         // Beyond the small L1BTB displacement range.
return_far:
  la t3, return_far
  bne ra, t3, fail
  li t3, 46
  bne s0, t3, fail

  li t0, 0x10000000
  li t1, 3
  sw t1, 0(t0)                 // ETX before printing the result.
  fence iorw, iorw
  la a0, pass_message
  jal ra, put_string
  li a0, 0
  fence iorw, iorw
  .word 0x0005006b
1:
  jal zero, 1b

fail:
  li a0, 1
  fence iorw, iorw
  .word 0x0005006b
2:
  jal zero, 2b

near_function:
  addi s0, s0, 3
  jalr zero, 0(ra)
edge_function:
  addi s0, s0, 7
  jalr zero, 0(ra)
put_string:
  li t0, 0x10000000
3:
  lbu t1, 0(a0)
  beq t1, zero, 5f
4:
  lw t2, 0(t0)
  bltz t2, 4b
  sw t1, 0(t0)
  addi a0, a0, 1
  jal zero, 3b
5:
  jalr zero, 0(ra)

  .org 0x4000
far_function:
  addi s0, s0, 13
  jalr zero, 0(ra)

  .section .rodata
pass_message:
  .asciz "JAL_SMOKE PASS\n"
