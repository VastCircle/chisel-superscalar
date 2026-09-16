# Branch-prediction microbenchmark
#
# The phases deliberately use stable, alternating, and periodic directions.  The
# loop-control branches are part of the measured stream, so compare only runs
# built from this exact source and iteration count.

.equ ITERATIONS, 4096
.equ CALL_ITERATIONS, 1024

.section .text
.globl _start

_start:
    # Strongly taken backward conditional branch, then one not-taken exit.
    li t0, 0
    li t1, ITERATIONS
.Lmostly_taken:
    addi t0, t0, 1
    blt t0, t1, .Lmostly_taken

    # A static conditional branch that is always not taken.
    li t0, 0
    li t1, ITERATIONS
.Lmostly_not_taken:
    bne zero, zero, .Lunexpected
    addi t0, t0, 1
    blt t0, t1, .Lmostly_not_taken

    # One static branch with an alternating taken/not-taken outcome.
    li t0, 0
    li t1, ITERATIONS
    li s0, 0
.Lalternating:
    andi t2, t0, 1
    beq t2, zero, .Lalternating_taken
    addi s0, s0, 1
.Lalternating_taken:
    addi t0, t0, 1
    blt t0, t1, .Lalternating
    li t2, ITERATIONS / 2
    bne s0, t2, .Lfail

    # One static branch with a T,T,T,N periodic outcome.
    li t0, 0
    li t1, ITERATIONS
    li s1, 0
    li t3, 3
.Ltttn:
    andi t2, t0, 3
    bne t2, t3, .Ltttn_taken
    addi s1, s1, 1
.Ltttn_taken:
    addi t0, t0, 1
    blt t0, t1, .Ltttn
    li t2, ITERATIONS / 4
    bne s1, t2, .Lfail

    # Repeated fixed call/return pairs exercise JAL and JALR target prediction.
    li t0, 0
    li t1, CALL_ITERATIONS
    li s2, 0
.Lcall_loop:
    jal ra, .Lcallee
    addi t0, t0, 1
    blt t0, t1, .Lcall_loop
    li t2, CALL_ITERATIONS
    bne s2, t2, .Lfail
    jal zero, .Lsuccess

.Lcallee:
    addi s2, s2, 1
    jalr zero, ra, 0

.Lunexpected:
.Lfail:
    li a0, 1
    .word 0x0000006b

.Lsuccess:
    li a0, 0
    .word 0x0000006b
