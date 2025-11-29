/***************************************************************************************
* PLIC (Platform-Level Interrupt Controller) implementation for NEMU
***************************************************************************************/

#include <device/map.h>
#include <device/plic.h>
#include <utils.h>
#include <isa.h>
#include <string.h>

// PLIC标准地址映射
#define PLIC_BASE_ADDR    0x0C000000
#define PLIC_SIZE         0x400000

// PLIC寄存器偏移量
#define PLIC_PRIORITY_OFFSET   0x0000    // 优先级寄存器 0x0000-0x0FFF
#define PLIC_PENDING_OFFSET    0x1000    // 挂起寄存器 0x1000-0x107F  
#define PLIC_ENABLE_OFFSET     0x2000    // 中断使能寄存器 0x2000-0x1FFFFF
#define PLIC_THRESHOLD_OFFSET  0x200000  // 中断阈值寄存器 (M-mode: 0x200000, S-mode: 0x201000)
#define PLIC_CLAIM_OFFSET      0x200004  // 中断Claim/Complete寄存器 (M-mode: 0x200004, S-mode: 0x201004)

#define MAX_INTERRUPTS  1024
#define MAX_TARGETS     2      // 简化为2个目标：M模式和S模式
#define TARGET_M_MODE   0
#define TARGET_S_MODE   1

typedef struct {
  uint32_t priority[MAX_INTERRUPTS];
  uint32_t pending[MAX_INTERRUPTS / 32];
  uint32_t enable[MAX_TARGETS][MAX_INTERRUPTS / 32];
  uint32_t threshold[MAX_TARGETS];
  uint32_t claim[MAX_TARGETS];
} plic_state_t;

static plic_state_t *plic_state = NULL;

// 获取目标的上下文基址
// static uint32_t get_target_context_base(int target) {
//   return PLIC_ENABLE_OFFSET + target * 0x80;  // 每个目标上下文间隔0x80字节
// }

// 检查并触发中断
static void plic_check_interrupt(int target) {
  int highest_priority = 0;
  int highest_id = 0;
  
  // 查找最高优先级的挂起中断
  for (int i = 1; i < MAX_INTERRUPTS; i++) {  // 从1开始，0号中断保留
    if (plic_state->pending[i / 32] & (1 << (i % 32))) {
      // 检查该中断是否被使能
      if (plic_state->enable[target][i / 32] & (1 << (i % 32))) {
        // 检查优先级是否高于阈值
        if (plic_state->priority[i] > plic_state->threshold[target] && 
            plic_state->priority[i] > highest_priority) {
          highest_priority = plic_state->priority[i];
          highest_id = i;
        }
      }
    }
  }
  
  // 如果找到合适的中断，触发外部中断
  if (highest_id > 0) {
    // 根据目标模式设置相应的中断位
    if (target == TARGET_M_MODE) {
      // 设置 MIP.MEIP
      cpu.mip |= (1 << 11);  // MEIP位
    } else if (target == TARGET_S_MODE) {
      // 设置 MIP.SEIP  
      cpu.mip |= (1 << 9);   // SEIP位
    }
  } else {
    // 没有合适的中断，清除对应的中断位
    if (target == TARGET_M_MODE) {
      cpu.mip &= ~(1 << 11);  // 清除MEIP位
    } else if (target == TARGET_S_MODE) {
      cpu.mip &= ~(1 << 9);   // 清除SEIP位
    }
  }
}

// 触发外部中断源
void plic_raise_interrupt(int irq_id) {
  if (irq_id <= 0 || irq_id >= MAX_INTERRUPTS) return;
  
  // 设置挂起位
  plic_state->pending[irq_id / 32] |= (1 << (irq_id % 32));
  
  // 检查所有目标的中断
  for (int t = 0; t < MAX_TARGETS; t++) {
    plic_check_interrupt(t);
  }
}

static void plic_io_handler(uint32_t offset, int len, bool is_write) {
  // 边界检查
  if (offset >= PLIC_SIZE) {
    Log("PLIC: Invalid offset 0x%x", offset);
    return;
  }

  if (offset >= PLIC_PRIORITY_OFFSET && offset < PLIC_PENDING_OFFSET) {
    // 处理优先级寄存器 (0x0000-0x0FFF)
    int index = (offset - PLIC_PRIORITY_OFFSET) / 4;
    if (index >= MAX_INTERRUPTS) return;
    
    if (is_write) {
      uint32_t value = *(uint32_t*)((uint8_t*)plic_state + offset);
      plic_state->priority[index] = value & 0x7;  // 只保留低3位
      // 优先级改变时重新检查中断
      for (int t = 0; t < MAX_TARGETS; t++) {
        plic_check_interrupt(t);
      }
    } else {
      *(uint32_t*)((uint8_t*)plic_state + offset) = plic_state->priority[index];
    }
    
  } else if (offset >= PLIC_PENDING_OFFSET && offset < PLIC_ENABLE_OFFSET) {
    // 处理挂起寄存器 (0x1000-0x107F) - 只读
    int index = (offset - PLIC_PENDING_OFFSET) / 4;
    if (index >= MAX_INTERRUPTS / 32) return;
    
    if (!is_write) {
      *(uint32_t*)((uint8_t*)plic_state + offset) = plic_state->pending[index];
    }
    
  } else if (offset >= PLIC_ENABLE_OFFSET && offset < PLIC_THRESHOLD_OFFSET) {
    // 处理中断使能寄存器 (0x2000-0x1FFFFF)
    // 标准PLIC布局：每个上下文有128字节(0x80)的使能寄存器空间
    // Target 0 (M-mode): 0x2000-0x207F
    // Target 1 (S-mode): 0x2080-0x20FF
    uint32_t context_offset = offset - PLIC_ENABLE_OFFSET;
    int target = context_offset / 0x80;  // 每个上下文0x80字节
    int reg_offset = context_offset % 0x80;
    int index = reg_offset / 4;
    
    if (target >= MAX_TARGETS || index >= MAX_INTERRUPTS / 32) return;
    
    if (is_write) {
      plic_state->enable[target][index] = *(uint32_t*)((uint8_t*)plic_state + offset);
      // 使能状态改变时重新检查中断
      plic_check_interrupt(target);
    } else {
      *(uint32_t*)((uint8_t*)plic_state + offset) = plic_state->enable[target][index];
    }
    
  } else if (offset >= PLIC_THRESHOLD_OFFSET) {
    // 处理阈值和Claim/Complete寄存器
    // Target 0 (M-mode): threshold=0x200000, claim=0x200004
    // Target 1 (S-mode): threshold=0x201000, claim=0x201004
    uint32_t context_offset = offset - PLIC_THRESHOLD_OFFSET;
    int target = context_offset / 0x1000;  // 每个上下文间隔0x1000字节
    int reg_offset = context_offset % 0x1000;
    
    if (target >= MAX_TARGETS) return;
    
    if (reg_offset == 0) {
      // 阈值寄存器
      if (is_write) {
        uint32_t value = *(uint32_t*)((uint8_t*)plic_state + offset);
        plic_state->threshold[target] = value & 0x7;  // 只保留低3位
        plic_check_interrupt(target);
      } else {
        *(uint32_t*)((uint8_t*)plic_state + offset) = plic_state->threshold[target];
      }
    } else if (reg_offset == 4) {
      // Claim/Complete寄存器
      if (is_write) {
        // Complete操作：清除挂起位
        uint32_t complete_id = *(uint32_t*)((uint8_t*)plic_state + offset);
        if (complete_id > 0 && complete_id < MAX_INTERRUPTS) {
          plic_state->pending[complete_id / 32] &= ~(1 << (complete_id % 32));
          plic_state->claim[target] = 0;
          // Complete后重新检查中断
          plic_check_interrupt(target);
        }
      } else {
        // Claim操作：返回最高优先级中断ID
        int highest_priority = 0;
        int highest_id = 0;
        
        for (int i = 1; i < MAX_INTERRUPTS; i++) {
          if (plic_state->pending[i / 32] & (1 << (i % 32))) {
            if (plic_state->enable[target][i / 32] & (1 << (i % 32))) {
              if (plic_state->priority[i] > plic_state->threshold[target] && 
                  plic_state->priority[i] > highest_priority) {
                highest_priority = plic_state->priority[i];
                highest_id = i;
              }
            }
          }
        }
        
        plic_state->claim[target] = highest_id;
        *(uint32_t*)((uint8_t*)plic_state + offset) = highest_id;
      }
    }
  }
}

void init_plic() {
  plic_state = (plic_state_t *)new_space(PLIC_SIZE);
  
  // 清零整个PLIC状态区域
  memset(plic_state, 0, sizeof(plic_state_t));

  // 初始化PLIC状态
  for (int i = 0; i < MAX_INTERRUPTS; i++) {
    plic_state->priority[i] = 0;  // 中断源0保留，其他默认优先级为0
  }
  
  for (int i = 0; i < MAX_INTERRUPTS / 32; i++) {
    plic_state->pending[i] = 0;
  }
  
  for (int t = 0; t < MAX_TARGETS; t++) {
    for (int i = 0; i < MAX_INTERRUPTS / 32; i++) {
      plic_state->enable[t][i] = 0;
    }
    plic_state->threshold[t] = 0;
    plic_state->claim[t] = 0;
  }

  add_mmio_map("plic", PLIC_BASE_ADDR, plic_state, PLIC_SIZE, plic_io_handler);

  Log("PLIC initialized at [" FMT_PADDR ", " FMT_PADDR "] with %d targets", 
      PLIC_BASE_ADDR, PLIC_BASE_ADDR + PLIC_SIZE - 1, MAX_TARGETS);
}

// 辅助函数：清除中断源
void plic_clear_interrupt(int irq_id) {
  if (irq_id <= 0 || irq_id >= MAX_INTERRUPTS) return;
  
  plic_state->pending[irq_id / 32] &= ~(1 << (irq_id % 32));
}

// 辅助函数：检查中断是否挂起
bool plic_is_interrupt_pending(int irq_id) {
  if (irq_id <= 0 || irq_id >= MAX_INTERRUPTS) return false;
  
  return (plic_state->pending[irq_id / 32] & (1 << (irq_id % 32))) != 0;
}

// 辅助函数：获取中断优先级
uint32_t plic_get_priority(int irq_id) {
  if (irq_id <= 0 || irq_id >= MAX_INTERRUPTS) return 0;
  
  return plic_state->priority[irq_id];
}

// 辅助函数：设置中断优先级
void plic_set_priority(int irq_id, uint32_t priority) {
  if (irq_id <= 0 || irq_id >= MAX_INTERRUPTS) return;
  
  plic_state->priority[irq_id] = priority & 0x7;  // 只保留低3位
  
  // 优先级改变时重新检查中断
  for (int t = 0; t < MAX_TARGETS; t++) {
    plic_check_interrupt(t);
  }
}

// 调试函数：打印PLIC状态
void plic_dump_state() {
  Log("=== PLIC State Dump ===");
  
  // 打印挂起的中断
  Log("Pending interrupts:");
  for (int i = 1; i < MAX_INTERRUPTS; i++) {
    if (plic_state->pending[i / 32] & (1 << (i % 32))) {
      Log("  IRQ %d: priority=%d", i, plic_state->priority[i]);
    }
  }
  
  // 打印每个目标的状态
  for (int t = 0; t < MAX_TARGETS; t++) {
    Log("Target %d (%s): threshold=%d, claim=%d", 
        t, (t == TARGET_M_MODE) ? "M-mode" : "S-mode",
        plic_state->threshold[t], plic_state->claim[t]);
  }
  
  Log("======================");
}
