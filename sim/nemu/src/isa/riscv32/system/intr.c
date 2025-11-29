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
#include "../local-include/csr.h"


void printf_etrace(bool is_ret);
void etrace_set_exception_entry(word_t NO, vaddr_t epc, word_t old_priv, word_t old_status, bool delegate_to_s);
void etrace_set_exception_return(vaddr_t return_pc, word_t old_priv, word_t old_status);

// NO 是异常号，epc 是异常发生的PC值
word_t isa_raise_intr(word_t NO, vaddr_t epc) {
#ifdef CONFIG_ETRACE
  // 记录异常进入前的状态
  word_t old_priv = cpu.priv;
  word_t old_status = cpu.mstatus;
#endif

  printf("reset lr_addr = %x\n", cpu.lr_addr);
  // 清除 LR/SC 保留（中断/异常会使保留失效）
  cpu.lr_addr = (paddr_t)-1; // 清除预留地址

  // 判断是否是中断还是异常
  bool is_interrupt = (NO & 0x80000000) != 0;
  word_t exception_code = NO & 0x7fffffff;
  
  // 检查异常是否应该委托给S态处理
  bool delegate_to_s = false;
  
  if (!is_interrupt) {
    // 对于异常，检查medeleg寄存器
    word_t medeleg = cpu.medeleg;
    delegate_to_s = (medeleg & (1 << exception_code)) && 
                    (cpu.priv <= PRIV_S);  // 只有在U/S态时才能委托给S态
  } else {
    // 对于中断，需要检查mideleg寄存器（这里简化处理）
    // TODO: 实现mideleg中断委托逻辑
    word_t mideleg = cpu.mideleg;
    delegate_to_s = (mideleg & (1 << exception_code)) &&
                    (cpu.priv <= PRIV_S);  // 只有在U/S态时才能委托给S态
  }
  
  word_t handler_vec;
  
  if (delegate_to_s) {
    // 委托给S态处理
    cpu.sepc = epc;
    cpu.scause = NO;
    
    // 读取当前的sstatus（实际上是mstatus的子集）
    word_t current_mstatus = cpu.mstatus;
    word_t new_mstatus = current_mstatus;
    
    // 保存当前的SIE到SPIE
    if (current_mstatus & MSTATUS_SIE) {
      new_mstatus |= MSTATUS_SPIE;
    } else {
      new_mstatus &= ~MSTATUS_SPIE;
    }
    
    // 清除SIE（进入异常处理时禁用S态中断）
    new_mstatus &= ~MSTATUS_SIE;
    
    // 保存当前特权级到SPP（只有一位，0=U态，1=S态）
    if (cpu.priv == PRIV_S) {
      new_mstatus |= MSTATUS_SPP;
    } else {
      new_mstatus &= ~MSTATUS_SPP;
    }
    
    // 切换到S态
    cpu.priv = PRIV_S;
    
    // 设置STVAL
    if (NO == EXC_ILLEGAL_INSTRUCTION) {
      cpu.stval = cpu.inst;
    } else if (NO == EXC_LOAD_ACCESS_FAULT || NO == EXC_STORE_AMO_ACCESS_FAULT ||
               NO == EXC_LOAD_PAGE_FAULT || NO == EXC_STORE_PAGE_FAULT ||
               NO == EXC_INSTRUCTION_ACCESS_FAULT || NO == EXC_INSTRUCTION_PAGE_FAULT) {
      cpu.stval = cpu.addr;  // 对于地址相关异常，设置为出错地址
    } else {
      cpu.stval = 0;    // 其他异常清零
    }
    
    cpu.mstatus = new_mstatus;
    handler_vec = cpu.stvec;  // 返回S态异常向量
    
  } else {
    // 由M态处理异常
    cpu.mepc = epc;  
    cpu.mcause = NO;
    
    // 读取现在的status
    word_t current_mstatus = cpu.mstatus;
    word_t new_mstatus = current_mstatus;
    
    // 保存当前的MIE到MPIE
    if (current_mstatus & MSTATUS_MIE) {
      new_mstatus |= MSTATUS_MPIE;
    } else {
      new_mstatus &= ~MSTATUS_MPIE;
    }
    
    // 清除MIE（进入中断处理时禁用中断）
    new_mstatus &= ~MSTATUS_MIE;
    
    // 保存当前特权级到MPP
    new_mstatus = (new_mstatus & ~MSTATUS_MPP_MASK) | (cpu.priv << 11);
    
    // 切换到M态
    cpu.priv = PRIV_M;

    // 设置MTVAL
    if (NO == EXC_ILLEGAL_INSTRUCTION) {
      cpu.mtval = cpu.inst;
    } else if (NO == EXC_LOAD_ACCESS_FAULT || NO == EXC_STORE_AMO_ACCESS_FAULT ||
               NO == EXC_LOAD_PAGE_FAULT || NO == EXC_STORE_PAGE_FAULT ||
               NO == EXC_INSTRUCTION_ACCESS_FAULT || NO == EXC_INSTRUCTION_PAGE_FAULT) {
      cpu.mtval = cpu.addr;  // 对于地址相关异常，设置为出错地址
    } else {
      cpu.mtval = 0;    // 其他异常清零
    }
    
    cpu.mstatus = new_mstatus;
    handler_vec = cpu.mtvec;  // 返回M态异常向量
  }

#ifdef CONFIG_ETRACE
  // 记录异常信息并打印etrace
  etrace_set_exception_entry(NO, epc, old_priv, old_status, delegate_to_s);
  printf_etrace(0);
#endif

  return handler_vec;
}


void difftest_skip_ref();

word_t isa_query_intr() {
    // 1. 读取所有相关的CSRs
    word_t mstatus = cpu.mstatus;
    word_t mie = cpu.mie;
    word_t mip = cpu.mip;
    word_t mideleg = cpu.mideleg;

    // 2. 找出所有既挂起又被独立使能的中断
    word_t pending_interrupts = mip & mie;
    if (pending_interrupts == 0) {
        return INTR_EMPTY;
    }

    // 3. 按照官方规范的优先级顺序进行检查
    // 优先级: MEI > MSI > MTI > SEI > SSI > STI
  // 中断优先级顺序（从高到低）：
  // 1. Machine External Interrupt (MEI) - bit 11
  // 2. Machine Software Interrupt (MSI) - bit 3  
  // 3. Machine Timer Interrupt (MTI) - bit 7
  // 4. Supervisor External Interrupt (SEI) - bit 9
  // 5. Supervisor Software Interrupt (SSI) - bit 1
  // 6. Supervisor Timer Interrupt (STI) - bit 5
  // 中断屏蔽,在M态执行,
    static const int interrupt_priorities[] = {11, 3, 7, 9, 1, 5};
    static const word_t interrupt_codes[] = {
        IRQ_M_EXT, IRQ_M_SOFT, IRQ_M_TIMER,
        IRQ_S_EXT, IRQ_S_SOFT, IRQ_S_TIMER
    };

    for (int i = 0; i < 6; i++) {
        int bit = interrupt_priorities[i];
        
        // 检查当前最高优先级的中断是否处于挂起且使能状态
        if (pending_interrupts & (1 << bit)) {
            // 确定此中断是否被委托给S模式
            bool is_delegated = (mideleg & (1 << bit)) != 0;

            if (is_delegated) {
                // *** 目标是S模式 ***
                // 条件：当前权限低于S模式，或者等于S模式且S模式全局中断使能(SIE)开启。
                // 注意：如果当前在M模式，被委托给S模式的中断是被屏蔽的，不会在这里被处理。
                if (cpu.priv < PRIV_S || (cpu.priv == PRIV_S && (mstatus & MSTATUS_SIE))) {
                    return interrupt_codes[i];
                }
            } else {
                // *** 目标是M模式 ***
                // 条件：当前权限低于M模式，或者等于M模式且M模式全局中断使能(MIE)开启。
                // 这里的 cpu.priv < PRIV_M 正确地实现了M模式对S/U模式的抢占，无论SIE是开还是关。
                if (cpu.priv < PRIV_M || (cpu.priv == PRIV_M && (mstatus & MSTATUS_MIE))) {
                    return interrupt_codes[i];
                }
            }
        }
    }

    // 没有可以立即处理的中断
    return INTR_EMPTY;
}

word_t isa_sret_callback() {
#ifdef CONFIG_ETRACE
  // 记录返回前的状态
  word_t old_priv = cpu.priv;
  word_t old_status = cpu.mstatus;
#endif

  // SRET指令：从S态异常返回
  
  // 1. 恢复之前的特权级
  // 从 sstatus.SPP 字段中读取陷阱发生前的特权级
  // sstatus 是 mstatus 的一个子集视图
  word_t sstatus = cpu.mstatus;  // sstatus 在 RISC-V 中实际上是 mstatus 的别名
  int prev_priv = (sstatus & MSTATUS_SPP) ? PRIV_S : PRIV_U;
  cpu.priv = prev_priv;

  // 2. 准备更新 sstatus 寄存器
  word_t new_sstatus = sstatus;

  // 3. 恢复S态中断使能位 (SIE = SPIE)
  if (new_sstatus & MSTATUS_SPIE) {
    new_sstatus |= MSTATUS_SIE;
  } else {
    new_sstatus &= ~MSTATUS_SIE;
  }

  // 4. 更新中断使能栈 (SPIE = 1)
  // RISC-V规范要求 SRET 指令必须将 SPIE 位置为 1
  new_sstatus |= MSTATUS_SPIE;

  // 5. 清除 SPP 字段（设置为U态）
  new_sstatus &= ~MSTATUS_SPP;

  // 6. 将更新后的值写回 mstatus 寄存器（因为 sstatus 是 mstatus 的别名）
  cpu.mstatus = new_sstatus;

  word_t return_pc = cpu.sepc;

#ifdef CONFIG_ETRACE
  // 记录返回信息并打印etrace
  etrace_set_exception_return(return_pc, old_priv, old_status);
  printf_etrace(1);
#endif

  // 7. 返回 sepc 的值
  return return_pc;
}

word_t isa_eret_callback() {
#ifdef CONFIG_ETRACE
  // 记录返回前的状态
  word_t old_priv = cpu.priv;
  word_t old_status = cpu.mstatus;
#endif

  // 1. 恢复之前的特权级
  // 从 mstatus.MPP 字段中读取陷阱发生前的特权级，并设置到CPU状态中
  int prev_priv = (cpu.mstatus & MSTATUS_MPP_MASK) >> 11;
  cpu.priv = prev_priv;

  // 2. 准备更新 mstatus 寄存器
  word_t new_mstatus = cpu.mstatus;

  // 3. 恢复全局中断使能位 (MIE = MPIE)
  // 将 MPIE 位的值复制到 MIE 位
  if (new_mstatus & MSTATUS_MPIE) {
    new_mstatus |= MSTATUS_MIE;
  } else {
    new_mstatus &= ~MSTATUS_MIE;
  }

  // 4. 更新中断使能栈 (MPIE = 1) - 这是关键修正点
  // RISC-V规范要求 MRET 指令必须将 MPIE 位置为 1
  new_mstatus |= MSTATUS_MPIE; // **[修正]** 原代码为 &= ~MSTATUS_MPIE; (清除)，现修正为 |= (设置)

  // 5. 清除 MPP 字段
  // 将 MPP 字段重置为最低权限（通常是 User Mode）
  new_mstatus &= ~MSTATUS_MPP_MASK;

  // 6. 将更新后的值写回 mstatus 寄存器
  cpu.mstatus = new_mstatus;

  word_t return_pc = cpu.mepc;

#ifdef CONFIG_ETRACE
  // 记录返回信息并打印etrace
  etrace_set_exception_return(return_pc, old_priv, old_status);
  printf_etrace(1);
#endif

  // 7. 返回 mepc 的值
  return return_pc;
}
