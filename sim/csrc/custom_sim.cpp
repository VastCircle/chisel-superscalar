/***************************************************************************************
* Custom simulator hooks for SuperscalarCore
* 
* This file provides hooks to initialize custom signals in the SimTop module.
* These hooks are called by the difftest framework at appropriate times.
***************************************************************************************/

#include "VSimTop.h"

// Reset vector - where the processor starts execution  
#define RESET_VECTOR 0x80000000UL

// This function is called by DPI-C from the Verilog/SystemVerilog code
// We use it to initialize our custom signals
extern "C" void simtop_set_init_signals(long long initPC, char start);

// Global pointer to DUT (set by difftest framework)
static VSimTop *g_dut = nullptr;

extern "C" void set_dut_ptr(void *dut) {
    g_dut = (VSimTop *)dut;
    if (g_dut) {
        // Initialize signals when DUT pointer is set
        g_dut->initPC = RESET_VECTOR;
        g_dut->start = 1;
    }
}

// Hook called during each simulation step
// We use this to ensure our signals stay set
extern "C" void simtop_step_hook() {
    if (g_dut) {
        // Keep initPC and start asserted
        if (g_dut->initPC == 0) {
            g_dut->initPC = RESET_VECTOR;
        }
        if (g_dut->start == 0 && g_dut->reset == 0) {
            // If not in reset and start is low, set it high
            g_dut->start = 1;
        }
    }
}
