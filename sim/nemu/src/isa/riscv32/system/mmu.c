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

#include <isa.h>
#include <memory/vaddr.h>
#include <memory/paddr.h>
#include "../local-include/csr.h"

// 添加调试开关
// #ifdef CONFIG_MTRACE
// #define MMU_DEBUG 1
// #else 
#define MMU_DEBUG 0
// #endif

#define mmu_debug(fmt, ...) \
  do { \
    if (MMU_DEBUG) { \
      printf("[MMU] " fmt "\n", ##__VA_ARGS__); \
    } \
  } while(0)

// RISC-V Sv32 分页相关常量
#define SATP_MODE_MASK    0x80000000
#define SATP_ASID_MASK    0x7FC00000
#define SATP_PPN_MASK     0x003FFFFF

#define PTE_V             0x01  // Valid
#define PTE_R             0x02  // Readable
#define PTE_W             0x04  // Writable
#define PTE_X             0x08  // Executable
#define PTE_U             0x10  // User accessible
#define PTE_G             0x20  // Global
#define PTE_A             0x40  // Accessed
#define PTE_D             0x80  // Dirty

#define PTE_PPN_MASK      0xFFFFFC00
#define PAGE_MASK         (PAGE_SIZE - 1)

// 获取虚拟地址的各个字段
#define VPN1(vaddr)       (((vaddr) >> 22) & 0x3FF)  // [31:22]
#define VPN0(vaddr)       (((vaddr) >> 12) & 0x3FF)  // [21:12]
#define PAGE_OFFSET(vaddr) ((vaddr) & 0xFFF)         // [11:0]

// 获取PTE中的PPN字段
#define PTE_PPN(pte)      (((pte) & PTE_PPN_MASK) >> 10)
// 从PTE中提取PPN[1] (高12位)
#define PTE_PPN1(pte)       (((pte) >> 20) & 0xFFF)
// 从PTE中提取PPN[0] (低10位)
#define PTE_PPN0(pte)       (((pte) >> 10) & 0x3FF)

bool isa_pmp_check_permission(paddr_t addr, size_t len, int access_type) ;


static inline bool is_paging_enabled() {
  // 检查satp寄存器的MODE字段，如果为1则启用Sv32分页
  return (csr_read(CSR_SATP) & SATP_MODE_MASK) != 0;
}

static inline paddr_t get_page_table_base() {
  // 从satp寄存器获取页表基址
  return (csr_read(CSR_SATP) & SATP_PPN_MASK) << 12;
}

static inline bool check_permission_with_priv(uint32_t pte, int type, int priv) {

  bool is_user_page = (pte & PTE_U) != 0;
  switch (priv) {
    case PRIV_U:
      if (!is_user_page) return false;
      break;
    case PRIV_S:
      if (is_user_page) {
        word_t sstatus = csr_read(CSR_SSTATUS);
        if (!(sstatus & SSTATUS_SUM)) {
          return false; // 如果SUM位为0，则禁止访问
        }
      }
      break;
  }
  return true;
}



static inline bool check_permission(uint32_t pte, int type) {
  // 检查页表项权限
  if (!(pte & PTE_V)) return false;  // 页面无效

  int current_priv = cpu.priv;

  bool is_user_page = (pte & PTE_U) != 0;
  switch (current_priv) {
    case PRIV_U:
        if (!is_user_page) return false;
          break;
    case PRIV_S:
        if (is_user_page) {
          if (type == MEM_TYPE_IFETCH) {
            // 用户模式下禁止执行用户页的代码
            return false;
          }
          word_t sstatus = csr_read(CSR_SSTATUS); // 在S-mode下应读取 sstatus
          if (!(sstatus & SSTATUS_SUM)) {
            return false; // 如果SUM位为0，则禁止访问
          }
        }
        break;
        case PRIV_M:
            // 现在先不加入
            // 检查MPRV位
            if (cpu.mstatus & MSTATUS_MPRV) {
                int eff_prv = (cpu.mstatus & MSTATUS_MPP_MASK) >> 11;
                // 使用有效特权级重新检查
                if (!check_permission_with_priv(pte, type, eff_prv)) {
                    return false;
                }
            }
          break;
    }


    switch (type) {
        case MEM_TYPE_IFETCH:
            return (pte & PTE_X) != 0;
        case MEM_TYPE_READ:
            // 检查MXR位：如果设置了MXR，可执行页面也可读
            if (pte & PTE_R) return true;
            if (current_priv >= PRIV_S) {
                word_t mstatus = csr_read(CSR_MSTATUS);
                if ((mstatus & MSTATUS_MXR) && (pte & PTE_X)) {
                    return true;
                }
            }
            return false;
        case MEM_TYPE_WRITE:
            return (pte & PTE_W) != 0;
        default:
            return false;
    }
}


paddr_t isa_mmu_translate(vaddr_t vaddr, int len, int type) {
  // 添加调试输出
  mmu_debug("=== MMU Translation Start ===");
  mmu_debug("vaddr=0x%08x, len=%d, type=%d(%s), priv=%d", 
            vaddr, len, type, 
            (type == MEM_TYPE_IFETCH) ? "IFETCH" : 
            (type == MEM_TYPE_READ) ? "READ" : "WRITE", 
            cpu.priv);
  
  if (!is_paging_enabled()) {
    mmu_debug("Paging disabled, direct mapping");
    return vaddr;
  }

  word_t satp = csr_read(CSR_SATP);
  paddr_t page_table_base = get_page_table_base();
  mmu_debug("SATP=0x%08x, page_table_base=0x%08x", satp, page_table_base);
  paddr_t pte_addr;

  // 页表基址的PMP检查
  if (!isa_pmp_check_permission(page_table_base, 4, MEM_TYPE_READ)) {
    mmu_debug("PMP check failed for page table base 0x%08x", page_table_base);
    return MEM_RET_PMP_FAIL; // PMP错误
  }

  // 第一级页表查找
  uint32_t vpn1 = VPN1(vaddr);
  paddr_t pte1_addr = page_table_base + vpn1 * 4;
  
  mmu_debug("Level 1: VPN1=0x%03x, PTE1_addr=0x%08x", vpn1, pte1_addr);
  
  // 一级页表项的PMP检查
  if (!isa_pmp_check_permission(pte1_addr, 4, MEM_TYPE_READ)) {
    mmu_debug("PMP check failed for PTE1 at 0x%08x", pte1_addr);
    return MEM_RET_PMP_FAIL; // PMP错误
  }
  
  uint32_t pte1 = paddr_read(pte1_addr, 4);
  mmu_debug("PTE1=0x%08x (V=%d, R=%d, W=%d, X=%d, U=%d, A=%d, D=%d)", 
            pte1,
            !!(pte1 & PTE_V), !!(pte1 & PTE_R), !!(pte1 & PTE_W), 
            !!(pte1 & PTE_X), !!(pte1 & PTE_U), !!(pte1 & PTE_A), 
            !!(pte1 & PTE_D));

  // 页表项有效性检查
  if (!(pte1 & PTE_V)) {
    mmu_debug("PTE1 invalid (V=0)");
    return MEM_RET_PAGE_FAIL; // 页表错误
  }
  
  // 无效PTE编码检查
  if ((pte1 & (PTE_R | PTE_W)) == PTE_W) {
    mmu_debug("PTE1 invalid encoding (W=1, R=0)");
    return MEM_RET_PAGE_FAIL; // 页表错误
  }

  paddr_t page_table_2_base;
  uint32_t pte;
  paddr_t paddr;

  // 检查是否为叶子节点 (巨页, 4MB)
  if ((pte1 & (PTE_R | PTE_X)) != 0) {
    mmu_debug("PTE1 is leaf node (superpage 4MB)");
    
    // 巨页对齐检查
    if (PTE_PPN0(pte1) != 0) {
      mmu_debug("Superpage misaligned: PPN0=0x%03x (should be 0)", PTE_PPN0(pte1));
      return MEM_RET_PAGE_FAIL; // 页表错误
    }

    // 计算巨页物理地址
    paddr_t ppn1_part = PTE_PPN1(pte1);
    paddr_t vpn0_part = VPN0(vaddr);
    paddr_t offset_part = PAGE_OFFSET(vaddr);
    paddr = (ppn1_part << 22) | (vpn0_part << 12) | offset_part;
    
    mmu_debug("Superpage translation: PPN1=0x%03x, VPN0=0x%03x, offset=0x%03x", 
              ppn1_part, vpn0_part, offset_part);
    mmu_debug("Physical address: 0x%08x", paddr);
    
    pte_addr = pte1_addr;
    pte = pte1;
  } 
  else {
    mmu_debug("PTE1 is pointer to level 2 page table");
    
    // 二级页表处理
    page_table_2_base = PTE_PPN(pte1) << 12;
    mmu_debug("Level 2 page table base: 0x%08x", page_table_2_base);

    // 二级页表基址的PMP检查
    if (!isa_pmp_check_permission(page_table_2_base, 4, MEM_TYPE_READ)) {
      mmu_debug("PMP check failed for level 2 page table base 0x%08x", page_table_2_base);
      return MEM_RET_PMP_FAIL; // PMP错误
    }

    uint32_t vpn0 = VPN0(vaddr);
    paddr_t pte0_addr = page_table_2_base + vpn0 * 4;
    pte_addr = pte0_addr;
    
    mmu_debug("Level 2: VPN0=0x%03x, PTE0_addr=0x%08x", vpn0, pte0_addr);
    
    // 二级页表项的PMP检查
    if (!isa_pmp_check_permission(pte0_addr, 4, MEM_TYPE_READ)) {
      mmu_debug("PMP check failed for PTE0 at 0x%08x", pte0_addr);
      return MEM_RET_PMP_FAIL; // PMP错误
    }
    
    uint32_t pte0 = paddr_read(pte0_addr, 4);
    mmu_debug("PTE0=0x%08x (V=%d, R=%d, W=%d, X=%d, U=%d, A=%d, D=%d)", 
              pte0,
              !!(pte0 & PTE_V), !!(pte0 & PTE_R), !!(pte0 & PTE_W), 
              !!(pte0 & PTE_X), !!(pte0 & PTE_U), !!(pte0 & PTE_A), 
              !!(pte0 & PTE_D));

    if (!(pte0 & PTE_V)) {
      mmu_debug("PTE0 invalid (V=0)");
      return MEM_RET_PAGE_FAIL; // 页表错误
    }

    if ((pte0 & (PTE_R | PTE_W)) == PTE_W) {
      mmu_debug("PTE0 invalid encoding (W=1, R=0)");
      return MEM_RET_PAGE_FAIL; // 页表错误
    }

    if ((pte0 & (PTE_R | PTE_X)) == 0) {
      mmu_debug("PTE0 is not a leaf node (R=0, X=0)");
      return MEM_RET_PAGE_FAIL; // 页表错误
    }

    // 计算4KB页物理地址
    paddr_t ppn_full = PTE_PPN(pte0);
    paddr_t offset_part = PAGE_OFFSET(vaddr);
    paddr = (ppn_full << 12) + offset_part;
    
    mmu_debug("4KB page translation: PPN=0x%05x, offset=0x%03x", ppn_full, offset_part);
    mmu_debug("Physical address: 0x%08x", paddr);

    pte = pte0;
  }

  // 权限检查
  mmu_debug("Checking permissions for access type %d", type);
  if (!check_permission(pte, type)) {
    mmu_debug("Permission check failed: PTE=0x%08x, type=%d, priv=%d", pte, type, cpu.priv);
    return MEM_RET_PAGE_FAIL; // 页表权限错误
  }
  mmu_debug("Permission check passed");

  // 最终物理地址的PMP检查
  if (!isa_pmp_check_permission(paddr, len, type)) {
    mmu_debug("Final PMP check failed for paddr=0x%08x, len=%d, type=%d", paddr, len, type);
    return MEM_RET_PMP_FAIL; // PMP错误
  }
  mmu_debug("Final PMP check passed");

  // A/D位更新
  uint32_t pte_update_bits = 0;
  if (!(pte & PTE_A)) {
    pte_update_bits |= PTE_A;
    mmu_debug("Need to set A bit");
  }
  if (type == MEM_TYPE_WRITE && !(pte & PTE_D)) {
    pte_update_bits |= PTE_D;
    mmu_debug("Need to set D bit");
  }

  if (pte_update_bits != 0) {
    mmu_debug("Updating A/D bits: 0x%02x at PTE addr 0x%08x", pte_update_bits, pte_addr);
    
    // A/D位更新的PMP检查
    if (!isa_pmp_check_permission(pte_addr, 4, MEM_TYPE_WRITE)) {
      mmu_debug("PMP check failed for A/D bit update at 0x%08x", pte_addr);
      return MEM_RET_PMP_FAIL; // PMP错误
    }
    
    uint32_t new_pte = pte | pte_update_bits;
    paddr_write(pte_addr, 4, new_pte);
    mmu_debug("Updated PTE: 0x%08x -> 0x%08x", pte, new_pte);
    pte = new_pte;
  }

  // 跨页访问检查
  uint32_t page_offset = vaddr & (PAGE_SIZE - 1);
  if (page_offset + len > PAGE_SIZE) {
    mmu_debug("Cross-page access detected: offset=0x%03x, len=%d", page_offset, len);
    
    vaddr_t next_vaddr = (vaddr & ~(PAGE_SIZE - 1)) + PAGE_SIZE;
    mmu_debug("Checking next page: 0x%08x", next_vaddr);
    
    paddr_t next_paddr_check = isa_mmu_translate(next_vaddr, 1, type);
    
    if (next_paddr_check == MEM_RET_PMP_FAIL) {
      mmu_debug("Next page PMP check failed");
      return MEM_RET_PMP_FAIL; // 传播PMP错误
    }
    if (next_paddr_check == MEM_RET_PAGE_FAIL) {
      mmu_debug("Next page translation failed");
      return MEM_RET_PAGE_FAIL; // 传播页表错误
    }
    if (next_paddr_check == MEM_RET_FAIL) {
      mmu_debug("Next page general failure");
      return MEM_RET_FAIL; // 传播其他错误
    }

    paddr_t expected_next_paddr = paddr + (PAGE_SIZE - page_offset);
    if (next_paddr_check != expected_next_paddr) {
      mmu_debug("Non-contiguous physical pages: expected=0x%08x, got=0x%08x", 
                expected_next_paddr, next_paddr_check);
      return MEM_RET_PAGE_FAIL; // 物理地址不连续是页表问题
    }
    
    paddr_t remaining_len = len - (PAGE_SIZE - page_offset);
    if (!isa_pmp_check_permission(next_paddr_check, remaining_len, type)) {
      mmu_debug("PMP check failed for remaining cross-page access");
      return MEM_RET_PMP_FAIL; // PMP错误
    }
    
    mmu_debug("Cross-page access validated");
  }

  mmu_debug("=== MMU Translation Success: 0x%08x -> 0x%08x ===", vaddr, paddr);
  return paddr;
}

int isa_mmu_check(vaddr_t vaddr, int len, int type) {
    // mmu_debug("MMU check: vaddr=0x%08x, len=%d, type=%d", vaddr, len, type);
    
    // 如果未启用分页，使用直接映射但仍需PMP检查
    if (!is_paging_enabled()) {
        mmu_debug("MMU check result: DIRECT (paging disabled)");
        return MMU_DIRECT;  // 让PMP检查在vaddr.c中进行
    }
    if (cpu.priv == PRIV_M &&( (!(csr_read(CSR_MSTATUS) & MSTATUS_MPRV)) || (type == MEM_TYPE_IFETCH))) {
        // 如果MPRV位被设置，使用有效特权级检查
            return MMU_DIRECT;  // 让PMP检查在vaddr.c中进行
    }


    mmu_debug("MMU check result: TRANSLATE (paging enabled)");
    return MMU_TRANSLATE;
}