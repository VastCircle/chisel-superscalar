# 后端测试指南

## 概述

本指南介绍如何绕过前端，直接测试后端功能。这对于后端开发和调试非常有用，无需实现完整的前端逻辑即可测试：

- 译码（Decode）
- 发射（Issue）
- 执行（Execute）
- 重排序缓冲（ROB）
- 提交（Commit）
- 寄存器文件（Register File）

## 架构说明

### 测试模块组成

```
BackendTestTop
├── SimpleInstructionProvider  # 自动生成测试指令
└── BackendTestHarness          # 指令注入 + 后端
    └── Backend                 # 你的后端实现
```

### 工作原理

1. **SimpleInstructionProvider**: 自动生成一系列 RISC-V 指令
2. **BackendTestHarness**: 将指令注入到队列中，然后提供给后端
3. **Backend**: 执行指令并提交结果

这样就完全绕过了：
- 指令缓存（ICache）
- 取指（Fetch）
- 分支预测（Branch Prediction）
- 前端流水线

## 快速开始

### 方法 1：使用自动测试（推荐）

```bash
# 运行完整测试
./test_backend.sh
```

这会：
1. 生成 Verilog
2. 编译 Verilator 仿真
3. 运行测试并显示结果

### 方法 2：手动步骤

```bash
# 1. 生成 Verilog
mill superscalar.runMain superscalar.backend.GenerateBackendTest

# 2. 编译 Verilator 仿真
cd sim
verilator --cc --exe --build -j 0 \
    --top-module BackendTestTop \
    -Wno-fatal -Wno-WIDTH -Wno-UNUSED \
    -CFLAGS "-std=c++17 -O2" \
    -Mdir build/backend_test \
    -o backend_test \
    ../generated/BackendTestTop.sv \
    csrc/backend_test.cpp
cd ..

# 3. 运行测试
./sim/build/backend_test
```

## 测试输出

运行测试后，你会看到类似这样的输出：

```
========================================
后端测试开始
========================================

等待指令提交...
Cycle | Commit | PC       | Inst     
------|--------|----------|----------
   15 |    0    | 0x80000000 | 0x00a00093
   15 |    1    | 0x80000004 | 0x01400113
   16 |    0    | 0x80000008 | 0x002081b3
   17 |    0    | 0x8000000c | 0x40118233
   18 |    0    | 0x80000010 | 0x0020c2b3
...

========================================
✓ 测试完成！
总周期数: 50
提交指令数: 16
IPC: 0.32
========================================
```

### 输出说明

- **Cycle**: 周期数
- **Commit**: 提交端口号（0 或 1，取决于 commitWidth）
- **PC**: 指令的程序计数器
- **Inst**: 指令编码
- **IPC**: 每周期提交的指令数（越高越好）

## 测试的指令序列

`SimpleInstructionProvider` 生成以下测试指令：

```assembly
# 基本 ALU 操作
addi x1, x0, 10      # x1 = 10
addi x2, x0, 20      # x2 = 20
add  x3, x1, x2      # x3 = 30
sub  x4, x3, x1      # x4 = 20
xor  x5, x1, x2      # x5 = x1 ^ x2
or   x6, x1, x2      # x6 = x1 | x2
and  x7, x1, x2      # x7 = x1 & x2

# 更多测试
addi x8, x0, 1       # x8 = 1
addi x9, x0, 2       # x9 = 2
add  x10, x8, x9     # x10 = 3
addi x11, x10, 5     # x11 = 8
sub  x12, x11, x8    # x12 = 7
xor  x13, x12, x11   # x13 = 15
or   x14, x13, x10   # x14 = 15
and  x15, x14, x11   # x15 = 8
addi x16, x0, 100    # x16 = 100
```

## 自定义测试

### 修改测试指令

编辑 `src/main/scala/superscalar/backend/BackendTestHarness.scala` 中的 `SimpleInstructionProvider`:

```scala
// 在 MuxLookup 中添加你的指令
io.injectInsts(i) := MuxLookup(idx, 0x00000013.U)(Seq(
  0.U -> 0x00A00093.U,  // addi x1, x0, 10
  1.U -> 0x01400113.U,  // addi x2, x0, 20
  2.U -> 0x002081B3.U,  // add x3, x1, x2
  // 添加更多指令...
))
```

### 手动注入指令

如果你想完全控制注入的指令，可以直接使用 `BackendTestHarness`:

```scala
val harness = Module(new BackendTestHarness)

// 手动注入单条指令
harness.io.injectEn := true.B
harness.io.injectValid(0) := true.B
harness.io.injectPCs(0) := 0x80000000.U
harness.io.injectInsts(0) := 0x00A00093.U  // addi x1, x0, 10

// 其他端口置为无效
for (i <- 1 until config.fetchWidth) {
  harness.io.injectValid(i) := false.B
}
```

## 调试技巧

### 1. 查看提交信息

```cpp
// 在 backend_test.cpp 中添加更多调试信息
std::cout << "Commit Valid: " << top->io_debug_commitValid << std::endl;
std::cout << "Commit PC[0]: 0x" << std::hex << top->io_debug_commitPC_0 << std::endl;
```

### 2. 检查后端是否卡住

如果测试超时，可能是：
- ROB 满了无法提交
- 执行单元卡住
- 寄存器依赖死锁

在 C++ 中添加超时检测：

```cpp
if (cycles > max_cycles) {
    std::cout << "警告：后端可能卡住了！" << std::endl;
    std::cout << "busy: " << top->io_busy << std::endl;
    break;
}
```

### 3. 波形调试

添加波形输出：

```cpp
// 在 backend_test.cpp 中
#include <verilated_vcd_c.h>

VerilatedVcdC* tfp = new VerilatedVcdC;
top->trace(tfp, 99);
tfp->open("backend_test.vcd");

// 在 tick() 中
tfp->dump(time);

// 最后
tfp->close();
```

然后用 GTKWave 查看：
```bash
gtkwave backend_test.vcd
```

## 测试覆盖

当前测试覆盖：
- ✅ ALU 指令（ADD, SUB, XOR, OR, AND）
- ✅ 立即数指令（ADDI）
- ✅ 多指令并行发射
- ✅ 寄存器依赖
- ❌ 分支指令（需要前端支持）
- ❌ 内存访问（LD/ST）
- ❌ 异常处理

## 下一步

1. **添加更多指令类型**: 修改 `SimpleInstructionProvider` 添加 LOAD/STORE 等
2. **添加内存测试**: 连接真实的内存模型测试 LSU
3. **压力测试**: 增加指令数量，测试 ROB 满、资源冲突等边界情况
4. **性能分析**: 收集 IPC、ROB 占用率等性能指标

## 文件列表

- `src/main/scala/superscalar/backend/BackendTestHarness.scala` - 测试模块
- `src/main/scala/superscalar/backend/GenerateBackendTest.scala` - Verilog 生成器
- `sim/csrc/backend_test.cpp` - C++ 测试程序
- `test_backend.sh` - 自动化测试脚本

## 常见问题

### Q: 为什么要绕过前端？

A: 前端包含复杂的取指、分支预测、缓存逻辑。绕过前端可以让你专注于后端开发，减少调试难度。

### Q: 这个测试能代替完整的系统测试吗？

A: 不能。这只是单元测试，用于验证后端基本功能。最终还需要完整的系统测试（前端+后端）。

### Q: 如何测试分支指令？

A: 分支指令需要前端的分支预测器配合。可以在 `BackendTestHarness` 中模拟分支预测结果。

### Q: IPC 为什么这么低？

A: 可能的原因：
- 指令依赖太多，无法并行
- 执行单元数量不足
- ROB/Issue Queue 太小
- 后端设计有瓶颈

通过添加更多调试信息来定位瓶颈。

## 相关文档

- [Mill 构建指南](MILL_BUILD_GUIDE.md)
- [前端测试指南](../test_frontend.sh)
- [完整系统仿真](../sim/Makefile)

