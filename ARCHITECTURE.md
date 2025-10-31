#超标量处理器架构文档

## 📋 项目概述

本项目实现了一个教学用的超标量RISC-V处理器，采用现代处理器的前后端分离架构。

## 🏗️ 架构设计

### 处理器划分

```
┌─────────────────────────────────────────────────────────┐
│                    Superscalar Processor                 │
├──────────────────────────┬──────────────────────────────┤
│        Frontend          │          Backend             │
├──────────────────────────┼──────────────────────────────┤
│  ┌─────────────────┐    │  ┌────────────────────┐      │
│  │ Branch Predictor│    │  │   Decode Stage     │      │
│  │  - BHT (256)    │    │  └────────────────────┘      │
│  │  - BTB (128)    │    │            ↓                  │
│  └─────────────────┘    │  ┌────────────────────┐      │
│          ↓              │  │   Issue Stage      │      │
│  ┌─────────────────┐    │  │  - Issue Queue     │      │
│  │  Fetch Unit     │    │  └────────────────────┘      │
│  │  - PC Register  │    │            ↓                  │
│  │  - I-Cache Intf │    │  ┌────────────────────┐      │
│  └─────────────────┘    │  │  Execute Stage     │      │
│                          │  │  - ALU x N         │      │
└──────────────────────────┤  └────────────────────┘      │
            ↓              │            ↓                  │
     Frontend Packet       │  ┌────────────────────┐      │
            ↓              │  │  Reorder Buffer    │      │
  ┌──────────────────┐    │  │  - ROB Entries     │      │
  │ Feedback:        │◄───┤  └────────────────────┘      │
  │ - Flush          │    │            ↓                  │
  │ - Redirect PC    │    │  ┌────────────────────┐      │
  │ - Branch Update  │    │  │  Commit Stage      │      │
  └──────────────────┘    │  │  - Register File   │      │
                           │  └────────────────────┘      │
                           └──────────────────────────────┘
```

### Frontend（前端）

**职责**：指令获取和分支预测

**组件**：
1. **Branch History Table (BHT)**
   - 256 项
   - 2-bit 饱和计数器
   - 预测分支方向

2. **Branch Target Buffer (BTB)**
   - 128 项
   - 直接映射
   - 缓存分支目标地址

3. **Fetch Unit**
   - PC 管理
   - 指令内存接口
   - 支持多宽度取指

**输出**：`FrontendPacket`
```scala
{
  valid: Bool                // 指令有效
  pc: UInt(64.W)            // 程序计数器
  inst: UInt(32.W)          // 指令编码
  predTaken: Bool           // 预测跳转
  predTarget: UInt(64.W)    // 预测目标
}
```

### Backend（后端）

**职责**：指令执行、乱序处理、按序提交

**组件**：
1. **Decode Stage**：指令译码
2. **Issue Stage**：指令发射队列
3. **Execute Stage**：执行单元（ALU x N）
4. **Reorder Buffer (ROB)**：重排序缓冲
5. **Register File**：寄存器堆

**反馈给前端**：
```scala
{
  flush: Bool                // 刷新信号
  redirectPC: UInt          // 重定向PC
  branchUpdate: {           // 更新分支预测器
    valid: Bool
    pc: UInt
    taken: Bool
    target: UInt
  }
}
```

## 📁 文件结构

```
src/main/scala/superscalar/
├── Frontend.scala              # 前端模块
│   ├── BranchHistoryTable     # 分支历史表
│   ├── BranchTargetBuffer     # 分支目标缓冲
│   └── Frontend               # 前端顶层
├── Backend.scala               # 后端模块
│   └── Backend                # 后端顶层
├── CoreWithFrontendBackend.scala  # 新架构核心
│   ├── SuperscalarCoreV2      # 处理器核心V2
│   └── SuperscalarCoreWithMemV2   # 带内存的顶层V2
├── Core.scala                  # 原始架构（保留）
├── Config.scala                # 配置参数
├── Fetch.scala                 # 原始取指（参考）
├── Decode.scala                # 译码阶段
├── Issue.scala                 # 发射阶段
├── Execute.scala               # 执行阶段
├── ROB.scala                   # 重排序缓冲
├── RegisterFile.scala          # 寄存器文件
└── Common.scala                # 公共定义
```

## 🔧 配置参数

```scala
case class SuperscalarConfig(
  xlen: Int = 64,              // 字长
  numWays: Int = 2,            // 超标量度（路数）
  fetchWidth: Int = 2,         // 取指宽度
  decodeWidth: Int = 2,        // 译码宽度
  issueWidth: Int = 2,         // 发射宽度
  commitWidth: Int = 2,        // 提交宽度
  numALUs: Int = 2,            // ALU 数量
  numPhysRegs: Int = 64,       // 物理寄存器数
  iqDepth: Int = 16,           // 发射队列深度
  robEntries: Int = 32         // ROB 条目数
)
```

## 🚀 使用方法

### 1. 使用新架构生成 Verilog

修改 `GenerateVerilog.scala`：

```scala
object GenerateVerilog extends App {
  implicit val config: SuperscalarConfig = SuperscalarConfig(
    numWays = 2,
    fetchWidth = 2,
    decodeWidth = 2,
    issueWidth = 2,
    commitWidth = 2
  )
  
  println("生成超标量处理器 Verilog 代码...")
  
  // 使用新的前后端分离架构
  ChiselStage.emitSystemVerilog(
    new SuperscalarCoreWithMemV2,  // 注意这里改为 V2
    args = Array("--target-dir", "generated"),
    firtoolOpts = Array("--disable-all-randomization", "--strip-debug-info")
  )
  
  println("Verilog 代码已生成到 generated/ 目录")
}
```

### 2. 编译和生成

```bash
# 编译 Scala 代码
sbt compile

# 生成 Verilog
make verilog

# 编译 Verilator 仿真器
make sim

# 运行仿真
make sim-run
```

## 🎯 分支预测机制

### 预测流程

1. **查询阶段**（Frontend）
   ```
   PC ──→ BHT ──→ prediction (taken/not-taken)
        └→ BTB ──→ target address (if hit)
   ```

2. **预测决策**
   ```
   if (BHT预测跳转 AND BTB命中):
       nextPC = BTB[PC]
   else:
       nextPC = PC + fetchWidth * 4
   ```

3. **执行验证**（Backend）
   ```
   执行分支指令
   if (实际结果 != 预测结果):
       flush pipeline
       redirect PC
       update BHT & BTB
   ```

### BHT 状态机

```
        taken             taken
   00 ←─────→ 01 ←─────→ 10 ←─────→ 11
  强不跳      弱不跳      弱跳      强跳
       not-taken     not-taken
```

- **00, 01**: 预测不跳转
- **10, 11**: 预测跳转

## 🔍 调试功能

### 使用仿真器

```bash
cd sim
./build/simulation

(nemu) s 10          # 单步执行 10 个周期
(nemu) c 1000        # 运行 1000 个周期
(nemu) info r        # 查看寄存器
(nemu) q             # 退出
```

### 添加调试打印

在 Chisel 代码中：

```scala
// 打印前端取指信息
when(frontend.io.toBackend.fire) {
  printf("FETCH: PC=0x%x, Inst=0x%x, Pred=%b\n",
    frontend.io.toBackend.bits(0).pc,
    frontend.io.toBackend.bits(0).inst,
    frontend.io.toBackend.bits(0).predTaken)
}

// 打印分支预测更新
when(backend.io.toFrontend.branchUpdate.valid) {
  printf("BRANCH_UPDATE: PC=0x%x, Taken=%b, Target=0x%x\n",
    backend.io.toFrontend.branchUpdate.bits.pc,
    backend.io.toFrontend.branchUpdate.bits.taken,
    backend.io.toFrontend.branchUpdate.bits.target)
}
```

## 📊 性能特性

### 当前实现
- ✅ 2-way 超标量
- ✅ 基于 BHT 的分支预测
- ✅ BTB 缓存分支目标
- ✅ 前后端解耦
- ✅ 乱序执行（简化版）

### 待优化
- ⏳ 全局历史分支预测（Gshare）
- ⏳ 返回地址栈（RAS）
- ⏳ 指令队列
- ⏳ 更复杂的发射逻辑
- ⏳ Load/Store 单元
- ⏳ 缓存系统

## 📚 参考资料

- **分支预测**：
  - [Two-level Adaptive Branch Prediction](https://www.cs.virginia.edu/~smk9u/CS_4457_S17/Papers/Branch%20Prediction%20-%20History%20based%20approach.pdf)
  - [Branch Prediction Schemes (CMU)](https://course.ece.cmu.edu/~ece447/s15/lib/exe/fetch.php?media=19-branch-prediction.pdf)

- **超标量架构**：
  - [Modern Processor Design (Shen & Lipasti)](https://www.amazon.com/Modern-Processor-Design-Superscalar-Processors/dp/1478607831)
  - [Computer Architecture: A Quantitative Approach (Hennessy & Patterson)](https://www.elsevier.com/books/computer-architecture/hennessy/978-0-12-383872-8)

## 🤝 贡献

欢迎提 Issue 和 Pull Request！

## 📄 License

MIT License


