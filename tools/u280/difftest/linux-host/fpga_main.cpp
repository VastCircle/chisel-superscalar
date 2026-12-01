/***************************************************************************************
* Copyright (c) 2025 Beijing Institute of Open Source Chip (BOSC)
* Copyright (c) 2020-2025 Institute of Computing Technology, Chinese Academy of Sciences
*
* DiffTest is licensed under Mulan PSL v2.
* You can use this software according to the terms and conditions of the Mulan PSL v2.
* You may obtain a copy of Mulan PSL v2 at:
*          http://license.coscl.org.cn/MulanPSL2
*
* THIS SOFTWARE IS PROVIDED ON AN "AS IS" BASIS, WITHOUT WARRANTIES OF ANY KIND,
* EITHER EXPRESS OR IMPLIED, INCLUDING BUT NOT LIMITED TO NON-INFRINGEMENT,
* MERCHANTABILITY OR FIT FOR A PARTICULAR PURPOSE.
*
* See the Mulan PSL v2 for more details.
***************************************************************************************/

#include <cstdlib>
#include <cstring>
#include "device.h"
#include "diffstate.h"
#include "difftest.h"
#include "flash.h"
#include "goldenmem.h"
#include "mpool.h"
#include "ram.h"
#include "refproxy.h"
#include "xdma.h"
#include <condition_variable>
#include <getopt.h>
#include <mutex>
#include <unistd.h>
#include <chrono>
#ifdef FPGA_SIM
#include "xdma_sim.h"
#endif // FPGA_SIM
#ifdef USE_SERIAL_PORT
#include "serial_port.h"
#endif // USE_SERIAL_PORT

void fpga_finish();

enum {
  FPGA_RUN,
  FPGA_GOODTRAP,
  FPGA_EXCEED,
  FPGA_FAIL,
} fpga_state;

static char work_load[256] = "/dev/zero";
static char *flash_bin_file = NULL;
static uint8_t fpga_result = FPGA_RUN;
static bool enable_difftest = true;
static uint64_t max_instrs = 0;
static uint64_t warmup_instr = 0;

void fpga_init();
void fpga_step();
void set_diff_ref_so(char *s);
void args_parsing(int argc, char *argv[]);

FpgaXdma *xdma_device = NULL;
#ifdef USE_SERIAL_PORT
SerialPort *serial_port = NULL;
#endif // USE_SERIAL_PORT
int main(int argc, char *argv[]) {
  args_parsing(argc, argv);

  fpga_init();

  printf("fpga init\n");
  xdma_device->start(); // Trigger stop by fpga_nstep
  fpga_finish();
  printf("difftest releases the fpga device and exits\n");
  return 0;
}

void set_diff_ref_so(char *s) {
  extern const char *difftest_ref_so;
  char *buf = (char *)malloc(256);
  strcpy(buf, s);
  difftest_ref_so = buf;
}

void fpga_init() {
  xdma_device = new FpgaXdma();
#ifndef FPGA_SIM
  xdma_device->fpga_reset_io(true);
  usleep(1000);
#endif // FPGA_SIM

#ifdef USE_SERIAL_PORT
  serial_port = new SerialPort("/dev/ttyUSB0");
  serial_port->start();
#endif // USE_SERIAL_PORT

  init_ram(work_load, DEFAULT_EMU_RAM_SIZE);
  init_flash(flash_bin_file);

  if (getenv("U280_NO_DIFF")) {
    enable_difftest = false;
    fprintf(stderr, "U280 boot observation: NEMU comparison disabled explicitly\n");
  }
  difftest_init();

  init_device();
  init_goldenmem();
  init_nemuproxy(DEFAULT_EMU_RAM_SIZE);

#ifndef FPGA_SIM
#ifdef USE_XDMA_DDR_LOAD
  xdma_device->ddr_load_workload(work_load);
#endif // USE_XDMA_DDR_LOAD
#ifndef U280_DIFFTEST
  xdma_device->fpga_reset_io(false);
#endif // U280_DIFFTEST
#endif // FPGA_SIM
}

void fpga_finish() {
  delete xdma_device;
#ifdef USE_SERIAL_PORT
  serial_port->stop();
  delete serial_port;
#endif // USE_SERIAL_PORT

  common_finish();

  difftest_finish();
  goldenmem_finish();
  finish_device();

  delete simMemory;
  simMemory = nullptr;
}

void fpga_display_result(int ret) {
  for (int i = 0; i < NUM_CORES; i++) {
    printf("Core %d: ", i);
    uint64_t pc = difftest[i]->get_trap_event()->pc;
    switch (ret) {
      case FPGA_GOODTRAP: eprintf(ANSI_COLOR_GREEN "HIT GOOD TRAP at pc = 0x%" PRIx64 "\n" ANSI_COLOR_RESET, pc); break;
      case FPGA_EXCEED:
        eprintf(ANSI_COLOR_YELLOW "EXCEEDING INSTR LIMIT at pc = 0x%" PRIx64 "\n" ANSI_COLOR_RESET, pc);
        break;
      case FPGA_FAIL: eprintf(ANSI_COLOR_RED "FAILED at pc = 0x%" PRIx64 "\n" ANSI_COLOR_RESET, pc); break;
      default: eprintf(ANSI_COLOR_RED "Unknown trap code: %d\n", ret);
    }
    difftest[i]->display_stats();
    if (warmup_instr != 0) {
      difftest[i]->warmup_display_stats();
    }
  }
}

// Recover UART writes from retiring instructions, without changing the DUT.
// Process lanes in order using actual per-lane writeback to handle group WAW.
static void trace_console(uint8_t step) {
  static uint64_t regs[32] = {};
  static size_t index = 0;
  static FILE *console = []() -> FILE * {
    const char *path = getenv("U280_CONSOLE");
    return path ? fopen(path, "w") : stderr;
  }();
  static uint64_t committed = 0;
  static uint64_t last_pc = 0;
  static auto last_report = std::chrono::steady_clock::now();
  static uint64_t report_instructions = 0;
  static uint64_t console_target = getenv("U280_CONSOLE_TARGET") ? strtoull(getenv("U280_CONSOLE_TARGET"), nullptr, 0) : 0;
  static uint64_t uart_base = 0x10000000;
  for (size_t cycle = 0; cycle < step; cycle++) {
    const auto *state = diffstate_buffer[0]->get(0, index);
    index = (index + 1) % CONFIG_DIFFTEST_BUFLEN;
    if (state->event.valid) {
      static size_t event_count = 0;
      if (++event_count <= 100 || event_count % 100000 == 0)
      fprintf(stderr, "U280 event: pc=%016lx instruction=%08x interrupt=%u exception=%u mepc=%016lx sepc=%016lx mtval=%016lx stval=%016lx\n", state->event.exceptionPC, state->event.exceptionInst, state->event.interrupt, state->event.exception, state->csr.mepc, state->csr.sepc, state->csr.mtval, state->csr.stval);
      if (!enable_difftest) const_cast<DifftestArchEvent &>(state->event).valid = 0;
    }
    const auto now = std::chrono::steady_clock::now();
    if (now - last_report > std::chrono::seconds(2)) {
      fprintf(stderr, "U280 heartbeat: instr=%lu delta=%lu cycle=%lu last_pc=%016lx priv=%lu satp=%016lx mstatus=%016lx mie=%016lx mip=%016lx mepc=%016lx mcause=%lu mtval=%016lx\n", state->trap.instrCnt, state->trap.instrCnt-report_instructions, state->trap.cycleCnt, last_pc, state->csr.privilegeMode, state->csr.satp, state->csr.mstatus, state->csr.mie, state->csr.mip, state->csr.mepc, state->csr.mcause, state->csr.mtval);
      if (state->trap.instrCnt == report_instructions)
        for (unsigned reg = 0; reg < 32; reg++) fprintf(stderr, "U280 x%02u=%016lx%s", reg, regs[reg], reg % 4 == 3 ? "\n" : " ");
      report_instructions = state->trap.instrCnt;
      last_report = now;
    }
    for (size_t lane = 0; lane < CONFIG_DIFF_COMMIT_WIDTH; lane++) {
      const auto &c = state->commit[lane];
      if (!c.valid) continue;
      last_pc = c.pc;
      const uint32_t ins = c.instr;
      if (console_target && c.pc == console_target) {
        fputc(regs[11] & 255, console);
        fflush(console);
      }
      unsigned rs1 = ins >> 15 & 31, rs2 = ins >> 20 & 31;
      int32_t imm = 0;
      bool store = (ins & 0x7f) == 0x23;
      if (store) imm = static_cast<int32_t>((ins & 0xfe000000) | ((ins >> 7 & 31) << 20)) >> 20;
      const unsigned quadrant = ins & 3, funct = ins >> 13 & 7;
      if (quadrant == 0 && (funct == 6 || funct == 7)) {
        store = true; rs1 = 8 + (ins >> 7 & 7); rs2 = 8 + (ins >> 2 & 7);
        imm = (ins >> 10 & 7) << 3;
        imm |= funct == 6 ? ((ins >> 6 & 1) << 2) | ((ins >> 5 & 1) << 6) : ((ins >> 5 & 3) << 6);
      } else if (quadrant == 2 && (funct == 6 || funct == 7)) {
        store = true; rs1 = 2; rs2 = ins >> 2 & 31;
        imm = funct == 6 ? ((ins >> 9 & 15) << 2) | ((ins >> 7 & 3) << 6)
                         : ((ins >> 10 & 7) << 3) | ((ins >> 7 & 7) << 6);
      }
      if (store) {
        const uint64_t addr = regs[rs1] + imm, data = regs[rs2];
        if (getenv("U280_PTE_TRACE") && addr >= 0x81000000 && addr < 0x81008000)
          fprintf(stderr, "PTE pc=%lx addr=%lx data=%lx\n", c.pc, addr, data);
        if (getenv("U280_LOADER_TRACE") && addr >= 0x80001000 && addr < 0x80001050)
          fprintf(stderr, "MAILBOX pc=%lx addr=%lx data=%lx\n", c.pc, addr, data);
        // The Linux driver programs UART DIV after ioremap. Track that virtual
        // base too; physical M-mode SBI UART writes retain the fixed address.
        if ((addr & 4095) == 24 && data >= 519 && data <= 521 && c.skip) uart_base = addr - 24;
        if (addr == 0x10000000 || (!console_target && addr == uart_base)) {
          fputc(data & 255, console);
          fflush(console);
        }
      }
      if (getenv("U280_BOOT_TRACE") && (c.pc >= 0x80200000 || (c.pc >= 0x80000600 && c.pc < 0x800006b0)))
        fprintf(stderr, "BOOT pc=%016lx instruction=%08x sp=%016lx a0=%016lx a1=%016lx satp=%016lx priv=%lu\n", c.pc, c.instr, regs[2], regs[10], regs[11], state->csr.satp, state->csr.privilegeMode);
      if (c.rfwen && c.wdest) regs[c.wdest] = state->commit_data[lane].data;
      if (!enable_difftest) const_cast<DifftestInstrCommit &>(c).valid = 0;
      if (++committed % 100000 == 0)
        fprintf(stderr, "U280 Linux progress: instr=%lu pc=0x%016lx satp=0x%016lx\n", committed, c.pc, state->csr.satp);
    }
  }
}

int fpga_get_result(uint8_t step) {
  trace_console(step);
  // Compare DUT and REF
  int trapCode = difftest_nstep(step, enable_difftest);
  if (trapCode != STATE_RUNNING) {
    if (trapCode == STATE_GOODTRAP)
      return FPGA_GOODTRAP;
    else
      return FPGA_FAIL;
  }
  // Max Instr Limit Check
  if (max_instrs != 0) {
    for (int i = 0; i < NUM_CORES; i++) {
      auto trap = difftest[i]->get_trap_event();
      if (trap->instrCnt >= max_instrs) {
        return FPGA_EXCEED;
      }
    }
  }
  // Warmup Check
  if (warmup_instr != 0) {
    bool finish = false;
    for (int i = 0; i < NUM_CORES; i++) {
      auto trap = difftest[i]->get_trap_event();
      if (trap->instrCnt >= warmup_instr) {
        warmup_instr = -1; // maxium of uint64_t
        finish = true;
        break;
      }
    }
    if (finish) {
      // Record Instr/Cycle for soft warmup
      for (int i = 0; i < NUM_CORES; i++) {
        difftest[i]->warmup_record();
      }
    }
  }
  return FPGA_RUN;
}

extern "C" void fpga_nstep(uint8_t step) {
  if (fpga_result != FPGA_RUN)
    return;
  int ret = fpga_get_result(step);
  if (ret != FPGA_RUN) {
    fpga_display_result(ret);
    fpga_result = ret;
    xdma_device->stop();
  }
}

void args_parsing(int argc, char *argv[]) {
  int opt;
  int option_index = 0;
  static struct option long_options[] = {{"diff", required_argument, 0, 0},
                                         {"max-instrs", required_argument, 0, 0},
                                         {"warmup-instr", required_argument, 0, 0},
                                         {"flash", required_argument, 0, 0},
                                         {0, 0, 0, 0}};

  while ((opt = getopt_long(argc, argv, "i:", long_options, &option_index)) != -1) {
    switch (opt) {
      case 0:
        if (strcmp(long_options[option_index].name, "diff") == 0) {
          set_diff_ref_so(optarg);
        } else if (strcmp(long_options[option_index].name, "max-instrs") == 0) {
          max_instrs = std::stoul(optarg, nullptr, 10);
        } else if (strcmp(long_options[option_index].name, "warmup-instr") == 0) {
          warmup_instr = std::stoul(optarg, nullptr, 10);
        } else if (strcmp(long_options[option_index].name, "flash") == 0) {
          flash_bin_file = (char *)malloc(256);
          strcpy(flash_bin_file, optarg);
        }
        break;
      case 'i': strncpy(work_load, optarg, sizeof(work_load) - 1); break;
      default:
        std::cerr
            << "Usage: " << argv[0]
            << " [--diff <path>] [-i <workload>] [--max-instrs <num>] [--warmup-instr <num>] [--flash <flash_img>]"
            << std::endl;
        exit(EXIT_FAILURE);
    }
  }
}
