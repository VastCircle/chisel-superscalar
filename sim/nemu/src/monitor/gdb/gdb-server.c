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

#include <common.h>
#include <cpu/cpu.h>
#include <memory/paddr.h>
#include <isa.h>
#include <errno.h>  // 添加errno支持
#include "gdbstub.h"
#include "../local-include/reg.h"
#include "../local-include/csr.h"


static gdbstub_t gdbstub;
static bool gdb_enabled = false;
static int gdb_port = 1234;

// RISC-V 32位寄存器数量
#define RISCV32_REG_NUM 33  // 32个通用寄存器 + PC

// GDB Target Operations for NEMU
static gdb_action_t gdb_cont(void *args) {
    Log("GDB: Continue execution");
    cpu_exec(-1);  // 连续执行直到遇到断点或异常
    return ACT_RESUME;
}

static gdb_action_t gdb_stepi(void *args) {
    Log("GDB: Single step");
    cpu_exec(1);   // 执行一条指令
    return ACT_RESUME;
}

static size_t gdb_get_reg_bytes(int regno) {
    // 参照emu实现：始终返回8字节（即使RISC-V32只用4字节）
    return 4;
}

static int gdb_read_reg(void *args, int regno, void *value) {
    // 参照emu实现：使用memcpy和固定4字节读取
    if (regno > 32) {
        return EFAULT;  // 使用标准错误码
    }

    if (regno == 32) {
        // PC寄存器
        memcpy(value, &cpu.pc, 4);
        Log("GDB: Read PC = 0x%08x", cpu.pc);
    } else {
        // 通用寄存器 x0-x31
        memcpy(value, &cpu.gpr[regno], 4);
        Log("GDB: Read reg x%d = 0x%08x", regno, cpu.gpr[regno]);
    }
    
    return 0;  // 成功返回0
}

static int gdb_write_reg(void *args, int regno, void *value) {
    // 参照emu实现：使用memcpy
    if (regno > 32) {
        return EFAULT;  // 使用标准错误码
    }

    if (regno == 32) {
        // PC寄存器
        memcpy(&cpu.pc, value, 4);
        Log("GDB: Write PC = 0x%08x", cpu.pc);
    } else if (regno == 0) {
        // x0寄存器不能写入，但不返回错误（参照emu行为）
        Log("GDB: Attempt to write x0 register (ignored)");
    } else {
        // 通用寄存器 x1-x31
        memcpy(&cpu.gpr[regno], value, 4);
        Log("GDB: Write reg x%d = 0x%08x", regno, cpu.gpr[regno]);
    }
    
    return 0;  // 总是返回成功
}

static int gdb_read_mem(void *args, size_t addr, size_t len, void *val) {
    Log("GDB: Read memory vaddr=0x%08lx len=%lu", addr, len);
    
    // 检查MMU转换模式
    int mmu_check = isa_mmu_check(addr, len, MEM_TYPE_READ);
    paddr_t paddr;
    
    if (mmu_check == MMU_DIRECT) {
        // 直接映射模式
        paddr = addr;
    } else if (mmu_check == MMU_TRANSLATE) {
        // 需要页表转换
        paddr = isa_mmu_translate(addr, len, MEM_TYPE_READ);
        if (paddr == MEM_RET_PMP_FAIL || paddr == MEM_RET_PAGE_FAIL || paddr == MEM_RET_FAIL) {
            Log("GDB: Memory translation failed for vaddr=0x%08lx", addr);
            return EFAULT;
        }
    } else {
        Log("GDB: MMU check failed for vaddr=0x%08lx", addr);
        return EFAULT;
    }
    
    // 检查物理地址边界
    if (!in_pmem(paddr) || !in_pmem(paddr + len - 1)) {
        Log("GDB: Physical memory read out of bounds paddr=0x%08x", paddr);
        return EFAULT;
    }
    
    Log("GDB: Translated vaddr=0x%08lx -> paddr=0x%08x", addr, paddr);
    
    // 从NEMU物理内存中读取数据
    memcpy(val, guest_to_host(paddr), len);
    return 0;
}

static int gdb_write_mem(void *args, size_t addr, size_t len, void *val) {
    Log("GDB: Write memory vaddr=0x%08lx len=%lu", addr, len);
    
    // 检查MMU转换模式
    int mmu_check = isa_mmu_check(addr, len, MEM_TYPE_WRITE);
    paddr_t paddr;
    
    if (mmu_check == MMU_DIRECT) {
        // 直接映射模式
        paddr = addr;
    } else if (mmu_check == MMU_TRANSLATE) {
        // 需要页表转换
        paddr = isa_mmu_translate(addr, len, MEM_TYPE_WRITE);
        if (paddr == MEM_RET_PMP_FAIL || paddr == MEM_RET_PAGE_FAIL || paddr == MEM_RET_FAIL) {
            Log("GDB: Memory translation failed for vaddr=0x%08lx", addr);
            return EFAULT;
        }
    } else {
        Log("GDB: MMU check failed for vaddr=0x%08lx", addr);
        return EFAULT;
    }
    
    // 检查物理地址边界
    if (!in_pmem(paddr) || !in_pmem(paddr + len - 1)) {
        Log("GDB: Physical memory write out of bounds paddr=0x%08x", paddr);
        return EFAULT;
    }
    
    Log("GDB: Translated vaddr=0x%08lx -> paddr=0x%08x", addr, paddr);
    
    // 写入NEMU物理内存
    memcpy(guest_to_host(paddr), val, len);
    return 0;
}

static bool gdb_set_bp(void *args, size_t addr, bp_type_t type) {
    Log("GDB: Set breakpoint at 0x%08lx", addr);
    
    // 参照emu实现：检查断点类型
    if (type != BP_SOFTWARE) {
        Log("GDB: Unsupported breakpoint type %d", type);
        return false;
    }
    
    // 调用NEMU的断点设置功能
    extern bool add_breakpoint(vaddr_t addr);
    bool success = add_breakpoint(addr);
    Log("GDB: Breakpoint %s at 0x%08lx", success ? "set" : "failed", addr);
    return success;
}

static bool gdb_del_bp(void *args, size_t addr, bp_type_t type) {
    Log("GDB: Delete breakpoint at 0x%08lx", addr);
    
    // 参照emu实现：即使没有匹配的断点也返回true
    if (type != BP_SOFTWARE) {
        Log("GDB: Unsupported breakpoint type %d", type);
        return true;  // 不匹配的类型也返回true
    }
    
    // 调用NEMU的断点删除功能
    extern bool del_breakpoint(vaddr_t addr);
    bool success = del_breakpoint(addr);
    Log("GDB: Breakpoint %s at 0x%08lx", success ? "deleted" : "not found", addr);
    return true;  // 参照emu：总是返回true
}

static void gdb_on_interrupt(void *args) {
    Log("GDB: Received interrupt signal");
    nemu_state.state = NEMU_STOP;
}

static void gdb_set_cpu(void *args, int cpuid) {
    Log("GDB: Set CPU %d (NEMU is single core)", cpuid);
    // NEMU是单核，忽略此操作
}

static int gdb_get_cpu(void *args) {
    return 0;  // NEMU始终返回CPU 0
}

// GDB Target Operations结构体
static struct target_ops nemu_gdb_ops = {
    .cont = gdb_cont,
    .stepi = gdb_stepi,
    .get_reg_bytes = gdb_get_reg_bytes,
    .read_reg = gdb_read_reg,
    .write_reg = gdb_write_reg,
    .read_mem = gdb_read_mem,
    .write_mem = gdb_write_mem,
    .set_bp = gdb_set_bp,
    .del_bp = gdb_del_bp,
    .on_interrupt = gdb_on_interrupt,
    .set_cpu = gdb_set_cpu,
    .get_cpu = gdb_get_cpu,
};

// 初始化GDB服务器
bool init_gdb_server(int port) {
    gdb_port = port;
    
    printf("DEBUG: Initializing RISC-V32 GDB server on port %d...\n", port);
    
    // 参照emu实现的架构信息
    arch_info_t arch_info = {
        .target_desc = TARGET_RV32,  // RISC-V 32位架构描述
        .smp = 1,                    // 单核
        .reg_num = RISCV32_REG_NUM,  // 33个寄存器
   };
    
    // 使用简单的端口格式，参照emu
    char port_str[32];
    snprintf(port_str, sizeof(port_str), "127.0.0.1:%d", port);
    printf("DEBUG: Port string: %s\n", port_str);
    
    Log("Initializing RISC-V32 GDB server on %s", port_str);
    printf("DEBUG: About to call gdbstub_init...\n");
    fflush(stdout);
    
    bool success = gdbstub_init(&gdbstub, &nemu_gdb_ops, arch_info, port_str);
    
    printf("DEBUG: gdbstub_init returned: %s\n", success ? "true" : "false");
    fflush(stdout);
    
    if (success) {
        gdb_enabled = true;
        Log("RISC-V32 GDB server ready on port %d", port);
        Log("Connect with: riscv32-unknown-linux-gnu-gdb -ex 'target remote :%d'", port);
        printf("✓ GDB server ready on port %d\n", port);
    } else {
        Log("Failed to initialize GDB server on port %d", port);
        printf("✗ GDB server initialization failed\n");
    }
    
    return success;
}

// GDB服务器主循环
void gdb_server_mainloop() {
    if (!gdb_enabled) {
        Log("GDB server not enabled");
        return;
    }
    
    Log("Starting GDB server mainloop...");
    Log("Waiting for GDB connection on port %d", gdb_port);
    
    // while (nemu_state.state != NEMU_QUIT) {
        // printf("123\r\n");
        if (!gdbstub_run(&gdbstub, NULL)) {
            Log("GDB client disconnected");
        }
        
        // 检查NEMU状态
        // if (nemu_state.state == NEMU_ABORT) {
        //     Log("NEMU aborted, exiting GDB server");
        //     break;
        // }
    // }

    
    gdbstub_close(&gdbstub);
    Log("GDB server mainloop ended");
}

// 清理GDB服务器
void cleanup_gdb_server() {
    if (gdb_enabled) {
        gdbstub_close(&gdbstub);
        gdb_enabled = false;
        Log("GDB server cleaned up");
    }
}

// 检查GDB是否启用
bool is_gdb_enabled() {
    return gdb_enabled;
}
