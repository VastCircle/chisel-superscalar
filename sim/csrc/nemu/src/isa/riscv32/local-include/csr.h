#ifndef __RISCV_CSR_H__
#define __RISCV_CSR_H__

#include <common.h>
#include <setjmp.h>

#define MISA_EXT_A  (1 << ('A' - 'A'))  // 位0  - 原子指令扩展
#define MISA_EXT_B  (1 << ('B' - 'A'))  // 位1  - 位操作扩展
#define MISA_EXT_C  (1 << ('C' - 'A'))  // 位2  - 压缩指令扩展
#define MISA_EXT_D  (1 << ('D' - 'A'))  // 位3  - 双精度浮点扩展
#define MISA_EXT_F  (1 << ('F' - 'A'))  // 位5  - 单精度浮点扩展
#define MISA_EXT_I  (1 << ('I' - 'A'))  // 位8  - 基础整数指令集
#define MISA_EXT_M  (1 << ('M' - 'A'))  // 位12 - 乘除法扩展
#define MISA_EXT_S  (1 << ('S' - 'A'))  // 位18 - Supervisor模式
#define MISA_EXT_U  (1 << ('U' - 'A'))  // 位20 - User模式

#define MIE_WRITABLE_MASK 0xAAA

// #define MISA_HAS_EXT(ext) ((cpu.misa & (1 << ((ext) - 'A'))) != 0)

// // 检查特定扩展的函数
// bool has_extension_s() {
//     return MISA_HAS_EXT('S');
// }

// bool has_extension_u() {
//     return MISA_HAS_EXT('U');
// }

// bool has_extension_f() {
//     return MISA_HAS_EXT('F');
// }

// bool has_extension_d() {
//     return MISA_HAS_EXT('D');
// }

#define EXC_INSTRUCTION_ADDRESS_MISALIGNED    0
#define EXC_INSTRUCTION_ACCESS_FAULT          1
#define EXC_ILLEGAL_INSTRUCTION               2
#define EXC_BREAKPOINT                        3
#define EXC_LOAD_ADDRESS_MISALIGNED           4
#define EXC_LOAD_ACCESS_FAULT                 5
#define EXC_STORE_AMO_ADDRESS_MISALIGNED      6
#define EXC_STORE_AMO_ACCESS_FAULT            7
#define EXC_ECALL_U                           8
#define EXC_ECALL_S                           9
#define EXC_ECALL_M                           11
#define EXC_INSTRUCTION_PAGE_FAULT            12
#define EXC_LOAD_PAGE_FAULT                   13
#define EXC_STORE_PAGE_FAULT                  15


#define IRQ_S_SOFT    0x80000001  // Supervisor software interrupt (bit 1)
#define IRQ_M_SOFT    0x80000003  // Machine software interrupt (bit 3)
#define IRQ_S_TIMER   0x80000005  // Supervisor timer interrupt (bit 5)
#define IRQ_M_TIMER   0x80000007  // Machine timer interrupt (bit 7)
#define IRQ_S_EXT     0x80000009  // Supervisor external interrupt (bit 9)
#define IRQ_M_EXT     0x8000000B  // Machine external interrupt (bit 11)

#define CSR_MSTATUS    0x300
#define CSR_MIE        0x304
#define CSR_MTVEC      0x305
#define CSR_MSCRATCH   0x340
#define CSR_MEPC       0x341
#define CSR_MCAUSE     0x342
#define CSR_MIP        0x344
#define CSR_MVENDORID  0xf11
#define CSR_MARCHID    0xf12
#define CSR_MIMPID     0xf13
#define CSR_MHARTID    0xf14
#define CSR_SATP       0x180
#define CSR_MISA       0x301
#define CSR_MIDELEG    0x303
#define CSR_PMPADDR8    0x3b8
#define CSR_PMPADDR7    0x3b7
#define CSR_SIP    0x144
#define CSR_SIE    0x104
#define CSR_SSCRATCH    0x140
#define CSR_STVEC    0x105
#define CSR_SATP    0x180
#define CSR_TIME    0xc01
#define CSR_INSTRET    0xc02
#define CSR_CYCLE    0xc00
#define CSR_MEDELEG    0x302
#define CSR_STIMECMP    0x14d
#define CSR_MTVAL    0x343
#define CSR_MHPMCOUNTER3    0xb03
#define CSR_PMPCFG4    0x3a4
#define CSR_PMPCFG3    0x3a3
#define CSR_PMPCFG2    0x3a2
#define CSR_PMPCFG1    0x3a1
#define CSR_PMPADDR16    0x3c0
#define CSR_PMPADDR6    0x3b6
#define CSR_PMPADDR5    0x3b5
#define CSR_PMPADDR4    0x3b4
#define CSR_PMPADDR3    0x3b3
#define CSR_PMPADDR2    0x3b2
#define CSR_PMPADDR1    0x3b1
#define CSR_PMPADDR0    0x3b0
#define CSR_PMPCFG0    0x3a0
#define CSR_MHARTID    0xf14
#define CSR_MSTATUSH    0x310

#define CSR_SSTATUS    0x100
#define CSR_SEPC       0x141
#define CSR_SCAUSE     0x142
#define CSR_STVAL      0x143

#define SIE_MASK 0x222
#define SIP_MASK 0x222


#define CSR_SSIP       (1 << 1)
#define CSR_MSIP       (1 << 3)
#define CSR_STIP       (1 << 5)
#define CSR_MTIP       (1 << 7)
#define CSR_SEIP       (1 << 9)
#define CSR_MEIP       (1 << 11)

#define CSR_MIP_MASK  (CSR_SSIP | CSR_STIP | CSR_SEIP)



#define MSTATUS_MIE     (1 << 3)   // Machine Interrupt Enable
#define MSTATUS_SIE     (1 << 1)   // Supervisor Interrupt Enable
#define MSTATUS_MPIE    (1 << 7)   // Machine Previous Interrupt Enable
#define MSTATUS_SPIE    (1 << 5)   // Supervisor Previous Interrupt Enable
#define MSTATUS_MPP_MASK (3 << 11) // Machine Previous Privilege
#define MSTATUS_MPP_U   (0 << 11)  // User mode
#define MSTATUS_MPP_S   (1 << 11)  // Supervisor mode
#define MSTATUS_MPP_M   (3 << 11)  // Machine mode
#define MSTATUS_FS_MASK (3 << 13) // 浮点状态
#define MSTATUS_XS_MASK (3 << 15) // 向量状态
#define MSTATUS_SPP     (1 << 8)   // Supervisor Previous Privilege
#define MSTATUS_MPRV    (1 << 17)  // Memory Privilege
#define MSTATUS_SUM     (1 << 18)  // permit Supervisor User Memory access
#define MSTATUS_MXR     (1 << 19)  // Make eXecutable Readable
#define MSTATUS_MIE     (1 << 3)   // Machine Interrupt Enable
#define MSTATUS_MPIE    (1 << 7)   // Machine Previous Interrupt Enable
#define MSTATUS_MPP_M   (3 << 11)  // Machine Previous Privilege = Machine mode
#define MSTATUS_MPRV    (1 << 17)  // Memory Privilege
#define MSTATUS_SD      (1 << 31)  // Supervisor Dirty bit, indicates whether the floating-point or vector state is dirty

#define MEDELEG_MASK  ((1 << 0) | (1 << 1) | (1 << 2)|  (1 << 3) | (1 << 4) | (1 << 5) | (1 << 6) | (1 << 7) | (1 << 8) | (1 << 9) |  (1 << 11) | (1 << 12) | (1 << 13) | (1 << 15))

#define SSTATUS_SUM   (1 << 18)  // permit Supervisor User Memory access





#define CSR_INIT(_addr, _value) do { \
  cpu.csr_extra[cpu.csr_extra_count].addr = (uint16_t)(_addr); \
  cpu.csr_extra[cpu.csr_extra_count].value = (word_t)(_value); \
  cpu.csr_extra_count++; \
} while(0)


// #define csr(idx) (cpu.csr[check_csr_idx(idx)])




static inline const char* csr_name(int idx) {
  extern const char* csrs[];
  return csrs[idx];
}

void csr_write(uint16_t addr, word_t value);
word_t csr_read(uint16_t addr);



#endif