/**
 * 前端测试 - NEMU 风格的模块化 C 后端
 * 
 * 这个版本使用模块化的设计，参照 NEMU 架构：
 * - cpu.c/h: CPU 状态管理
 * - decode.c/h: 指令解码
 * - exec.c/h: 指令执行
 * - memory.c/h: 内存管理
 */

#include <verilated.h>
#include <verilated_vcd_c.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

// 包含生成的 Verilog 头文件
#include "VFrontendTopForCppTest.h"

// 包含后端模块
extern "C" {
#include "backend/cpu.h"
#include "backend/decode.h"
#include "backend/exec.h"
#include "backend/memory.h"
}

// 测试台结构
typedef struct {
    VFrontendTopForCppTest* dut;
    VerilatedContext* contextp;
    VerilatedVcdC* tfp;
    uint64_t sim_time;
    bool wave_enabled;
    
    uint64_t expected_pc;
    bool need_redirect;
    uint64_t redirect_target;
    uint32_t redirect_ftq_idx;
    uint32_t redirect_cfi_idx;
    
} testbench_t;

// 时钟周期
static void tick(testbench_t* tb) {
    tb->dut->clock = 0;
    tb->dut->eval();
    if (tb->wave_enabled && tb->tfp) tb->tfp->dump(tb->sim_time);
    tb->sim_time++;
    
    tb->dut->clock = 1;
    tb->dut->eval();
    if (tb->wave_enabled && tb->tfp) tb->tfp->dump(tb->sim_time);
    tb->sim_time++;
    
    tb->contextp->timeInc(1);
    cpu.stats.cycle_count++;
}

static void tickhelf(testbench_t* tb, bool clk) {
    if (clk == 0) {

        tb->dut->clock = 0;
        tb->dut->eval();
        if (tb->wave_enabled && tb->tfp) tb->tfp->dump(tb->sim_time);
        tb->sim_time++;

    }

    if (clk == 1) {
        tb->dut->clock = 1;
        tb->dut->eval();
        if (tb->wave_enabled && tb->tfp) tb->tfp->dump(tb->sim_time);
        tb->sim_time++;
        
        tb->contextp->timeInc(1);
        cpu.stats.cycle_count++;
    }
}

// 复位
static void reset(testbench_t* tb, int cycles) {
    tb->dut->reset = 1;
    for (int i = 0; i < cycles; i++) {
        tick(tb);
    }
    tb->dut->reset = 0;
    printf("✓ 复位完成\n");
}

// 主测试函数
static void run_test(testbench_t* tb, int max_cycles) {
    printf("\n========================================\n");
    printf("  前端测试 - NEMU 风格模块化后端\n");
    printf("========================================\n\n");
    
    reset(tb, 10);

    // 初始化前端
    tb->dut->io_init_pc = RESET_VECTOR;
    tb->dut->io_start = 1;
    tick(tb);
    tb->dut->io_start = 0;
    
    tb->expected_pc = RESET_VECTOR;
    
    printf("Cycle | Lane | Valid | PC       | Instruction | Disasm              | Pred | Actual | Status\n");
    printf("------|------|-------|----------|-------------|---------------------|------|--------|--------\n");
    
    for (int cycle = 0; cycle < max_cycles; cycle++) {


        // 后端总是准备好
        tb->dut->io_backendReady = 1;
        
        tick(tb);
        
        // 在时钟上升沿之后设置重定向信号，确保在下一个周期的上升沿被采样
        if (tb->need_redirect) {
            tb->dut->io_redirect_valid = 1;
            tb->dut->io_redirect_target = tb->redirect_target;
            tb->dut->io_redirect_ftq_ptr_value = tb->redirect_ftq_idx;
            tb->dut->io_redirect_ftq_ptr_flag = 0;
            tb->dut->io_redirect_cfi_idx = tb->redirect_cfi_idx;
            tb->expected_pc = tb->redirect_target;
            tb->need_redirect = false;
            cpu.stats.redirect_count++;
            
            printf("%5d | REDIRECT to 0x%08lx\n", cycle, tb->redirect_target);
        } else {
            tb->dut->io_redirect_valid = 0;
        }
        
        // 处理每个lane的指令
        for (int lane = 0; lane < 4; lane++) {
            if (tb->need_redirect) {
                // 如果需要重定向，跳过后续指令处理
                break;
            }
            
            bool valid = false;
            uint64_t pc = 0;
            uint32_t inst = 0;
            bool pred_taken = false;
            uint64_t pred_target = 0;
            uint32_t ftq_idx = 0;
            
            // 根据lane获取对应的信号
            switch (lane) {
                case 0:
                    valid = tb->dut->io_to_backend_bits_0_valid;
                    pc = tb->dut->io_to_backend_bits_0_pc;
                    inst = tb->dut->io_to_backend_bits_0_inst;
                    pred_taken = tb->dut->io_to_backend_bits_0_pred_taken;
                    pred_target = tb->dut->io_to_backend_bits_0_pred_target;
                    ftq_idx = tb->dut->io_to_backend_bits_0_ftq_idx;
                    break;
                case 1:
                    valid = tb->dut->io_to_backend_bits_1_valid;
                    pc = tb->dut->io_to_backend_bits_1_pc;
                    inst = tb->dut->io_to_backend_bits_1_inst;
                    pred_taken = tb->dut->io_to_backend_bits_1_pred_taken;
                    pred_target = tb->dut->io_to_backend_bits_1_pred_target;
                    ftq_idx = tb->dut->io_to_backend_bits_1_ftq_idx;
                    break;
                case 2:
                    valid = tb->dut->io_to_backend_bits_2_valid;
                    pc = tb->dut->io_to_backend_bits_2_pc;
                    inst = tb->dut->io_to_backend_bits_2_inst;
                    pred_taken = tb->dut->io_to_backend_bits_2_pred_taken;
                    pred_target = tb->dut->io_to_backend_bits_2_pred_target;
                    ftq_idx = tb->dut->io_to_backend_bits_2_ftq_idx;
                    break;
                case 3:
                    valid = tb->dut->io_to_backend_bits_3_valid;
                    pc = tb->dut->io_to_backend_bits_3_pc;
                    inst = tb->dut->io_to_backend_bits_3_inst;
                    pred_taken = tb->dut->io_to_backend_bits_3_pred_taken;
                    pred_target = tb->dut->io_to_backend_bits_3_pred_target;
                    ftq_idx = tb->dut->io_to_backend_bits_3_ftq_idx;
                    break;
            }
            
            if (valid && inst != 0) {

                // 执行指令
                exec_result_t result = execute_instruction(pc, inst, pred_taken, pred_target);
                
                // 解码指令用于显示
                decoded_inst_t dec = decode_instruction(inst);
                disasm_instruction(&dec, pc);
                
                // 打印结果
                printf("%5d | %4d | %5s | 0x%08lx | 0x%08x | %-19s | %4c | ", 
                       cycle, lane, "Y", pc, inst, dec.disasm, pred_taken ? 'T' : 'N');
                
                if (result.is_branch) {
                    printf("%6c | ", result.branch_taken ? 'T' : 'N');
                    if (result.need_redirect) {
                        printf("✗ %s", result.error_msg);
                    } else {
                        printf("✓");
                    }
                } else {
                    printf("%6s | ✓", "-");
                }
                printf("\n");
                
                // 检查 PC 连续性
                if (pc != tb->expected_pc) {
                    printf("      ⚠ PC 不连续: 期望 0x%lx 实际 0x%lx\n", tb->expected_pc, pc);
                }
                
                // 更新期望的下一个 PC
                tb->expected_pc = result.next_pc;
                
                // 如果需要重定向，立即停止处理后续指令
                if (result.need_redirect) {
                    tb->need_redirect = true;
                    tb->redirect_target = result.next_pc;
                    tb->redirect_ftq_idx = ftq_idx;
                    tb->redirect_cfi_idx = lane;  // cfi_idx 是当前指令在 fetch block 中的位置
                    cpu.stats.redirect_count++;
                    
                    printf("🔄 分支预测错误，触发重定向到 0x%lx，停止执行后续指令\n", result.next_pc);
                    
                    // 立即跳出循环，不再处理同一周期的后续指令
                    break;
                }

                
                // 更新提交统计
                if (result.need_commit) {
                    cpu.stats.commit_count++;
                }
            }
        }
        
        // 达到一定指令数后停止
        if (cpu.stats.inst_count >= 200) {
            printf("\n✓ 已执行 %lu 条指令，测试完成\n", cpu.stats.inst_count);
            break;
        }
    }
    
    print_cpu_state();
}

int main(int argc, char** argv) {
    Verilated::commandArgs(argc, argv);
    
    // 解析命令行参数
    bool enable_wave = false;
    const char* bin_file = NULL;
    uint64_t load_addr = RESET_VECTOR;
    
    for (int i = 1; i < argc; i++) {
        if (strcmp(argv[i], "-w") == 0 || strcmp(argv[i], "--wave") == 0) {
            enable_wave = true;
        } else if (strcmp(argv[i], "-f") == 0 || strcmp(argv[i], "--file") == 0) {
            if (i + 1 < argc) {
                bin_file = argv[++i];
            } else {
                printf("错误：-f/--file 需要指定文件名\n");
                return 1;
            }
        } else if (strcmp(argv[i], "-a") == 0 || strcmp(argv[i], "--addr") == 0) {
            if (i + 1 < argc) {
                load_addr = strtoull(argv[++i], NULL, 0);
                i++;
            } else {
                printf("错误：-a/--addr 需要指定地址\n");
                return 1;
            }
        } else if (strcmp(argv[i], "-h") == 0 || strcmp(argv[i], "--help") == 0) {
            printf("用法: %s [选项]\n", argv[0]);
            printf("选项:\n");
            printf("  -w, --wave          启用波形输出\n");
            printf("  -f, --file <file>   加载bin文件\n");
            printf("  -a, --addr <addr>   指定加载地址（默认：0x80000000）\n");
            printf("  -h, --help          显示此帮助信息\n");
            return 0;
        }
    }
    
    // 初始化后端模块
    init_cpu();
    init_memory();
    
    // 如果指定了bin文件，加载它
    if (bin_file) {
        int bytes = load_binary_file(bin_file, load_addr);
        if (bytes < 0) {
            printf("错误：无法加载文件 %s\n", bin_file);
            return 1;
        }
    }
    
    // 创建测试台
    testbench_t tb = {0};
    tb.wave_enabled = enable_wave;
    tb.expected_pc = RESET_VECTOR;
    
    tb.contextp = new VerilatedContext;
    tb.contextp->traceEverOn(true);
    tb.dut = new VFrontendTopForCppTest(tb.contextp);
    
    if (enable_wave) {
        tb.tfp = new VerilatedVcdC;
        tb.dut->trace(tb.tfp, 99);
        tb.tfp->open("frontend_nemu_backend.vcd");
        printf("✓ 波形跟踪已启用: frontend_nemu_backend.vcd\n");
    }
    
    // 运行测试
    run_test(&tb, 10000);
    
    // 清理
    if (tb.tfp) {
        tb.tfp->close();
        delete tb.tfp;
    }
    delete tb.dut;
    delete tb.contextp;
    
    cleanup_memory();
    
    printf("\n========================================\n");
    printf("测试完成！\n");
    
    return 0;
}
