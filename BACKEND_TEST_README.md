# 后端测试 - 快速入门

## 🎯 目的

在不实现完整前端的情况下，直接测试后端功能（译码、发射、执行、ROB、提交）。

## ⚡ 快速开始

```bash
# 一键运行测试
./test_backend.sh
```

## 📦 包含什么

- **BackendTestHarness**: 指令注入模块，绕过前端
- **SimpleInstructionProvider**: 自动生成 16 条测试指令
- **BackendTestTop**: 完整测试顶层（Provider + Harness + Backend）

## 🔧 测试的指令

```assembly
addi x1, x0, 10      # x1 = 10
addi x2, x0, 20      # x2 = 20
add  x3, x1, x2      # x3 = 30
sub  x4, x3, x1      # x4 = 20
xor  x5, x1, x2      # 位运算
or   x6, x1, x2
and  x7, x1, x2
... (共 16 条)
```

## 📊 输出示例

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

========================================
✓ 测试完成！
总周期数: 50
提交指令数: 16
IPC: 0.32
========================================
```

## 🎮 手动步骤

```bash
# 1. 生成 Verilog
mill superscalar.runMain superscalar.backend.GenerateBackendTest

# 2. 编译仿真
cd sim
verilator --cc --exe --build -j 0 \
    --top-module BackendTestTop \
    -Wno-fatal -Wno-WIDTH -Wno-UNUSED \
    -CFLAGS "-std=c++17 -O2" \
    -Mdir build/backend_test \
    -o backend_test \
    ../generated/BackendTestTop.sv \
    csrc/backend_test.cpp

# 3. 运行
./build/backend_test
```

## 📝 自定义测试

编辑 `src/main/scala/superscalar/backend/BackendTestHarness.scala`:

```scala
// 修改测试指令
io.injectInsts(i) := MuxLookup(idx, 0x00000013.U)(Seq(
  0.U -> 0x你的指令.U,
  1.U -> 0x你的指令.U,
  // ...
))
```

## 🐛 调试技巧

### 查看波形

在 `sim/csrc/backend_test.cpp` 中添加：

```cpp
#include <verilated_vcd_c.h>

VerilatedVcdC* tfp = new VerilatedVcdC;
top->trace(tfp, 99);
tfp->open("backend_test.vcd");
// ... 在 tick() 中调用 tfp->dump(time)
```

### 检查卡住原因

- ROB 是否满了？
- 执行单元是否空闲？
- 是否有寄存器依赖死锁？

添加更多 printf 到 C++ 代码中查看内部状态。

## ✅ 测试覆盖

- ✅ ALU 指令 (ADD, SUB, XOR, OR, AND)
- ✅ 立即数指令 (ADDI)
- ✅ 寄存器依赖
- ✅ 多指令并行
- ❌ 分支指令 (需要前端)
- ❌ 内存指令 (LOAD/STORE)
- ❌ 异常处理

## 📚 详细文档

查看 `doc/BACKEND_TEST_GUIDE.md` 获取完整文档。

## 🎯 优势

- **快速迭代**: 无需前端即可测试后端
- **隔离问题**: 专注于后端逻辑
- **易于调试**: 指令序列可控
- **性能分析**: 直接测量 IPC

## 🔄 下一步

1. 后端基本功能调通后，再集成前端
2. 添加 LOAD/STORE 测试
3. 添加分支指令测试
4. 完整系统测试

