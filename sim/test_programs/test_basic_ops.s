# Basic operations test: add, load, store
# This test verifies basic ALU operations and memory access

.section .text
.globl _start

_start:
    # Test 1: Basic ADD operations
    li x1, 10           # x1 = 10
    li x2, 20           # x2 = 20
    add x3, x1, x2      # x3 = x1 + x2 = 30
    
    # Test 2: ADDI operations
    addi x4, x3, 5      # x4 = x3 + 5 = 35
    
    # Test 3: Store to memory
    li x5, 0x80001000   # Memory address
    sd x3, 0(x5)        # Store x3 (30) to memory
    sd x4, 8(x5)        # Store x4 (35) to memory+8
    
    # Test 4: Load from memory
    ld x6, 0(x5)        # Load from memory to x6 (should be 30)
    ld x7, 8(x5)        # Load from memory+8 to x7 (should be 35)
    
    # Test 5: Verify loaded values
    add x8, x6, x7      # x8 = x6 + x7 = 30 + 35 = 65
    
    # Test 6: SUB operation
    sub x9, x8, x3      # x9 = x8 - x3 = 65 - 30 = 35
    
    # Exit with success code (0)
    li a0, 0            # Exit code 0
    li a7, 93           # syscall number for exit
    ecall               # Exit
