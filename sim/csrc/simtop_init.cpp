/***************************************************************************************
* Custom initialization for SuperscalarCore SimTop
* 
* This file provides initialization for custom signals that are specific to our
* processor design and not part of the standard difftest interface.
***************************************************************************************/

#include "VSimTop.h"

// Reset vector - where the processor starts execution
#define RESET_VECTOR 0x80000000UL

/**
 * Initialize custom SimTop signals
 * This function should be called after reset but before starting simulation
 */
extern "C" void simtop_init(VSimTop *dut) {
    // Set the initial PC to the reset vector
    dut->initPC = RESET_VECTOR;
    
    // Set start signal to begin execution
    dut->start = 1;
}

/**
 * Hook that is called during reset cycles
 * Keep initialization signals stable during reset
 */
extern "C" void simtop_reset_hook(VSimTop *dut) {
    dut->initPC = RESET_VECTOR;
    dut->start = 0;  // Keep start low during reset
}

/**
 * Hook that is called after reset is released
 * Assert start signal to begin execution
 */
extern "C" void simtop_post_reset_hook(VSimTop *dut) {
    dut->initPC = RESET_VECTOR;
    dut->start = 1;  // Assert start after reset
}
