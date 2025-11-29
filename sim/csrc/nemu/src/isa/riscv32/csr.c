#include <isa.h>
#include "local-include/csr.h"

const char *csrs[] = {
  "mstatus","mtvec","mepc","mcause","mvendorid","marchid","mimpid","mhartid","satp"
};
typedef struct {
  uint16_t addr;
  word_t default_read_value;  // 读取时返回的默认值
  bool throw_exception;       // 是否抛出异常
  const char* name;           // CSR名称（调试用）
} unsupported_csr_t;

static const unsupported_csr_t unsupported_csrs[] = {
  // 地址     默认读值  抛异常  名称
  { 0xda0,   0,       true,   "scountovf" },      // 需要Sscofpmf扩展
  { 0xfb0,   0,       true,   "mtopi" },          // Spike未实现
  { 0x14d,   2,       true,   "stimecmp" },       // 需要Sstc扩展
  { 0x30c,   2,       true,   "mstateen0" },    // 未知CSR
  { 0x10c,   2,       true,   "sstateen0" },    // 未知CSR
  { 0x321,   2,       true,   "sstateen0" },    // 未知CSR
// paddr pmpcfg
  { 0x3b9,   2,       true,   "sstateen0" },    // 未知CSR
  { 0x3ba,   2,       true,   "sstateen0" },    // 未知CSR
  { 0x3bb,   2,       true,   "sstateen0" },    // 未知CSR
  { 0x3bc,   2,       true,   "sstateen0" },    // 未知CSR
  { 0x3bd,   2,       true,   "sstateen0" },    // 未知CSR
  { 0x3be,   2,       true,   "sstateen0" },    // 未知CSR
  { 0x3bf,   2,       true,   "sstateen0" },    // 未知CSR
  { 0x3c1,   2,       true,   "sstateen0" },    // 未知CSR
  { 0x3c2,   2,       true,   "sstateen0" },    // 未知CSR
  { 0x3c3,   2,       true,   "sstateen0" },    // 未知CSR
  { 0x3c4,   2,       true,   "sstateen0" },    // 未知CSR
  { 0x3c5,   2,       true,   "sstateen0" },    // 未知CSR
  { 0x3c6,   2,       true,   "sstateen0" },    // 未知CSR
  { 0x3c7,   2,       true,   "sstateen0" },    // 未知CSR
  { 0x3c8,   2,       true,   "sstateen0" },    // 未知CSR
  { 0x3c9,   2,       true,   "sstateen0" },    // 未知CSR
  { 0x3ca,   2,       true,   "sstateen0" },    // 未知CSR
  { 0x3cb,   2,       true,   "sstateen0" },    // 未知CSR
  { 0x3cd,   2,       true,   "sstateen0" },    // 未知CSR
  { 0x3ce,   2,       true,   "sstateen0" },    // 未知CSR
  { 0x3cf,   2,       true,   "sstateen0" },    // 未知CSR
  { 0x3d0,   2,       true,   "sstateen0" },    // 未知CSR
  { 0x3d1,   2,       true,   "sstateen0" },    // 未知CSR
  { 0x3d2,   2,       true,   "sstateen0" },    // 未知CSR
  { 0x3d3,   2,       true,   "sstateen0" },    // 未知CSR
  { 0x3d4,   2,       true,   "sstateen0" },    // 未知CSR
  { 0x3d5,   2,       true,   "sstateen0" },    // 未知CSR
  { 0x3d6,   2,       true,   "sstateen0" },    // 未知CSR
  { 0x3d7,   2,       true,   "sstateen0" },    // 未知CSR
  { 0x3d8,   2,       true,   "sstateen0" },    // 未知CSR
  { 0x3d9,   2,       true,   "sstateen0" },    // 未知CSR
  { 0x3da,   2,       true,   "sstateen0" },    // 未知CSR
  { 0x3db,   2,       true,   "sstateen0" },    // 未知CSR
  { 0x3dc,   2,       true,   "sstateen0" },    // 未知CSR
  { 0x3dd,   2,       true,   "sstateen0" },    // 未知CSR
  { 0x3de,   2,       true,   "sstateen0" },    // 未知CSR
  { 0x3df,   2,       true,   "sstateen0" },    // 未知CSR
  { 0x3e0,   2,       true,   "sstateen0" },    // 未知CSR
  { 0x3e1,   2,       true,   "sstateen0" },    // 未知CSR
  { 0x3e2,   2,       true,   "sstateen0" },    // 未知CSR
  { 0x3e3,   2,       true,   "sstateen0" },    // 未知CSR
  { 0x3e4,   2,       true,   "sstateen0" },    // 未知CSR
  { 0x3e5,   2,       true,   "sstateen0" },    // 未知CSR
  { 0x3e6,   2,       true,   "sstateen0" },    // 未知CSR
  { 0x3e7,   2,       true,   "sstateen0" },    // 未知CSR
  { 0x3e8,   2,       true,   "sstateen0" },    // 未知CSR
  { 0x3e9,   2,       true,   "sstateen0" },    // 未知CSR
  { 0x3ea,   2,       true,   "sstateen0" },    // 未知CSR
  { 0x3eb,   2,       true,   "sstateen0" },    // 未知CSR
  { 0x3ec,   2,       true,   "sstateen0" },    // 未知CSR
  { 0x3ed,   2,       true,   "sstateen0" },    // 未知CSR
  { 0x3ee,   2,       true,   "sstateen0" },    // 未知CSR
  { 0x3ef,   2,       true,   "sstateen0" },    // 未知CSR

//   { 0x306,   2,       true,   "mcouteren" },    // 这个不能关和time相关关
  { 0x320,   2,       true,   "mcountinhibit" },    // 未知CSR
  { 0x30a,   2,       true,   "menvcfg" },    // 未知CSR

  { 0x7a0,   2,       true,   "tselect" },    // 未知CSR
//   { 0x106,   2,       true,   "scounteren" },    // 未知CSR
  { 0x31a,   2,       true,   "menvcfgh" },    // 未知CSR



  { 0x7a4,   0,       true,   "tselect" },    // 未知CSR
  // 可以继续添加其他不支持的CSR
  { 0x000,   0,       false,  NULL }              // 结束标记
};

// 检查CSR是否在不支持列表中
static const unsupported_csr_t* find_unsupported_csr(uint16_t addr) {
  for (int i = 0; unsupported_csrs[i].name != NULL; i++) {
    if (unsupported_csrs[i].addr == addr) {
      return &unsupported_csrs[i];
    }
  }
  return NULL;
}


extern void (*ref_difftest_dut_csr_notexist)();

word_t csr_read(uint16_t addr) {
  // 快路径：直接访问重要的CSR
  switch (addr) {
    case CSR_MSTATUS:     return cpu.mstatus;
    case CSR_MTVEC:       return cpu.mtvec;
    case CSR_MEPC:        return cpu.mepc;
    case CSR_MCAUSE:      return cpu.mcause;
    case CSR_SATP:        return cpu.satp;
    case CSR_MIE:         return cpu.mie;
    case CSR_MIP:         return cpu.mip;
    case CSR_MSCRATCH:    return cpu.mscratch;
    case CSR_MISA:        return cpu.misa;
    case CSR_MIDELEG:	return cpu.mideleg;
    case CSR_PMPADDR8:	return cpu.pmpaddr8;
    case CSR_PMPADDR7:	return cpu.pmpaddr7;
    case CSR_SIP:	return cpu.mip & SIP_MASK;
    case CSR_SIE:	return cpu.mie & SIE_MASK;
    case CSR_SSCRATCH:	return cpu.sscratch;
    case CSR_STVEC:	return cpu.stvec;
    case CSR_SSTATUS:     return cpu.mstatus & 0x800de762;  // SSTATUS是MSTATUS的子集
    case CSR_SEPC:        return cpu.sepc;
    case CSR_SCAUSE:      return cpu.scause;
    case CSR_STVAL:       return cpu.stval;
    case CSR_TIME:    return cpu.time;
    case CSR_INSTRET:	return cpu.instret - 1;
    case CSR_CYCLE:	return cpu.cycle - 1;
    case CSR_MEDELEG:	    return cpu.medeleg;
    case CSR_MTVAL:       return cpu.mtval;
    case CSR_MHPMCOUNTER3: return cpu.mhpmcounter3;
    case CSR_PMPCFG4:     return cpu.pmpcfg4;
    case CSR_PMPCFG3:     return cpu.pmpcfg3;
    case CSR_PMPCFG2:     return cpu.pmpcfg2;
    case CSR_PMPCFG1:     return cpu.pmpcfg1;
    case CSR_PMPADDR16:   return cpu.pmpaddr16;
    case CSR_PMPADDR6:    return cpu.pmpaddr6;
    case CSR_PMPADDR5:    return cpu.pmpaddr5;
    case CSR_PMPADDR4:    return cpu.pmpaddr4;
    case CSR_PMPADDR3:    return cpu.pmpaddr3;
    case CSR_PMPADDR2:    return cpu.pmpaddr2;
    case CSR_PMPADDR1:    return cpu.pmpaddr1;
    case CSR_PMPADDR0:    return cpu.pmpaddr0;
    case CSR_PMPCFG0:     return cpu.pmpcfg0;
    case CSR_MHARTID:     return cpu.mhartid;
    case CSR_MSTATUSH:    return cpu.mstatush;
  }

  // 检查是否是不支持的CSR
  const unsupported_csr_t* unsupported = find_unsupported_csr(addr);
  if (unsupported) {
    if (unsupported->throw_exception) {
#ifdef CONFIG_DIFFTEST
      ref_difftest_dut_csr_notexist();  
#endif
      extern jmp_buf env;
      longjmp(env, EXC_ILLEGAL_INSTRUCTION);
      // cpu.NO = cpu.NO < EXC_ILLEGAL_INSTRUCTION ? cpu.NO : EXC_ILLEGAL_INSTRUCTION;
    }
    Log("Access unsupported CSR %s (0x%x), returning 0x%x", 
        unsupported->name, addr, unsupported->default_read_value);
    return unsupported->default_read_value;
  }

  // 慢路径：查找额外CSR
  for (int i = 0; i < cpu.csr_extra_count; i++) {
    if (cpu.csr_extra[i].addr == addr) {
      if (addr == 0xb03) {
        printf("pc:%x read csr 0xb03 value %x\n", cpu.pc, cpu.csr_extra[i].value);
      }
      return cpu.csr_extra[i].value;
    }
  }
  
  // 完全未知的CSR，返回0
  return 0;
}

void csr_write(uint16_t addr, word_t value) {
  // 快路径：直接访问重要的CSR
  switch (addr) {
    case CSR_MSTATUS:   {
      word_t new_mstatus = value ;
      if (new_mstatus & MSTATUS_FS_MASK || 
          new_mstatus & MSTATUS_XS_MASK) {
        // 如果设置了FS或XS位，清除SD位
        new_mstatus |= MSTATUS_SD;
      } else {
        // 否则，设置SD位
        new_mstatus &= ~MSTATUS_SD;
      }
      cpu.mstatus = new_mstatus; return;
    }
    case CSR_MTVEC:       cpu.mtvec = value; return;
    case CSR_MEPC:        cpu.mepc = value; return;
    case CSR_MCAUSE:      cpu.mcause = value; return;
    case CSR_MIE:     {
       // printf("old mie: %x\n", cpu.mie);
       cpu.mie = value & MIE_WRITABLE_MASK ;  // 只保留MIE中可写的位
       // printf("new mie: %x\n", cpu.mie);
       cpu.sie = cpu.mie & SIE_MASK; // 更新SIE寄存器
       return ;
    }    
    case CSR_MIP:  {
       // 1. 获取旧的 mip 值，作为更新的基础
       word_t old_mip = cpu.mip;
       
       // 2. 计算新的 mip 值：
       //    - 保留 old_mip 中所有只读位 (old_mip & ~MIP_WRITABLE_MASK)
       //    - 从写入值 value 中，只取出可写的部分 (value & MIP_WRITABLE_MASK)
       //    - 将两者合并
       word_t new_mip = (old_mip & ~SIP_MASK) | (value & SIP_MASK);

       // 3. 更新物理 mip 寄存器
       cpu.mip = new_mip;
       
       // 4. 根据 mip 的最终新值，正确地更新 sip 影子寄存器
       cpu.sip = cpu.mip & cpu.mideleg;
       return;
    }
    case CSR_MSCRATCH:    cpu.mscratch = value; return;
    case CSR_MISA:        cpu.misa = value; return;
    case CSR_MIDELEG:	cpu.mideleg = value; return;
    case CSR_PMPADDR8:	cpu.pmpaddr8 = value; return;
    case CSR_PMPADDR7:	cpu.pmpaddr7 = value; return;
    case CSR_SIP:	{
       word_t old_mip = cpu.mip ;
       word_t new_mip = old_mip & ~cpu.mideleg;
       new_mip |= value & cpu.mideleg;
       cpu.mip = new_mip;
       cpu.sip = new_mip & cpu.mideleg; // 更新SIP寄存器
       return;
    } 
    case CSR_SIE: {       // SIE写操作只能修改MIE中S态可写的位
      word_t old_mie = cpu.mie;
      word_t new_mie = old_mie & ~SIE_MASK;  // 清除S态可写的位
      new_mie |= value & SIE_MASK;           // 设置新的S态位
      cpu.mie = new_mie;
      cpu.sie = cpu.mie & SIE_MASK; // 更新SIE寄存器
      return;
    }
    case CSR_SSCRATCH:	cpu.sscratch = value; return;
    case CSR_STVEC:	cpu.stvec = value; return;
    case CSR_SEPC:   cpu.sepc = value; return;
    case CSR_SCAUSE:      cpu.scause = value; return;
    case CSR_STVAL:       cpu.stval = value; return;
    case CSR_SATP:	cpu.satp = value; return;
    case CSR_TIME:	cpu.time = value; return;
    case CSR_INSTRET:	cpu.instret = value; return;
    case CSR_CYCLE:	cpu.cycle = value; return;
    case CSR_SSTATUS:      // SSTATUS是MSTATUS的子集
    {
      // 写入SSTATUS时，只更新MSTATUS中S态可写的位域
      word_t current_mstatus = cpu.mstatus;
      word_t new_mstatus = current_mstatus;
      
      // 清除S态可写的位域
      new_mstatus &= ~(MSTATUS_SIE | MSTATUS_SPIE | MSTATUS_SPP | 
                       MSTATUS_FS_MASK | MSTATUS_XS_MASK | 
                       MSTATUS_SUM | MSTATUS_MXR);
      
      // 设置新的S态位域值
      new_mstatus |= (value & (MSTATUS_SIE | MSTATUS_SPIE | MSTATUS_SPP | 
                               MSTATUS_FS_MASK | MSTATUS_XS_MASK | 
                               MSTATUS_SUM | MSTATUS_MXR));
      
      // 更新SD位
      if (new_mstatus & MSTATUS_FS_MASK || 
          new_mstatus & MSTATUS_XS_MASK) {
        new_mstatus |= MSTATUS_SD;
      } else {
        new_mstatus &= ~MSTATUS_SD;
      }
      
      cpu.mstatus = new_mstatus;
      return;
    }
    case CSR_MEDELEG:{
      cpu.medeleg = MEDELEG_MASK &  value ;
    }	 return;
    case CSR_MTVAL:       cpu.mtval = value; return;
    case CSR_MHPMCOUNTER3: cpu.mhpmcounter3 = 0; return; // 为了和spike匹配
    case CSR_PMPCFG4:     cpu.pmpcfg4 = value; return;
    case CSR_PMPCFG3:     cpu.pmpcfg3 = value; return;
    case CSR_PMPCFG2:     cpu.pmpcfg2 = value; return;
    case CSR_PMPCFG1:     cpu.pmpcfg1 = value; return;
    case CSR_PMPADDR16:   cpu.pmpaddr16 = value; return;
    case CSR_PMPADDR6:    cpu.pmpaddr6 = value; return;
    case CSR_PMPADDR5:    cpu.pmpaddr5 = value; return;
    case CSR_PMPADDR4:    cpu.pmpaddr4 = value; return;
    case CSR_PMPADDR3:    cpu.pmpaddr3 = value; return;
    case CSR_PMPADDR2:    cpu.pmpaddr2 = value; return;
    case CSR_PMPADDR1:    cpu.pmpaddr1 = value; return;
    case CSR_PMPADDR0:    cpu.pmpaddr0 = value; return;
    case CSR_PMPCFG0:     cpu.pmpcfg0 = value; return;
    case CSR_MHARTID:     cpu.mhartid = value; return;
    case CSR_MSTATUSH:    cpu.mstatush = value; return;
  }

  // spike里没有使用mhpmcounter范围
  if (addr >= 0xb03 && addr <= 0xb1f) {
    return;
  }

  // 检查是否是不支持的CSR
  const unsupported_csr_t* unsupported = find_unsupported_csr(addr);
  if (unsupported) {
    if (unsupported->throw_exception) {

#ifdef CONFIG_DIFFTEST
      ref_difftest_dut_csr_notexist();
#endif
      extern jmp_buf env;
      longjmp(env, EXC_ILLEGAL_INSTRUCTION);
    }
    Log("Write to unsupported CSR %s (0x%x) with value 0x%x", 
        unsupported->name, addr, value);
    return;
  }

  // 慢路径：查找或添加额外CSR
  for (int i = 0; i < cpu.csr_extra_count; i++) {
    if (cpu.csr_extra[i].addr == addr) {
      if (addr == 0xb03) {
        printf("pc:%x write csr 0xb03 value %x\n", cpu.pc, value);
      }
      cpu.csr_extra[i].value = value;
      return;
    }
  }
  
  // 如果没找到且有空间，添加新的CSR
  if (cpu.csr_extra_count < 200) {
    Log("pc %x add new csr 0x%x = 0x%x", cpu.pc, addr, value);
    cpu.csr_extra[cpu.csr_extra_count].addr = addr;
    cpu.csr_extra[cpu.csr_extra_count].value = value;
    cpu.csr_extra_count++;
  }
}

void csr_init() {
  // 初始化CSR计数器
  cpu.csr_extra_count = 0;
  
  // 直接初始化重要的CSR
  cpu.mstatus = 0x1800;      // MPP=3, MIE=0
  cpu.mtvec = 0x0;           // 直接模式
  cpu.mepc = 0x0;            // 异常PC
  cpu.mcause = 0x0;          // 异常原因
  cpu.satp = 0x0;            // 页表
  cpu.mie = 0x0;             // 中断使能
  cpu.mip = 0x80;             // 中断等待
  cpu.mscratch = 0x0;        // 机器模式临时寄存器
  cpu.misa = 0x40141101;
  cpu.medeleg = 0x0;		// MEDELEG
  cpu.mtval = 0x0;		// MTVAL
  cpu.mhpmcounter3 = 0x0;		// MHPMCOUNTER3
  cpu.pmpcfg4 = 0x0;		// PMPCFG4
  cpu.pmpcfg3 = 0x0;		// PMPCFG3
  cpu.pmpcfg2 = 0x0;		// PMPCFG2
  cpu.pmpcfg1 = 0x0;		// PMPCFG1
  cpu.pmpaddr16 = 0x0;		// PMPADDR16
  // cpu.misa = 0x0;
  cpu.pmpaddr8 = 0x0;		// PMPADDR6
  cpu.pmpaddr7 = 0x0;		// PMPADDR6
  cpu.pmpaddr6 = 0x0;		// PMPADDR6
  cpu.pmpaddr5 = 0x0;		// PMPADDR5
  cpu.pmpaddr4 = 0x0;		// PMPADDR4
  cpu.pmpaddr3 = 0x0;		// PMPADDR3
  cpu.pmpaddr2 = 0x0;		// PMPADDR2
  cpu.pmpaddr1 = 0x0;		// PMPADDR1
  cpu.pmpaddr0 = 0x0;		// PMPADDR0
  cpu.pmpcfg0 = 0x0;		// PMPCFG0
  cpu.mhartid = 0x0;		// MHARTID
  cpu.mstatush = 0x0;		// MSTATUSH
  cpu.instret = 0x0;		// INSTRET
  cpu.cycle = 0x0;		// CYCLE
  cpu.mideleg = 0x0;		// CYCLE
  
  // 其他CSR使用动态数组
  // CSR_INIT(CSR_MVENDORID, 0x79737978);  // "ysyx"
  // CSR_INIT(CSR_MARCHID,   0x23060185);  // 学号
  CSR_INIT(CSR_MVENDORID, 0x0);  // "ysyx"
  CSR_INIT(CSR_MARCHID,   0x5);  // 学号
  CSR_INIT(CSR_MIMPID,    0x0);         // 实现版本
  CSR_INIT(CSR_MHARTID,   0x0);         // 单核
  CSR_INIT(CSR_SSTATUS,   0x0);         // S状态

}


void isa_csr_display_difftest(CPU_state *ref) {

  printf("%s%-14s0x%08x  0x%08x\r\n",
         (cpu.mstatus != ref->mstatus) ? ANSI_FMT("-->", ANSI_FG_RED) : ANSI_FMT("-->", ANSI_FG_GREEN),
         "mstatus", cpu.mstatus, ref->mstatus);
  
  printf("%s%-14s0x%08x  0x%08x\r\n",
         (cpu.mtvec != ref->mtvec) ? ANSI_FMT("-->", ANSI_FG_RED) : ANSI_FMT("-->", ANSI_FG_GREEN),
         "mtvec", cpu.mtvec, ref->mtvec);
  
  printf("%s%-14s0x%08x  0x%08x\r\n",
         (cpu.mepc != ref->mepc) ? ANSI_FMT("-->", ANSI_FG_RED) : ANSI_FMT("-->", ANSI_FG_GREEN),
         "mepc", cpu.mepc, ref->mepc);
  
  printf("%s%-14s0x%08x  0x%08x\r\n",
         (cpu.mcause != ref->mcause) ? ANSI_FMT("-->", ANSI_FG_RED) : ANSI_FMT("-->", ANSI_FG_GREEN),
         "mcause", cpu.mcause, ref->mcause);
  
  printf("%s%-14s0x%08x  0x%08x\r\n",
         (cpu.satp != ref->satp) ? ANSI_FMT("-->", ANSI_FG_RED) : ANSI_FMT("-->", ANSI_FG_GREEN),
         "satp", cpu.satp, ref->satp);
  
  printf("%s%-14s0x%08x  0x%08x\r\n",
         (cpu.mie != ref->mie) ? ANSI_FMT("-->", ANSI_FG_RED) : ANSI_FMT("-->", ANSI_FG_GREEN),
         "mie", cpu.mie, ref->mie);
  
  printf("%s%-14s0x%08x  0x%08x\r\n",
         (cpu.mip != ref->mip) ? ANSI_FMT("-->", ANSI_FG_RED) : ANSI_FMT("-->", ANSI_FG_GREEN),
         "mip", cpu.mip, ref->mip);
  
  printf("%s%-14s0x%08x  0x%08x\r\n",
         (cpu.mscratch != ref->mscratch) ? ANSI_FMT("-->", ANSI_FG_RED) : ANSI_FMT("-->", ANSI_FG_GREEN),
         "mscratch", cpu.mscratch, ref->mscratch);

  printf("%s%-14s0x%08x  0x%08x\r\n",
         (cpu.misa != ref->misa) ? ANSI_FMT("-->", ANSI_FG_RED) : ANSI_FMT("-->", ANSI_FG_GREEN),
         "misa", cpu.misa, ref->misa);
  printf("%s%-14s0x%08x  0x%08x\r\n",
         (cpu.mideleg != ref->mideleg) ? ANSI_FMT("-->", ANSI_FG_RED) : ANSI_FMT("-->", ANSI_FG_GREEN),
         "mideleg", cpu.mideleg, ref->mideleg);
  printf("%s%-14s0x%08x  0x%08x\r\n",
         (cpu.pmpaddr8 != ref->pmpaddr8) ? ANSI_FMT("-->", ANSI_FG_RED) : ANSI_FMT("-->", ANSI_FG_GREEN),
         "pmpaddr8", cpu.pmpaddr8, ref->pmpaddr8);
  printf("%s%-14s0x%08x  0x%08x\r\n",
         (cpu.pmpaddr7 != ref->pmpaddr7) ? ANSI_FMT("-->", ANSI_FG_RED) : ANSI_FMT("-->", ANSI_FG_GREEN),
         "pmpaddr7", cpu.pmpaddr7, ref->pmpaddr7);
  printf("%s%-14s0x%08x  0x%08x\r\n",
         (cpu.sip != ref->sip) ? ANSI_FMT("-->", ANSI_FG_RED) : ANSI_FMT("-->", ANSI_FG_GREEN),
         "sip", cpu.sip, ref->sip);
  printf("%s%-14s0x%08x  0x%08x\r\n",
         (cpu.sie != ref->sie) ? ANSI_FMT("-->", ANSI_FG_RED) : ANSI_FMT("-->", ANSI_FG_GREEN),
         "sie", cpu.sie, ref->sie);
  printf("%s%-14s0x%08x  0x%08x\r\n",
         (cpu.sscratch != ref->sscratch) ? ANSI_FMT("-->", ANSI_FG_RED) : ANSI_FMT("-->", ANSI_FG_GREEN),
         "sscratch", cpu.sscratch, ref->sscratch);
  printf("%s%-14s0x%08x  0x%08x\r\n",
         (cpu.stvec != ref->stvec) ? ANSI_FMT("-->", ANSI_FG_RED) : ANSI_FMT("-->", ANSI_FG_GREEN),
         "stvec", cpu.stvec, ref->stvec);
  printf("%s%-14s0x%08x  0x%08x\r\n",
         (cpu.time != ref->time) ? ANSI_FMT("-->", ANSI_FG_RED) : ANSI_FMT("-->", ANSI_FG_GREEN),
         "time", cpu.time, ref->time);
  printf("%s%-14s0x%08x  0x%08x\r\n",
         (cpu.instret != ref->instret) ? ANSI_FMT("-->", ANSI_FG_RED) : ANSI_FMT("-->", ANSI_FG_GREEN),
         "instret", cpu.instret, ref->instret);
  printf("%s%-14s0x%08x  0x%08x\r\n",
         (cpu.cycle != ref->cycle) ? ANSI_FMT("-->", ANSI_FG_RED) : ANSI_FMT("-->", ANSI_FG_GREEN),
         "cycle", cpu.cycle, ref->cycle);
  printf("%s%-14s0x%08x  0x%08x\r\n",
         (cpu.medeleg != ref->medeleg) ? ANSI_FMT("-->", ANSI_FG_RED) : ANSI_FMT("-->", ANSI_FG_GREEN),
         "medeleg", cpu.medeleg, ref->medeleg);
  printf("%s%-14s0x%08x  0x%08x\r\n",
         (cpu.mtval != ref->mtval) ? ANSI_FMT("-->", ANSI_FG_RED) : ANSI_FMT("-->", ANSI_FG_GREEN),
         "mtval", cpu.mtval, ref->mtval);
  printf("%s%-14s0x%08x  0x%08x\r\n",
         (cpu.mhpmcounter3 != ref->mhpmcounter3) ? ANSI_FMT("-->", ANSI_FG_RED) : ANSI_FMT("-->", ANSI_FG_GREEN),
         "mhpmcounter3", cpu.mhpmcounter3, ref->mhpmcounter3);
  printf("%s%-14s0x%08x  0x%08x\r\n",
         (cpu.pmpcfg4 != ref->pmpcfg4) ? ANSI_FMT("-->", ANSI_FG_RED) : ANSI_FMT("-->", ANSI_FG_GREEN),
         "pmpcfg4", cpu.pmpcfg4, ref->pmpcfg4);
  printf("%s%-14s0x%08x  0x%08x\r\n",
         (cpu.pmpcfg3 != ref->pmpcfg3) ? ANSI_FMT("-->", ANSI_FG_RED) : ANSI_FMT("-->", ANSI_FG_GREEN),
         "pmpcfg3", cpu.pmpcfg3, ref->pmpcfg3);
  printf("%s%-14s0x%08x  0x%08x\r\n",
         (cpu.pmpcfg2 != ref->pmpcfg2) ? ANSI_FMT("-->", ANSI_FG_RED) : ANSI_FMT("-->", ANSI_FG_GREEN),
         "pmpcfg2", cpu.pmpcfg2, ref->pmpcfg2);
  printf("%s%-14s0x%08x  0x%08x\r\n",
         (cpu.pmpcfg1 != ref->pmpcfg1) ? ANSI_FMT("-->", ANSI_FG_RED) : ANSI_FMT("-->", ANSI_FG_GREEN),
         "pmpcfg1", cpu.pmpcfg1, ref->pmpcfg1);
  printf("%s%-14s0x%08x  0x%08x\r\n",
         (cpu.pmpaddr16 != ref->pmpaddr16) ? ANSI_FMT("-->", ANSI_FG_RED) : ANSI_FMT("-->", ANSI_FG_GREEN),
         "pmpaddr16", cpu.pmpaddr16, ref->pmpaddr16);
  printf("%s%-14s0x%08x  0x%08x\r\n",
         (cpu.pmpaddr6 != ref->pmpaddr6) ? ANSI_FMT("-->", ANSI_FG_RED) : ANSI_FMT("-->", ANSI_FG_GREEN),
         "pmpaddr6", cpu.pmpaddr6, ref->pmpaddr6);
  printf("%s%-14s0x%08x  0x%08x\r\n",
         (cpu.pmpaddr6 != ref->pmpaddr6) ? ANSI_FMT("-->", ANSI_FG_RED) : ANSI_FMT("-->", ANSI_FG_GREEN),
         "pmpaddr6", cpu.pmpaddr6, ref->pmpaddr6);
  printf("%s%-14s0x%08x  0x%08x\r\n",
         (cpu.pmpaddr5 != ref->pmpaddr5) ? ANSI_FMT("-->", ANSI_FG_RED) : ANSI_FMT("-->", ANSI_FG_GREEN),
         "pmpaddr5", cpu.pmpaddr5, ref->pmpaddr5);
  printf("%s%-14s0x%08x  0x%08x\r\n",
         (cpu.pmpaddr4 != ref->pmpaddr4) ? ANSI_FMT("-->", ANSI_FG_RED) : ANSI_FMT("-->", ANSI_FG_GREEN),
         "pmpaddr4", cpu.pmpaddr4, ref->pmpaddr4);
  printf("%s%-14s0x%08x  0x%08x\r\n",
         (cpu.pmpaddr3 != ref->pmpaddr3) ? ANSI_FMT("-->", ANSI_FG_RED) : ANSI_FMT("-->", ANSI_FG_GREEN),
         "pmpaddr3", cpu.pmpaddr3, ref->pmpaddr3);
  printf("%s%-14s0x%08x  0x%08x\r\n",
         (cpu.pmpaddr2 != ref->pmpaddr2) ? ANSI_FMT("-->", ANSI_FG_RED) : ANSI_FMT("-->", ANSI_FG_GREEN),
         "pmpaddr2", cpu.pmpaddr2, ref->pmpaddr2);
  printf("%s%-14s0x%08x  0x%08x\r\n",
         (cpu.pmpaddr1 != ref->pmpaddr1) ? ANSI_FMT("-->", ANSI_FG_RED) : ANSI_FMT("-->", ANSI_FG_GREEN),
         "pmpaddr1", cpu.pmpaddr1, ref->pmpaddr1);
  printf("%s%-14s0x%08x  0x%08x\r\n",
         (cpu.pmpaddr0 != ref->pmpaddr0) ? ANSI_FMT("-->", ANSI_FG_RED) : ANSI_FMT("-->", ANSI_FG_GREEN),
         "pmpaddr0", cpu.pmpaddr0, ref->pmpaddr0);
  printf("%s%-14s0x%08x  0x%08x\r\n",
         (cpu.pmpcfg0 != ref->pmpcfg0) ? ANSI_FMT("-->", ANSI_FG_RED) : ANSI_FMT("-->", ANSI_FG_GREEN),
         "pmpcfg0", cpu.pmpcfg0, ref->pmpcfg0);
  printf("%s%-14s0x%08x  0x%08x\r\n",
         (cpu.mhartid != ref->mhartid) ? ANSI_FMT("-->", ANSI_FG_RED) : ANSI_FMT("-->", ANSI_FG_GREEN),
         "mhartid", cpu.mhartid, ref->mhartid);
  printf("%s%-14s0x%08x  0x%08x\r\n",
         (cpu.mstatush != ref->mstatush) ? ANSI_FMT("-->", ANSI_FG_RED) : ANSI_FMT("-->", ANSI_FG_GREEN),
         "mstatush", cpu.mstatush, ref->mstatush);

  printf("%s%-14s0x%08x  0x%08x\r\n",
         (cpu.scause != ref->scause) ? ANSI_FMT("-->", ANSI_FG_RED) : ANSI_FMT("-->", ANSI_FG_GREEN),
         "scause", cpu.scause, ref->scause);

  printf("%s%-14s0x%08x  0x%08x\r\n",
         (cpu.sepc != ref->sepc) ? ANSI_FMT("-->", ANSI_FG_RED) : ANSI_FMT("-->", ANSI_FG_GREEN),
         "sepc", cpu.sepc, ref->sepc);
   
  printf("%s%-14s0x%08x  0x%08x\r\n",
         (cpu.stval != ref->stval) ? ANSI_FMT("-->", ANSI_FG_RED) : ANSI_FMT("-->", ANSI_FG_GREEN),
         "stval", cpu.stval, ref->stval);


  printf("%s%-14s0x%08x  0x%08x\r\n",
         (cpu.priv != ref->priv) ? ANSI_FMT("-->", ANSI_FG_RED) : ANSI_FMT("-->", ANSI_FG_GREEN),
         "priv", cpu.priv, ref->priv);

  // 比较特权级
  // printf("\n--- Privilege Level ---\n");
  // bool priv_diff = (cpu.priv != ref->priv);
  // printf("%s%-12s %d(%s)      %d(%s)%s\n",
  //        priv_diff ? ANSI_FMT("", ANSI_FG_RED) : "",
  //        "priv", 
  //        cpu.priv, (cpu.priv < 4) ? priv_names[cpu.priv] : "Unknown",
  //        ref->priv, (ref->priv < 4) ? priv_names[ref->priv] : "Unknown",
  //        priv_diff ? ANSI_FMT("", ANSI_FG_RESET) : "");
  
  // 统计差异
  // int diff_count = 0;
  // for (int i = 0; i < 32; i++) {
  //   if (cpu.gpr[i] != ref->gpr[i]) diff_count++;
  // }
  // if (cpu.pc != ref->pc) diff_count++;
  // if (cpu.mstatus != ref->mstatus) diff_count++;
  // if (cpu.mtvec != ref->mtvec) diff_count++;
  // if (cpu.mepc != ref->mepc) diff_count++;
  // if (cpu.mcause != ref->mcause) diff_count++;
  // if (cpu.satp != ref->satp) diff_count++;
  // if (cpu.mie != ref->mie) diff_count++;
  // if (cpu.mip != ref->mip) diff_count++;
  // if (cpu.mscratch != ref->mscratch) diff_count++;
  // if (cpu.priv != ref->priv) diff_count++;
  // if (cpu.stvec != ref->stvec) diff_count++;
  // if (cpu.sepc != ref->sepc) diff_count++;
  // if (cpu.scause != ref->scause) diff_count++;
  // if (cpu.stval != ref->stval) diff_count++;
  // if (cpu.sstatus != ref->sstatus) diff_count++;
  // if (cpu.mstatus != ref->mstatus) diff_count++;
  // if (cpu.mtvec != ref->mtvec) diff_count++;
  // if (cpu.mepc != ref->mepc) diff_count++;
  // if (cpu.mcause != ref->mcause) diff_count++;
  // if (cpu.satp != ref->satp) diff_count++;
  // if (cpu.mie != ref->mie) diff_count++;
  // if (cpu.mip != ref->mip) diff_count++;
  // if (cpu.mscratch != ref->mscratch) diff_count++;
  // if (cpu.priv != ref->priv) diff_count++;
  
}


void isa_csr_display() {
       printf("CSR Display:\n");
       printf("%-14s %-10s %-10s\n", "CSR", "Current", "Reference");
       
       printf("%-14s0x%08x  0x%08x\r\n", "mstatus", cpu.mstatus, cpu.mstatus);
       printf("%-14s0x%08x  0x%08x\r\n", "mtvec", cpu.mtvec, cpu.mtvec);
       printf("%-14s0x%08x  0x%08x\r\n", "mepc", cpu.mepc, cpu.mepc);
       printf("%-14s0x%08x  0x%08x\r\n", "mcause", cpu.mcause, cpu.mcause);
       printf("%-14s0x%08x  0x%08x\r\n", "satp", cpu.satp, cpu.satp);
       printf("%-14s0x%08x  0x%08x\r\n", "mie", cpu.mie, cpu.mie);
       printf("%-14s0x%08x  0x%08x\r\n", "mip", cpu.mip, cpu.mip);
       printf("%-14s0x%08x  0x%08x\r\n", "mscratch", cpu.mscratch, cpu.mscratch);
       printf("privilege level: %d\n", cpu.priv);
}