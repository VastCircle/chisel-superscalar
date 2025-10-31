# Chisel 超标量处理器

这是一个使用 Chisel 硬件构造语言实现的简单超标量 RISC-V 处理器，参考了 Chipyard 的项目结构。

## 项目特性

- **超标量架构**：2-way 超标量，支持同时取指、译码、发射和提交多条指令
- **乱序执行**：使用 ROB (Reorder Buffer) 实现乱序执行和顺序提交
- **RISC-V ISA**：支持 RV64I 基础指令集的子集
- **模块化设计**：清晰的流水线阶段划分

## 项目结构

```
chisel-superscalar/
├── build.sbt                # SBT 构建配置
├── Makefile                 # 便捷的构建命令
├── project/
│   ├── build.properties     # SBT 版本
│   └── plugins.sbt          # SBT 插件
├── src/
│   ├── main/scala/superscalar/
│   │   ├── Config.scala          # 配置参数
│   │   ├── Instruction.scala     # 指令相关数据结构
│   │   ├── Fetch.scala           # 取指阶段
│   │   ├── Decode.scala          # 译码阶段
│   │   ├── Issue.scala           # 发射阶段
│   │   ├── Execute.scala         # 执行阶段（ALU）
│   │   ├── ROB.scala             # 重排序缓冲区
│   │   ├── RegisterFile.scala    # 寄存器文件
│   │   ├── Core.scala            # 顶层核心模块
│   │   └── GenerateVerilog.scala # Verilog 生成器
│   └── test/scala/superscalar/
│       └── CoreTest.scala        # 核心测试
└── README.md
```

## 流水线架构

```
[取指] → [译码] → [发射] → [执行] → [写回] → [提交]
Fetch    Decode   Issue    Execute  Writeback Commit
  |         |        |         |         |         |
  |         |        |         |         |         |
  v         v        v         v         v         v
 ICache  Decoder   IQ/ROB    ALU×2     ROB     RegFile
                              LSU
```

### 关键组件

1. **Fetch Stage (取指阶段)**
   - 从指令内存取指
   - 支持多指令同时取指
   - PC 管理

2. **Decode Stage (译码阶段)**
   - 指令解码
   - 立即数生成
   - 确定功能单元类型

3. **Issue Stage (发射阶段)**
   - ROB 条目分配
   - Issue Queue 管理
   - 指令调度

4. **Execute Stage (执行阶段)**
   - 多个 ALU 并行执行
   - 支持基本算术和逻辑运算

5. **ROB (Reorder Buffer)**
   - 乱序执行，顺序提交
   - 异常处理支持

6. **Register File (寄存器文件)**
   - 多读多写端口
   - 支持寄存器重命名

## 快速开始

### 环境要求

- Java 8 或更高版本
- Scala 2.13
- SBT 1.9.7
- （可选）Verilator（用于仿真）

### 编译项目

```bash
# 编译 Chisel 代码
make compile

# 或使用 SBT
sbt compile
```

### 运行测试

```bash
# 运行所有测试
make test

# 运行特定测试
make test-core

# 或使用 SBT
sbt test
sbt "testOnly superscalar.CoreTest"
```

### 生成 Verilog

```bash
# 生成 Verilog 代码
make verilog

# 生成的文件位于 generated/ 目录
ls generated/
```

生成的 Verilog 可以用于 FPGA 综合或 ASIC 设计流程。

## 配置参数

可以在 `Config.scala` 中修改处理器参数：

```scala
case class SuperscalarConfig(
  xlen: Int = 64,              // 数据位宽
  numWays: Int = 2,            // 发射宽度（2-way superscalar）
  numPhysRegs: Int = 64,       // 物理寄存器数量
  robEntries: Int = 32,        // ROB 条目数
  iqDepth: Int = 16,           // Issue Queue 深度
  numALUs: Int = 2,            // ALU 数量
  fetchWidth: Int = 2,         // 取指宽度
  decodeWidth: Int = 2,        // 译码宽度
  issueWidth: Int = 2,         // 发射宽度
  commitWidth: Int = 2         // 提交宽度
)
```

## 支持的指令

当前实现支持以下 RISC-V 指令：

- **算术指令**：ADD, SUB, ADDI
- **逻辑指令**：AND, OR, XOR, ANDI, ORI, XORI
- **移位指令**：SLL, SRL, SRA, SLLI, SRLI, SRAI
- **比较指令**：SLT, SLTU, SLTI, SLTIU
- **Load/Store**：LW, SW（部分实现）
- **跳转指令**：JAL, JALR（部分实现）
- **分支指令**：BEQ, BNE, BLT, BGE, BLTU, BGEU（部分实现）

## 开发路线图

- [ ] 完整的 Load/Store 单元
- [ ] 分支预测器
- [ ] L1 缓存
- [ ] 更多的功能单元（乘法器、除法器）
- [ ] 寄存器重命名
- [ ] 更大的 ROB
- [ ] 性能计数器
- [ ] 中断和异常处理

## 参考资料

- [Chisel 官方文档](https://www.chisel-lang.org/)
- [Chipyard 项目](https://github.com/ucb-bar/chipyard)
- [RISC-V 指令集手册](https://riscv.org/technical/specifications/)

## 贡献

欢迎提交 Issue 和 Pull Request！

## 许可证

本项目采用 MIT 许可证。

