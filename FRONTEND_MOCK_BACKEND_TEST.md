# 前端测试 - C++ 模拟后端方案

## 📋 概述

这个方案允许你在后端未完成的情况下，使用 C++ 编写的模拟后端来测试前端功能。

**核心思想：** 前端用 Chisel 实现（你已有的），后端用 C++ 模拟（简单的指令消费者），通过 Verilator 连接两者。

## 🎯 测试目标

- ✅ 验证 BPU 分支预测功能
- ✅ 验证 FTQ 缓冲和管理
- ✅ 验证 IFU 取指流程
- ✅ 验证 ICache 访问
- ✅ 验证 IBuffer 缓冲
- ✅ 测试后端背压场景
- ✅ 测试重定向机制
- ✅ 统计性能指标（IPC、命中率等）

## 🏗️ 架构

```
┌─────────────────────────────────────────────────────┐
│                 Chisel 前端                          │
│  ┌─────┐   ┌─────┐   ┌─────┐   ┌────────┐   ┌──────┐│
│  │ BPU │──▶│ FTQ │──▶│ IFU │──▶│ ICache │──▶│IBuffer││
│  └─────┘   └─────┘   └─────┘   └────────┘   └──────┘│
│                                                  │    │
└──────────────────────────────────────────────────┼────┘
                                                   │
                                    Decoupled 接口 │
                                                   ▼
┌──────────────────────────────────────────────────────┐
│              C++ 模拟后端 (Verilator)                 │
│  ┌──────────────────────────────────────────────┐   │
│  │  MockBackend                                  │   │
│  │  - 接收指令                                    │   │
│  │  - 模拟背压                                    │   │
│  │  - 触发重定向                                  │   │
│  │  - 统计分析                                    │   │
│  └──────────────────────────────────────────────┘   │
└──────────────────────────────────────────────────────┘
```

## 🚀 快速开始

### 1. 一键运行

```bash
chmod +x test_frontend_with_mock_backend.sh
./test_frontend_with_mock_backend.sh
```

### 2. 不同测试模式

```bash
# 基本测试
./test_frontend_with_mock_backend.sh

# 背压测试（模拟后端不总是准备好）
./test_frontend_with_mock_backend.sh -b

# 重定向测试（模拟分支预测错误）
./test_frontend_with_mock_backend.sh -r

# 生成波形文件
./test_frontend_with_mock_backend.sh -w

# 组合测试
./test_frontend_with_mock_backend.sh -b -r -w

# 指定接收指令数
./test_frontend_with_mock_backend.sh -n 500
```

## 📝 文件说明

### Scala 文件

**`FrontendTopForTest.scala`** - 前端测试顶层模块
- 包含完整的前端流水线（BPU, FTQ, IFU, ICache, IBuffer）
- 提供简化的接口给 C++ 后端
- 包含简单的指令内存模拟
- 提供丰富的调试信号

### C++ 文件

**`frontend_with_mock_backend.cpp`** - C++ 模拟后端
- `MockBackend` 类：模拟后端行为
  - 接收和验证指令
  - 模拟背压场景
  - 触发重定向
  - 统计性能指标
- `FrontendTestBench` 类：测试台
  - 管理 Verilator 仿真
  - 连接前端和模拟后端
  - 生成测试报告

### 脚本文件

**`test_frontend_with_mock_backend.sh`** - 自动化测试脚本
- 生成 Verilog
- 编译 Verilator 仿真
- 运行测试
- 显示结果

## 🔧 详细步骤

### 步骤 1: 生成 Verilog

```bash
mill superscalar.runMain superscalar.frontend.GenerateFrontendTopForTest
```

这会生成 `generated/FrontendTopForTest.sv`

### 步骤 2: 编译 Verilator 仿真

```bash
cd sim
verilator --cc --exe --build -j 0 \
    --top-module FrontendTopForTest \
    -Wno-fatal -Wno-WIDTH -Wno-UNUSED \
    -CFLAGS "-std=c++17 -O2" \
    -Mdir build/frontend_mock_backend \
    -o frontend_mock_backend \
    ../generated/FrontendTopForTest.sv \
    csrc/frontend_with_mock_backend.cpp
```

### 步骤 3: 运行测试

```bash
./build/frontend_mock_backend/frontend_mock_backend [选项]
```

**选项：**
- `-w, --wave`: 生成波形文件
- `-b, --backpressure`: 启用背压测试
- `-r, --redirect`: 启用重定向测试
- `-n, --num-insts <N>`: 指定接收指令数

## 📊 输出示例

```
=========================================
  前端测试 - C++ 模拟后端
=========================================

✓ 复位完成
开始运行测试...
Cycle | Ready | Insts | FTQ | Redirect
------|-------|-------|-----|----------
    0 |     Y |     0 |  ?  |   -
   50 |     Y |    45 |  ?  |   -
  100 |     Y |    92 |  ?  | YES (0x80001000)
  150 |     Y |   138 |  ?  |   -

✓ 已接收足够的指令，测试完成

=========================================
  测试结果
=========================================

--- 统计信息 ---
总周期数: 200
接收指令数: 180
平均 IPC: 0.900
Ready 周期: 200
Not Ready 周期: 0
重定向次数: 1
分支指令数: 5

=== 接收到的指令 (前 50 条) ===
Cycle | PC       | Instruction | FTQ | Pred
------|----------|-------------|-----|------
   10 | 0x80000000 | 0x00a00093 |   0 | N
   10 | 0x80000004 | 0x01400113 |   0 | N
   11 | 0x80000008 | 0x002081b3 |   1 | N
   ...

--- 验证结果 ---
✓ 指令序列验证通过
✓ Trace 已保存到: frontend_trace.csv

=========================================
```

## 🎮 C++ 模拟后端配置

在 `frontend_with_mock_backend.cpp` 中，你可以修改 `BackendConfig` 来调整测试行为：

```cpp
struct BackendConfig {
    bool enableBackpressure = false;  // 启用背压
    int backpressurePeriod = 8;       // 每8个周期ready一次
    bool enableRedirect = false;       // 启用重定向
    int redirectCycle = 100;          // 在第100周期重定向
    uint64_t redirectTarget = 0x80001000; // 重定向目标
    int maxInstructions = 1000;       // 最多接收1000条指令
};
```

## 🔍 调试技巧

### 1. 查看波形

```bash
./test_frontend_with_mock_backend.sh -w
gtkwave sim/frontend_test.vcd
```

**关键信号：**
- `io_toBackend_valid`: 前端是否有指令输出
- `io_backendReady`: 后端是否准备好
- `io_debug_ftqNumValid`: FTQ 中有效条目数
- `io_debug_ifuFetchCount`: IFU 取指次数
- `io_debug_ibufCount`: IBuffer 中指令数

### 2. 分析 Trace 文件

测试会生成 `frontend_trace.csv`，包含所有接收到的指令：

```csv
# Cycle,PC,Instruction,FTQIdx,PredTaken,PredTarget
10,0x80000000,0x00a00093,0,0,0x0
10,0x80000004,0x01400113,0,0,0x0
11,0x80000008,0x002081b3,1,0,0x0
```

可以用 Excel 或 Python 分析。

### 3. 添加自定义检查

在 `MockBackend::receiveInstructions()` 中添加你的验证逻辑：

```cpp
void receiveInstructions(const std::vector<InstructionInfo>& insts) {
    for (const auto& inst : insts) {
        // 你的自定义检查
        if (inst.pc == 0x80000100) {
            std::cout << "到达特定 PC!" << std::endl;
        }
        
        receivedInsts.push_back(inst);
        stats.totalInsts++;
    }
}
```

## 🎯 测试场景

### 场景 1: 基本取指测试

**目标：** 验证前端能正常取指

```bash
./test_frontend_with_mock_backend.sh
```

**预期结果：**
- IPC > 0.5
- 指令序列连续
- 无异常

### 场景 2: 背压测试

**目标：** 验证前端在后端不总是准备好时的行为

```bash
./test_frontend_with_mock_backend.sh -b
```

**预期结果：**
- FTQ 会积累条目
- IBuffer 可能会满
- BPU 继续预测
- 整体 IPC 下降但系统不卡死

### 场景 3: 重定向测试

**目标：** 验证分支预测错误后的恢复

```bash
./test_frontend_with_mock_backend.sh -r
```

**预期结果：**
- 重定向时 FTQ 清空
- PC 跳转到新地址
- 从新地址继续取指
- 指令序列在重定向点不连续（正常）

### 场景 4: 压力测试

**目标：** 长时间运行，测试稳定性

```bash
./test_frontend_with_mock_backend.sh -n 10000 -b -r
```

**预期结果：**
- 能接收 10000 条指令
- 无死锁
- 统计数据合理

## 📈 性能指标

### IPC (Instructions Per Cycle)

- **≥ 1.5**: 优秀，前端吞吐量高
- **1.0 ~ 1.5**: 良好，接近理论峰值
- **0.5 ~ 1.0**: 一般，可能有瓶颈
- **< 0.5**: 较差，需要优化

### FTQ 利用率

- **经常满**: BPU 太快或 IFU 太慢
- **经常空**: BPU 太慢或 IFU 太快
- **适中**: 平衡良好

### IBuffer 利用率

- **经常满**: 后端消费太慢
- **经常空**: 前端供给不足
- **适中**: 平衡良好

## 🔄 方案对比

### 方案 1: C++ 模拟后端（本方案）✅

**优点：**
- 完全控制后端行为
- 易于添加测试场景
- 可以详细统计和验证
- 开发快速

**缺点：**
- 需要手动对齐信号
- C++ 代码需要维护

### 方案 2: Chisel 简化后端

创建一个简化的 Chisel 后端模块：

```scala
class SimplifiedBackend extends Module {
  val io = IO(new Bundle {
    val fromFrontend = Flipped(Decoupled(...))
    val redirect = Valid(...)
  })
  
  // 简单的指令消费逻辑
  io.fromFrontend.ready := true.B
}
```

**优点：**
- 纯 Chisel，类型安全
- 可以生成硬件

**缺点：**
- 灵活性较低
- 统计和验证较复杂

### 方案 3: DPI-C 接口

使用 SystemVerilog DPI-C 连接 C++ 后端：

**优点：**
- 更底层的控制
- 可以集成复杂的 C++ 模型

**缺点：**
- 设置复杂
- 调试困难

## 💡 扩展建议

### 1. 添加真实的内存模型

替换 `SimpleInstructionMemory` 为：
- DRAMSim3
- 简单的 SRAM 模型
- 从 ELF 文件加载程序

### 2. 添加性能计数器

在 C++ 中统计：
- 分支预测准确率
- ICache 命中率
- 流水线停顿周期
- 平均取指延迟

### 3. 添加更多测试程序

在 `SimpleInstructionMemory` 中添加：
- 分支密集程序
- 跳转密集程序
- 顺序执行程序

### 4. 集成到 CI/CD

```bash
# 在 CI 中运行
./test_frontend_with_mock_backend.sh -n 1000
if [ $? -eq 0 ]; then
    echo "前端测试通过"
else
    echo "前端测试失败"
    exit 1
fi
```

## 🐛 常见问题

### Q1: 编译失败，找不到头文件

**A:** 检查 Verilator 是否正确安装，路径是否正确。

### Q2: 运行时卡死

**A:** 可能是死锁，检查：
- `io_backendReady` 是否正确设置
- FTQ 是否满了但 IFU 还在请求
- 使用 `-w` 生成波形分析

### Q3: IPC 很低

**A:** 检查：
- ICache 是否总是 miss
- 后端是否总是不 ready
- FTQ 是否经常空

### Q4: 指令序列不连续

**A:** 这可能是正常的（重定向），但也可能是：
- 分支预测逻辑错误
- FTQ 管理错误
- 检查是否是预期的跳转

## 📚 相关文档

- [解耦式前端测试](DECOUPLED_FRONTEND_TEST_README.md)
- [后端测试指南](BACKEND_TEST_README.md)
- [架构文档](ARCHITECTURE.md)

## ✅ 检查清单

测试前确认：
- [ ] 前端模块都已实现（BPU, FTQ, IFU, ICache, IBuffer）
- [ ] 接口信号已对齐
- [ ] Verilator 已安装
- [ ] Mill 构建系统可用

测试后验证：
- [ ] IPC 达到预期
- [ ] 指令序列正确
- [ ] 无死锁
- [ ] 统计数据合理
- [ ] 波形正常

## 🎓 总结

这个方案让你可以：
1. **独立测试前端** - 不需要完整的后端
2. **灵活控制** - C++ 可以模拟各种场景
3. **详细验证** - 统计、trace、波形
4. **快速迭代** - 修改测试场景很容易

当后端完成后，可以：
1. 用相同的测试场景验证真实后端
2. 对比性能差异
3. 逐步替换模拟后端为真实后端

祝测试顺利！🚀
