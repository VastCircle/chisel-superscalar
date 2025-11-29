// 后端测试程序：绕过前端，直接测试后端功能

#include <verilated.h>
#include "VBackendTestTop.h"
#include <iostream>
#include <iomanip>

class BackendTestBench {
private:
    VBackendTestTop* top;
    uint64_t time;
    
public:
    BackendTestBench() {
        top = new VBackendTestTop;
        time = 0;
    }
    
    ~BackendTestBench() {
        delete top;
    }
    
    void reset(int cycles = 5) {
        top->reset = 1;
        for (int i = 0; i < cycles; i++) {
            tick();
        }
        top->reset = 0;
    }
    
    void tick() {
        // 上升沿
        top->clock = 0;
        top->eval();
        time++;
        
        // 下降沿
        top->clock = 1;
        top->eval();
        time++;
    }
    
    void run(int max_cycles = 1000) {
        std::cout << "========================================" << std::endl;
        std::cout << "后端测试开始" << std::endl;
        std::cout << "========================================" << std::endl;
        
        // 复位
        reset(5);
        
        // 启动测试
        top->io_start = 1;
        tick();
        top->io_start = 0;
        
        // 运行直到完成
        int cycles = 0;
        int commits = 0;
        
        std::cout << "\n等待指令提交..." << std::endl;
        std::cout << "Cycle | Commit | PC       | Inst     " << std::endl;
        std::cout << "------|--------|----------|----------" << std::endl;
        
        while (cycles < max_cycles && !top->io_done) {
            tick();
            cycles++;
            
            // 检查提交
            for (int i = 0; i < 2; i++) {  // commitWidth = 2
                bool valid = (top->io_debug_commitValid >> i) & 1;
                if (valid) {
                    uint64_t pc = (i == 0) ? top->io_debug_commitPC_0 : top->io_debug_commitPC_1;
                    uint32_t inst = (i == 0) ? top->io_debug_commitInst_0 : top->io_debug_commitInst_1;
                    
                    std::cout << std::setw(5) << cycles << " | "
                             << "   " << i << "    | "
                             << "0x" << std::hex << std::setw(8) << std::setfill('0') << pc << " | "
                             << "0x" << std::hex << std::setw(8) << std::setfill('0') << inst
                             << std::dec << std::setfill(' ') << std::endl;
                    
                    commits++;
                }
            }
        }
        
        std::cout << "\n========================================" << std::endl;
        if (top->io_done) {
            std::cout << "✓ 测试完成！" << std::endl;
        } else {
            std::cout << "✗ 测试超时（可能后端卡住了）" << std::endl;
        }
        std::cout << "总周期数: " << cycles << std::endl;
        std::cout << "提交指令数: " << commits << std::endl;
        std::cout << "IPC: " << (double)commits / cycles << std::endl;
        std::cout << "========================================" << std::endl;
    }
};

int main(int argc, char** argv) {
    Verilated::commandArgs(argc, argv);
    
    BackendTestBench bench;
    bench.run(2000);
    
    return 0;
}

