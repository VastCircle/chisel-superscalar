# Branch instructions test
# This test verifies conditional branch instructions

.section .text
.globl _start

_start:
    # Test 1: BEQ (Branch if Equal)
    li x1, 10
    li x2, 10
    bne x1, x2, fail    # Should not branch (x1 == x2)
    beq x1, x2, test2   # Should branch (x1 == x2)
    j fail              # Should not reach here

test2:
    # Test 2: BNE (Branch if Not Equal)
    li x3, 5
    li x4, 10
    beq x3, x4, fail    # Should not branch (x3 != x4)
    bne x3, x4, test3   # Should branch (x3 != x4)
    j fail              # Should not reach here

test3:
    # Test 3: BLT (Branch if Less Than)
    li x5, 5
    li x6, 10
    bge x5, x6, fail    # Should not branch (x5 < x6)
    blt x5, x6, test4   # Should branch (x5 < x6)
    j fail              # Should not reach here

test4:
    # Test 4: BGE (Branch if Greater or Equal)
    li x7, 10
    li x8, 5
    blt x7, x8, fail    # Should not branch (x7 >= x8)
    bge x7, x8, test5   # Should branch (x7 >= x8)
    j fail              # Should not reach here

test5:
    # Test 5: BLTU (Branch if Less Than Unsigned)
    li x9, 5
    li x10, 10
    bgeu x9, x10, fail  # Should not branch (x9 < x10 unsigned)
    bltu x9, x10, test6 # Should branch (x9 < x10 unsigned)
    j fail              # Should not reach here

test6:
    # Test 6: BGEU (Branch if Greater or Equal Unsigned)
    li x11, 10
    li x12, 5
    bltu x11, x12, fail # Should not branch (x11 >= x12 unsigned)
    bgeu x11, x12, success # Should branch (x11 >= x12 unsigned)
    j fail              # Should not reach here

success:
    # All tests passed
    li a0, 0            # Exit code 0 (success)
    li a7, 93           # syscall number for exit
    ecall               # Exit

fail:
    # Test failed
    li a0, 1            # Exit code 1 (failure)
    li a7, 93           # syscall number for exit
    ecall               # Exit
