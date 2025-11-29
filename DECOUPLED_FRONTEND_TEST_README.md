# 解耦式前端测试 - 快速入门

## 🎯 目的

全面测试解耦式前端的正确性和性能，验证：
- BPU (分支预测单元) 正常工作
- FTQ (取指目标队列) 正确缓冲和管理
- IFU (指令取指单元) 正常取指
- 整个流水线协调运作
- 重定向机制正常

## ⚡ 快速开始

```bash
# 一键运行所有测试
./test_decoupled_frontend.sh
```

## 📦 测试内容

### 测试阶段

1. **Test1: Basic (基本取指)**
   - 连续取指 50 个周期
   - 验证 BPU 产生预测
   - 验证 IFU 正常取指
   - 检查至少取到 10 条指令

2. **Test2: Backpressure (背压测试)**
   - 后端间歇性准备好（每 8 个周期接收一次）
   - 验证 FTQ 正确缓冲
   - 确认 BPU 不被阻塞
   - 检查 FTQ 条目积累

3. **Test3: Redirect (重定向测试)**
   - 注入重定向到不同 PC
   - 验证 FTQ 清空
   - 验证从新 PC 重新开始预测
   - 检查恢复正确性

### 测试程序

使用内置的 16 条 RISC-V 指令：

```assembly
0x80000000: addi x1, x0, 10    # x1 = 10
0x80000004: addi x2, x0, 20    # x2 = 20
0x80000008: add  x3, x1, x2    # x3 = 30
0x8000000C: sub  x4, x3, x1    # x4 = 20
0x80000010: xor  x5, x1, x2    # 位运算
0x80000014: or   x6, x1, x2
0x80000018: and  x7, x1, x2
0x8000001C: addi x8, x0, 1     # x8 = 1
0x80000020: addi x9, x0, 2     # x9 = 2
0x80000024: add  x10, x8, x9   # x10 = 3
0x80000028: addi x11, x10, 5   # x11 = 8
0x8000002C: sub  x12, x11, x8  # x12 = 7
0x80000030: xor  x13, x12, x11 # x13 = 15
0x80000034: or   x14, x13, x10 # x14 = 15
0x80000038: and  x15, x14, x11 # x15 = 8
0x8000003C: addi x16, x0, 100  # x16 = 100
```

## 📊 输出示例

```
=========================================
解耦式前端测试
=========================================

运行测试...
Cycle | Phase            | FTQ | IFU  | Fetched | BPU Pred
------|------------------|-----|------|---------|----------
    1 | Test1:Basic      |   0 |    0 |       0 |        0
   20 | Test1:Basic      |   8 |    5 |      10 |       15
   50 | Test2:Backpressure|  12 |    8 |      20 |       30
   70 | Test2:Backpressure|  16 |   10 |      25 |       40
  100 | Test3:Redirect   |   8 |   12 |      35 |       50

=========================================
✓ 所有测试通过！

--- 统计信息 ---
总周期数: 150
取到的指令数: 45
平均每周期取指数: 0.300
BPU 预测次数: 60
BTB 命中次数: 5
IFU 取指次数: 20
ICache 命中次数: 20
错误数: 0

--- 取到的指令（前 20 条）---
Cycle | PC       | Instruction
------|----------|------------
   15 | 0x80000000 | 0x00a00093
   15 | 0x80000004 | 0x01400113
   16 | 0x80000008 | 0x002081b3
   ...

--- 详细分析 ---
✓ 取指连续，无跳转
唯一 PC 数量: 16
重复取指: 29 次

性能指标:
  - IPC (Instructions Per Cycle): 0.300
  ⚠ 取指带宽偏低，可能有瓶颈
=========================================
```

## 🔍 关键指标

### 1. FTQ 状态
- **numValid**: FTQ 中有效条目数
- **allocPtr**: BPU 分配指针
- **ifuPtr**: IFU 取指指针
- 正常情况下：`0 < numValid < ftqSize`

### 2. 取指效率
- **IPC**: 每周期取指数
  - ≥ 1.5: 优秀
  - 1.0 ~ 1.5: 良好
  - 0.5 ~ 1.0: 一般
  - < 0.5: 存在问题

### 3. 预测器效率
- **BPU 预测次数**: 应该远大于 IFU 取指次数
- **BTB 命中率**: BTB 命中 / BPU 预测
- FTQ 不满时，BPU 应该持续预测

## 🎮 手动步骤

```bash
# 1. 生成 Verilog
mill superscalar.runMain superscalar.frontend.GenerateDecoupledFrontendTest

# 2. 编译仿真
cd sim
verilator --cc --exe --build -j 0 \
    --top-module DecoupledFrontendAutoTest \
    -Wno-fatal -Wno-WIDTH -Wno-UNUSED \
    -CFLAGS "-std=c++17 -O2" \
    -Mdir build/decoupled_frontend_test \
    -o decoupled_frontend_test \
    ../generated/DecoupledFrontendAutoTest.sv \
    csrc/decoupled_frontend_test.cpp

# 3. 运行
./build/decoupled_frontend_test
```

## 🐛 调试技巧

### 1. 查看 FTQ 状态

如果 FTQ 总是满的：
- BPU 预测太快，IFU 跟不上
- 考虑增大 FTQ 大小
- 检查 IFU 是否被 ICache miss 阻塞

如果 FTQ 总是空的：
- BPU 没有正常工作
- 检查 BPU Driver 是否正常运行
- 检查 BPU 预测结果是否正确

### 2. 查看取指效率

如果 IPC 很低：
- 检查后端是否总是不准备好
- 检查 FTQ 是否频繁满
- 检查 ICache miss 率

### 3. 重定向测试

重定向后应该看到：
- FTQ 条目数突然减少
- PC 跳转到新位置
- IFU 从新 PC 开始取指

## 📝 性能调优建议

### 1. FTQ 大小

如果测试显示 FTQ 经常满：
```scala
implicit val config = SuperscalarConfig(
  ftqSize = 64  // 从 32 增加到 64
)
```

### 2. BPU 预测器

增加预测器容量：
```scala
// 在 BPU.scala 中
val bhtSize = 512  // 从 256 增加到 512
val btbSize = 256  // 从 128 增加到 256
```

### 3. ICache 性能

如果 ICache miss 率高，考虑：
- 增大 ICache 容量
- 使用多路组相联
- 添加预取

## ✅ 验证要点

- [ ] BPU 能正常产生预测
- [ ] FTQ 能正确缓冲预测结果
- [ ] IFU 能从 FTQ 取出目标并取指
- [ ] 后端背压时 BPU 继续工作
- [ ] 重定向时正确清空并恢复
- [ ] 取指效率达到预期
- [ ] 无死锁或卡死

## 🔄 下一步

1. **集成到完整系统**: 连接真实的后端
2. **添加分支指令测试**: 测试分支预测准确性
3. **压力测试**: 更长的程序，更复杂的控制流
4. **性能分析**: 对比不同配置的性能
5. **添加波形输出**: 使用 GTKWave 查看详细时序

## 📚 相关文档

- [解耦式前端设计指南](doc/DECOUPLED_FRONTEND_GUIDE.md) - 详细架构说明
- [后端测试指南](doc/BACKEND_TEST_GUIDE.md) - 后端单独测试
- [Mill 构建指南](doc/MILL_BUILD_GUIDE.md) - 构建系统说明

## 💡 提示

- 如果测试失败，查看 `io_debug_errors` 了解错误数量
- 使用 `testTop_io_debug_*` 信号查看内部状态
- 可以修改 `DecoupledFrontendAutoTest.scala` 中的测试参数
- C++ 代码在 `sim/csrc/decoupled_frontend_test.cpp` 中可以添加更多分析


