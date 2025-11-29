# 带指令执行的后端测试方案

## 🎯 问题

你提出的问题很关键：**之前的模拟后端只是接收指令，并没有真正"执行"它们**。

### 之前的方案问题：

```cpp
// 之前只是接收和统计
void receiveInstructions(const std::vector<InstructionInfo>& insts) {
    for (const auto& inst : insts) {
        receivedInsts.push_back(inst);  // 只是保存
        stats.totalInsts++;             // 只是计数
    }
}
```

**无法验证：**
- ❌ 指令执行结果是否正确
- ❌ 分支预测是否准确
- ❌ 寄存器状态是否正确
- ❌ 前端提供的指令序列是否真的可执行

---

## ✅ 新方案：带指令执行的后端

### 核心改进

新的 `ExecutingBackend` 类会：

1. **真正执行指令** - 模拟 RISC-V 指令执行
2. **维护寄存器状态** - 跟踪 32 个通用寄存器
3. **验证分支预测** - 对比预测结果和实际执行结果
4. **检测错误** - 发现前端的问题

### 代码结构

```cpp
class ExecutingBackend {
    // 寄存器文件
    std::vector<uint64_t> regs;  // 32个寄存器
    
    // 内存模型
    std::map<uint64_t, uint8_t> memory;
    
    // 执行指令
    ExecResult execute(uint64_t pc, uint32_t inst, 
                      bool predTaken, uint64_t predTarget) {
        // 1. 解码指令
        DecodedInst dec = RISCVDecoder::decode(inst);
        
        // 2. 执行指令
        if (dec.isALU) {
            executeALU(dec);
        } else if (dec.isBranch) {
            auto [actualTaken, actualTarget] = executeBranch(dec, pc);
            
            // 3. 验证分支预测
            if (predTaken != actualTaken) {
                return {error: "分支预测方向错误"};
            }
            if (predTaken && predTarget != actualTarget) {
                return {error: "分支预测目标错误"};
            }
        }
        
        return result;
    }
};
```

---

## 🚀 使用方法

### 运行测试

```bash
./test_frontend_with_execution.sh
```

### 带波形

```bash
./test_frontend_with_execution.sh -w
```

---

## 📊 输出示例

```
=========================================
  前端测试 - 带指令执行验证
=========================================

✓ 复位完成
Cycle | Valid | PC       | Inst       | Pred | Actual | Status
------|-------|----------|------------|------|--------|--------
   10 |   Y   | 0x80000000 | 0x00a00093 | N    | -      | ✓
   10 |   Y   | 0x80000004 | 0x01400113 | N    | -      | ✓
   11 |   Y   | 0x80000008 | 0x002081b3 | N    | -      | ✓
   12 |   Y   | 0x8000000c | 0x40118233 | N    | -      | ✓
   ...
   50 |   Y   | 0x80000100 | 0x00208063 | T    | T      | ✓
   51 |   Y   | 0x80000108 | 0x00300093 | N    | -      | ✓
   52 |   Y   | 0x80000120 | 0x00208063 | T    | N      | ✗ 分支预测方向错误
   53 | REDIRECT to 0x80000124

✓ 已执行 100 条指令，测试完成

=========================================
  测试结果
=========================================

--- 执行统计 ---
总周期数: 150
执行指令数: 100
  - ALU 指令: 85
  - 分支指令: 12
  - 跳转指令: 3
  - Load 指令: 0
  - Store 指令: 0

--- 分支预测统计 ---
分支 Taken: 7
分支 Not-Taken: 5
预测正确: 10
预测错误: 2
预测准确率: 83.33%

--- 性能指标 ---
IPC: 0.667

=== 寄存器状态 ===
x0  = 0x0000000000000000  x1  = 0x000000000000000a  x2  = 0x0000000000000014  x3  = 0x000000000000001e
x4  = 0x0000000000000014  x5  = 0x000000000000001e  x6  = 0x000000000000001e  x7  = 0x0000000000000000
x8  = 0x0000000000000001  x9  = 0x0000000000000002  x10 = 0x0000000000000003  x11 = 0x0000000000000008
x12 = 0x0000000000000007  x13 = 0x000000000000000f  x14 = 0x000000000000000f  x15 = 0x0000000000000008

=========================================
```

---

## 🔍 关键功能

### 1. 指令解码

```cpp
class RISCVDecoder {
    static DecodedInst decode(uint32_t inst) {
        // 解析 opcode, rd, rs1, rs2, imm
        // 识别指令类型：ALU, Branch, Jump, Load, Store
    }
};
```

支持的指令：
- ✅ R-type: ADD, SUB, XOR, OR, AND
- ✅ I-type: ADDI, XORI, ORI, ANDI
- ✅ B-type: BEQ, BNE, BLT, BGE, BLTU, BGEU
- ✅ J-type: JAL, JALR
- ✅ Load/Store: LW, SW（简化）

### 2. ALU 执行

```cpp
uint64_t executeALU(const DecodedInst& dec) {
    uint64_t rs1_val = regs[dec.rs1];
    uint64_t rs2_val = regs[dec.rs2];  // 或 imm
    
    // 执行运算
    uint64_t result = rs1_val + rs2_val;  // 示例
    
    // 写回寄存器
    if (dec.rd != 0) {
        regs[dec.rd] = result;
    }
    
    return pc + 4;
}
```

### 3. 分支执行和验证

```cpp
std::pair<bool, uint64_t> executeBranch(const DecodedInst& dec, uint64_t pc) {
    uint64_t rs1_val = regs[dec.rs1];
    uint64_t rs2_val = regs[dec.rs2];
    
    // 计算实际的分支结果
    bool actualTaken = false;
    switch (dec.branchType) {
        case BEQ: actualTaken = (rs1_val == rs2_val); break;
        case BNE: actualTaken = (rs1_val != rs2_val); break;
        // ...
    }
    
    uint64_t actualTarget = pc + dec.imm;
    
    return {actualTaken, actualTarget};
}

// 在 execute() 中验证
if (predTaken != actualTaken) {
    // 分支预测方向错误！
    stats.branchPredWrong++;
    needRedirect = true;
}
```

### 4. 自动重定向

当检测到分支预测错误时：

```cpp
if (!result.error.empty()) {
    // 触发重定向
    needRedirect = true;
    redirectTarget = result.nextPC;  // 正确的 PC
}

// 下一个周期
if (needRedirect) {
    dut->io_redirect_valid = 1;
    dut->io_redirect_bits_target = redirectTarget;
}
```

---

## 📈 验证能力对比

| 功能 | 之前的方案 | 新方案（执行） |
|------|-----------|---------------|
| 接收指令 | ✅ | ✅ |
| 统计数量 | ✅ | ✅ |
| 验证序列连续性 | ✅ | ✅ |
| **执行指令** | ❌ | ✅ |
| **验证分支预测** | ❌ | ✅ |
| **维护寄存器状态** | ❌ | ✅ |
| **检测执行错误** | ❌ | ✅ |
| **自动重定向** | ❌ | ✅ |
| **分支预测准确率** | ❌ | ✅ |

---

## 🎓 测试示例

### 测试 1: 简单 ALU 指令

```assembly
addi x1, x0, 10    # x1 = 10
addi x2, x0, 20    # x2 = 20
add  x3, x1, x2    # x3 = 30
```

**验证：**
- ✅ x1 = 10
- ✅ x2 = 20
- ✅ x3 = 30

### 测试 2: 分支指令

```assembly
addi x1, x0, 10    # x1 = 10
addi x2, x0, 20    # x2 = 20
beq  x1, x2, target # 不跳转（10 != 20）
addi x3, x0, 1     # 执行这条
```

**验证：**
- ✅ 分支不跳转
- ✅ 如果前端预测跳转，检测到错误并重定向
- ✅ x3 = 1

### 测试 3: 分支预测准确率

运行包含多个分支的程序，统计：
- 预测正确次数
- 预测错误次数
- 准确率 = 正确 / 总数

---

## 🔧 扩展建议

### 1. 添加更多指令支持

```cpp
// 在 RISCVDecoder 中添加
case 0x37: // LUI
case 0x17: // AUIPC
case 0x73: // ECALL, EBREAK
```

### 2. 添加内存验证

```cpp
// 验证 load/store 的地址和数据
uint64_t executeLoad(const DecodedInst& dec) {
    uint64_t addr = regs[dec.rs1] + dec.imm;
    
    // 检查地址对齐
    if (addr % 4 != 0) {
        return {error: "地址未对齐"};
    }
    
    // 检查地址范围
    if (addr < 0x80000000 || addr > 0x90000000) {
        return {error: "地址越界"};
    }
    
    // 从内存读取
    uint64_t value = memory[addr];
    regs[dec.rd] = value;
}
```

### 3. 添加性能计数器

```cpp
struct PerfCounters {
    int icacheMisses;
    int branchMispreds;
    int pipelineStalls;
    int dataHazards;
};
```

### 4. 对比参考模型

```cpp
// 使用 Spike 或其他 RISC-V 模拟器作为参考
class ReferenceModel {
    void step();
    bool compareState(ExecutingBackend& dut);
};
```

---

## 🐛 调试技巧

### 1. 打印每条指令的执行

```cpp
printf("PC=0x%lx Inst=0x%08x: %s x%d, x%d, x%d\n",
       pc, inst, "ADD", dec.rd, dec.rs1, dec.rs2);
printf("  rs1=0x%lx rs2=0x%lx result=0x%lx\n",
       rs1_val, rs2_val, result);
```

### 2. 对比寄存器状态

```cpp
bool verifyRegister(int reg, uint64_t expected) {
    if (regs[reg] != expected) {
        printf("寄存器 x%d 错误: 期望=0x%lx 实际=0x%lx\n",
               reg, expected, regs[reg]);
        return false;
    }
    return true;
}
```

### 3. 波形分析

生成波形后，重点查看：
- 分支预测错误时的信号
- 重定向信号的时序
- FTQ 的状态变化

---

## ✅ 总结

### 为什么需要执行指令？

1. **验证正确性** - 确保前端提供的指令序列是正确的
2. **验证分支预测** - 对比预测和实际结果
3. **发现 bug** - 及时发现前端的错误
4. **性能分析** - 统计分支预测准确率等指标

### 方案对比

| 方案 | 适用场景 |
|------|----------|
| 只接收指令 | 快速验证基本流程 |
| **执行指令（推荐）** | **完整验证前端正确性** |
| Chisel 后端 | 纯硬件验证 |

### 使用建议

1. **开发阶段** - 使用执行方案，及时发现问题
2. **性能测试** - 使用执行方案，统计准确率
3. **集成测试** - 连接真实后端

---

## 🚀 快速开始

```bash
# 运行带执行验证的测试
./test_frontend_with_execution.sh

# 带波形
./test_frontend_with_execution.sh -w

# 查看结果
# - 执行统计
# - 分支预测准确率
# - 寄存器状态
# - 错误报告
```

这样你就能真正验证前端的功能了！🎉
