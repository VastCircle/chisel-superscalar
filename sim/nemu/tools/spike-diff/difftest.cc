/***************************************************************************************
* Copyright (c) 2014-2022 Zihao Yu, Nanjing University
*
* NEMU is licensed under Mulan PSL v2.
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

#include "mmu.h"
#include "sim.h"
#include "../../include/common.h"
#include <difftest-def.h>

#define NR_GPR MUXDEF(CONFIG_RVE, 16, 32)

static std::vector<std::pair<reg_t, abstract_device_t*>> difftest_plugin_devices;
static std::vector<std::string> difftest_htif_args;
static std::vector<std::pair<reg_t, mem_t*>> difftest_mem(
    1, std::make_pair(reg_t(DRAM_BASE), new mem_t(CONFIG_MSIZE)));
static debug_module_config_t difftest_dm_config = {
  .progbufsize = 2,
  .max_sba_data_width = 0,
  .require_authentication = false,
  .abstract_rti = 0,
  .support_hasel = true,
  .support_abstract_csr_access = true,
  .support_abstract_fpr_access = true,
  .support_haltgroups = true,
  .support_impebreak = true
};

struct diff_context_t {
  word_t gpr[MUXDEF(CONFIG_RVE, 16, 32)];
  word_t pc;
  word_t priv;
  word_t mstatus;
  word_t mtvec;
  word_t mepc;
  word_t mcause;
  word_t satp;
  word_t mie;
  word_t mip;
  word_t mscratch;
  word_t misa;
  word_t mideleg;
  word_t pmpaddr8;
  word_t pmpaddr7;
  word_t sip;
  word_t sie;
  word_t sscratch;
  word_t stvec;
  word_t sepc;     // S态异常PC
  word_t scause;   // S态异常原因
  word_t stval;    // S态陷阱值
  word_t time;
  word_t instret;
  word_t cycle;
  word_t medeleg;
  word_t mtval;
  word_t mhpmcounter3;
  word_t pmpcfg4;
  word_t pmpcfg3;
  word_t pmpcfg2;
  word_t pmpcfg1;
  word_t pmpaddr16;
  word_t pmpaddr6;
  word_t pmpaddr5;
  word_t pmpaddr4;
  word_t pmpaddr3;
  word_t pmpaddr2;
  word_t pmpaddr1;
  word_t pmpaddr0;
  word_t pmpcfg0;
  word_t mhartid;
  word_t mstatush;
};


static sim_t* s = NULL;
static processor_t *p = NULL;
static state_t *state = NULL;

void sim_t::diff_init(int port) {
  p = get_core("0");
  state = p->get_state();
}

void sim_t::diff_step(uint64_t n) {
  step(n);
}

void sim_t::diff_get_regs(void* diff_context) {
  struct diff_context_t* ctx = (struct diff_context_t*)diff_context;
  for (int i = 0; i < NR_GPR; i++) {
    ctx->gpr[i] = state->XPR[i];
  }
  ctx->pc = state->pc;
  ctx->mstatus = state->csrmap[CSR_MSTATUS]->read();
  ctx->mtvec = state->csrmap[CSR_MTVEC]->read();
  ctx->mepc = state->csrmap[CSR_MEPC]->read();
  ctx->mcause = state->csrmap[CSR_MCAUSE]->read();
  ctx->satp = state->csrmap[CSR_SATP]->read();
  ctx->mie = state->csrmap[CSR_MIE]->read();
  ctx->mip = state->csrmap[CSR_MIP]->read();
  ctx->mscratch = state->csrmap[CSR_MSCRATCH]->read();
  ctx->misa = state->csrmap[CSR_MISA]->read();
  ctx->mstatush = state->csrmap[CSR_MSTATUSH]->read();
  ctx->mhartid = state->csrmap[CSR_MHARTID]->read();
  ctx->pmpcfg0 = state->csrmap[CSR_PMPCFG0]->read();
  ctx->pmpaddr0 = state->csrmap[CSR_PMPADDR0]->read();
  ctx->pmpaddr1 = state->csrmap[CSR_PMPADDR1]->read();
  ctx->pmpaddr2 = state->csrmap[CSR_PMPADDR2]->read();
  ctx->pmpaddr3 = state->csrmap[CSR_PMPADDR3]->read();
  ctx->pmpaddr4 = state->csrmap[CSR_PMPADDR4]->read();
  ctx->pmpaddr5 = state->csrmap[CSR_PMPADDR5]->read();
  ctx->pmpaddr6 = state->csrmap[CSR_PMPADDR6]->read();
  ctx->pmpaddr16 = state->csrmap[CSR_PMPADDR16]->read();
  ctx->pmpcfg1 = state->csrmap[CSR_PMPCFG1]->read();
  ctx->pmpcfg2 = state->csrmap[CSR_PMPCFG2]->read();
  ctx->pmpcfg3 = state->csrmap[CSR_PMPCFG3]->read();
  ctx->pmpcfg4 = state->csrmap[CSR_PMPCFG4]->read();
  ctx->mhpmcounter3 = state->csrmap[CSR_MHPMCOUNTER3]->read();
  ctx->mtval = state->csrmap[CSR_MTVAL]->read();
  ctx->medeleg = state->csrmap[CSR_MEDELEG]->read();
  ctx->cycle = state->csrmap[CSR_CYCLE]->read();
  ctx->instret = state->csrmap[CSR_INSTRET]->read();
  ctx->time = state->csrmap[CSR_TIME]->read();
  ctx->stvec = state->csrmap[CSR_STVEC]->read();
  ctx->sscratch = state->csrmap[CSR_SSCRATCH]->read();
  ctx->sie = state->csrmap[CSR_SIE]->read();
  ctx->sip = state->csrmap[CSR_SIP]->read();
  ctx->sepc = state->csrmap[CSR_SEPC]->read();
  ctx->scause = state->csrmap[CSR_SCAUSE]->read();
  ctx->stval = state->csrmap[CSR_STVAL]->read();
  ctx->pmpaddr7 = state->csrmap[CSR_PMPADDR7]->read();
  ctx->pmpaddr8 = state->csrmap[CSR_PMPADDR8]->read();
  ctx->mideleg = state->csrmap[CSR_MIDELEG]->read();
  ctx->priv = state->prv;
}

void sim_t::diff_set_regs(void* diff_context) {
  struct diff_context_t* ctx = (struct diff_context_t*)diff_context;
  for (int i = 0; i < NR_GPR; i++) {
    state->XPR.write(i, (sword_t)ctx->gpr[i]);
  }
  state->pc = ctx->pc;
  state->csrmap[CSR_MSTATUS]->write(ctx->mstatus);
  state->csrmap[CSR_MTVEC]->write(ctx->mtvec);
  state->csrmap[CSR_MEPC]->write(ctx->mepc);
  state->csrmap[CSR_MCAUSE]->write(ctx->mcause);
  state->csrmap[CSR_SATP]->write(ctx->satp);
  state->csrmap[CSR_MIE]->write(ctx->mie);
  state->csrmap[CSR_MIP]->write(ctx->mip);
  state->csrmap[CSR_MSCRATCH]->write(ctx->mscratch);
  state->csrmap[CSR_MSTATUSH]->write(ctx->mstatush);
  state->csrmap[CSR_MHARTID]->write(ctx->mhartid);
  state->csrmap[CSR_PMPCFG0]->write(ctx->pmpcfg0);
  state->csrmap[CSR_PMPADDR0]->write(ctx->pmpaddr0);
  state->csrmap[CSR_PMPADDR1]->write(ctx->pmpaddr1);
  state->csrmap[CSR_PMPADDR2]->write(ctx->pmpaddr2);
  state->csrmap[CSR_PMPADDR3]->write(ctx->pmpaddr3);
  state->csrmap[CSR_PMPADDR4]->write(ctx->pmpaddr4);
  state->csrmap[CSR_PMPADDR5]->write(ctx->pmpaddr5);
  state->csrmap[CSR_PMPADDR6]->write(ctx->pmpaddr6);
  state->csrmap[CSR_PMPADDR16]->write(ctx->pmpaddr16);
  state->csrmap[CSR_PMPCFG1]->write(ctx->pmpcfg1);
  state->csrmap[CSR_PMPCFG2]->write(ctx->pmpcfg2);
  state->csrmap[CSR_PMPCFG3]->write(ctx->pmpcfg3);
  state->csrmap[CSR_PMPCFG4]->write(ctx->pmpcfg4);
  state->csrmap[CSR_MHPMCOUNTER3]->write(ctx->mhpmcounter3);
  state->csrmap[CSR_MTVAL]->write(ctx->mtval);
  state->csrmap[CSR_MEDELEG]->write(ctx->medeleg);
  state->csrmap[CSR_CYCLE]->write(ctx->cycle);
  state->csrmap[CSR_INSTRET]->write(ctx->instret);
  state->csrmap[CSR_TIME]->write(ctx->time);
  state->csrmap[CSR_STVEC]->write(ctx->stvec);
  state->csrmap[CSR_SSCRATCH]->write(ctx->sscratch);
  state->csrmap[CSR_SIE]->write(ctx->sie);
  state->csrmap[CSR_SIP]->write(ctx->sip);
  state->csrmap[CSR_SEPC]->write(ctx->sepc);
  state->csrmap[CSR_SCAUSE]->write(ctx->scause);
  state->csrmap[CSR_STVAL]->write(ctx->stval);
  state->csrmap[CSR_PMPADDR7]->write(ctx->pmpaddr7);
  state->csrmap[CSR_PMPADDR8]->write(ctx->pmpaddr8);
  state->csrmap[CSR_MIDELEG]->write(ctx->mideleg);
  state->prv = (reg_t) ctx->priv;
}

void sim_t::diff_add_step() {
  current_step ++;
}


void sim_t::diff_memcpy(reg_t dest, void* src, size_t n) {
  mmu_t* mmu = p->get_mmu();
  for (size_t i = 0; i < n; i++) {
    mmu->store<uint8_t>(dest+i, *((uint8_t*)src+i));
  }
}

extern "C" {

extern bool difftest_dut_csr_notexist;

__EXPORT void difftest_set_csr_notexist() {
  difftest_dut_csr_notexist = true;
}

__EXPORT void difftest_step_add() {
  s->diff_add_step();
}


__EXPORT void difftest_memcpy(paddr_t addr, void *buf, size_t n, bool direction) {
  if (direction == DIFFTEST_TO_REF) {
    s->diff_memcpy(addr, buf, n);
  } else {
    assert(0);
  }
}

__EXPORT void difftest_regcpy(void* dut, bool direction) {
  if (direction == DIFFTEST_TO_REF) {
    s->diff_set_regs(dut);
  } else {
    s->diff_get_regs(dut);
  }
}

__EXPORT void difftest_exec(uint64_t n) {
  s->diff_step(n);
}

__EXPORT void difftest_init(int port) {
  difftest_htif_args.push_back("");
  // 使用环境变量或默认ISA字符串，匹配OpenSBI配置
  const char *env_isa = getenv("DIFFTEST_ISA");
  const char *isa = env_isa ? env_isa : "RV" MUXDEF(CONFIG_RV64, "64", "32") MUXDEF(CONFIG_RVE, "E", "I") "MA_Zicsr_Zifencei_Zicntr";
  cfg_t cfg(/*default_initrd_bounds=*/std::make_pair((reg_t)0, (reg_t)0),
            /*default_bootargs=*/nullptr,
            /*default_isa=*/isa,
            /*default_priv=*/DEFAULT_PRIV,
            /*default_varch=*/DEFAULT_VARCH,
            /*default_misaligned=*/false,
            /*default_endianness*/endianness_little,
            /*default_pmpregions=*/64,
            /*default_mem_layout=*/std::vector<mem_cfg_t>(),
            /*default_hartids=*/std::vector<size_t>(1),
            /*default_real_time_clint=*/false,
            /*default_trigger_count=*/0);
  s = new sim_t(&cfg, false,
      difftest_mem, difftest_plugin_devices, difftest_htif_args,
      difftest_dm_config, nullptr, false, NULL,
      false,
      NULL,
      true);
  s->diff_init(port);
}

__EXPORT void difftest_init_with_isa(int port, const char* isa_string) {
  difftest_htif_args.push_back("");
  const char *isa = isa_string ? isa_string : "RV" MUXDEF(CONFIG_RV64, "64", "32") MUXDEF(CONFIG_RVE, "E", "I") "MA";
  cfg_t cfg(/*default_initrd_bounds=*/std::make_pair((reg_t)0, (reg_t)0),
            /*default_bootargs=*/nullptr,
            /*default_isa=*/isa,
            /*default_priv=*/DEFAULT_PRIV,
            /*default_varch=*/DEFAULT_VARCH,
            /*default_misaligned=*/false,
            /*default_endianness*/endianness_little,
            /*default_pmpregions=*/16,
            /*default_mem_layout=*/std::vector<mem_cfg_t>(),
            /*default_hartids=*/std::vector<size_t>(1),
            /*default_real_time_clint=*/false,
            /*default_trigger_count=*/4);
  s = new sim_t(&cfg, false,
      difftest_mem, difftest_plugin_devices, difftest_htif_args,
      difftest_dm_config, nullptr, false, NULL,
      false,
      NULL,
      true);
  s->diff_init(port);
}

__EXPORT void difftest_raise_intr(uint64_t NO) {
  trap_t t(NO);
  p->take_trap_public(t, state->pc);
}

}
