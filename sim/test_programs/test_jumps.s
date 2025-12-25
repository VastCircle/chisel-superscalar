# Jump instructions test
# This test verifies JAL and JALR instructions

.section .text
.globl _start

_start:
    # Test 1: JAL (Jump and Link)
    li x1, 0            # Initialize counter
    jal x2, func1       # Jump to func1, save return address in x2
    # Should return here
    addi x1, x1, 1      # x1 should be 1 after return
    
    # Test 2: Another JAL
    jal x3, func2       # Jump to func2, save return address in x3
    # Should return here
    addi x1, x1, 1      # x1 should be 2 after return
    
    # Test 3: JALR (Jump and Link Register)
    la x4, func3        # Load address of func3
    jalr x5, x4, 0      # Jump to func3, save return address in x5
    # Should return here
    addi x1, x1, 1      # x1 should be 3 after return
    
    # Test 4: Verify counter
    li x6, 3
    bne x1, x6, fail    # If x1 != 3, test failed
    
    # All tests passed
    j success

func1:
    # Simple function that returns
    jalr x0, x2, 0      # Return using saved address in x2

func2:
    # Another simple function
    jalr x0, x3, 0      # Return using saved address in x3

func3:
    # Third function
    jalr x0, x5, 0      # Return using saved address in x5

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
