# Chisel 超标量处理器项目

一个基于 Chisel 的 RISC-V 超标量处理器项目，集成了香山 Difftest 和 Berkeley RocketChip。

## 🎯 项目特性

- ✅ **超标量前端** - 多发射取指和译码
- ✅ **ICache** - 指令缓存
- ✅ **FetchBuffer** - 前后端解耦
- ✅ **Difftest 集成** - 使用香山 difftest 进行验证
- ✅ **RocketChip 集成** - 可以使用 Rocket 核心和基础设施
- ✅ **Mill 构建系统** - 快速增量编译
- ✅ **Verilator 仿真** - 带 DPI-C 的 SimDRAM 和 UART

## 📁 项目结构

```
chisel-superscalar/
├── build.sc                    # Mill 构建配置
├── .mill-version              # Mill 版本
│
├── src/                        # 超标量处理器源码
│   └── main/scala/superscalar/
│       ├── frontend/          # 前端（取指、译码）
│       │   ├── Frontend.scala
│       │   ├── Fetch.scala
│       │   ├── icache.scala
│       │   └── fetchBuffer.scala
│       ├── backend/           # 后端（执行、提交）
│       ├── SimDRAM.scala     # 仿真内存
│       ├── SimUART.scala     # 仿真串口
│       └── ...
│
├── difftest/                   # 香山 Difftest（子模块）
│   ├── build.sc
│   └── src/main/scala/
│
├── generators/
│   └── rocket-chip/           # Berkeley RocketChip（子模块）
│       ├── build.sc
│       ├── src/main/scala/
│       └── dependencies/
│           ├── chisel/
│           ├── diplomacy/
│           ├── hardfloat/
│           └── cde/
│
├── sim/                        # 仿真环境
│   ├── csrc/                  # C++ 仿真代码
│   ├── Makefile.new           # Verilator Makefile
│   └── test_programs/         # 测试程序
│
├── generated/                  # 生成的 Verilog（运行时创建）
│
└── doc/                        # 文档
    ├── MILL_BUILD_GUIDE.md
    ├── DIFFTEST_INTEGRATION_GUIDE.md
    ├── ROCKETCHIP_INTEGRATION_GUIDE.md
    └── FRONTEND_TEST_GUIDE.md
```

## 🚀 快速开始

### 1. 克隆项目

```bash
git clone <your-repo-url>
cd chisel-superscalar
git submodule update --init --recursive
```

### 2. 编译项目

```bash
# 编译所有模块
mill compileAll

# 只编译你的处理器
mill superscalar.compile

# 编译 difftest
mill difftest.compile

# 编译 RocketChip
mill rocketCompile
```

### 3. 生成 Verilog

```bash
# 生成带仿真外设的 Verilog
mill superscalar.runMain superscalar.GenerateVerilogSim
```

### 4. 运行仿真

```bash
cd sim

# 构建 Verilator 仿真器
make -f Makefile.new emu

# 运行交互式调试
./emu_new

# 加载程序并运行
> load test_programs/hello.hex
> run 1000
> info
```

## 📚 文档

- [Mill 构建系统使用指南](doc/MILL_BUILD_GUIDE.md)
- [Difftest 集成指南](doc/DIFFTEST_INTEGRATION_GUIDE.md)
- [RocketChip 集成指南](doc/ROCKETCHIP_INTEGRATION_GUIDE.md)
- [前端测试指南](doc/FRONTEND_TEST_GUIDE.md)

## 🔧 常用命令

### Mill 命令

```bash
# 编译
mill compileAll                    # 编译所有模块
mill superscalar.compile           # 编译处理器
mill superscalar.test              # 运行测试

# 运行
mill superscalar.runMain superscalar.GenerateVerilogSim

# 清理
mill cleanAll                      # 清理所有
mill superscalar.clean            # 清理单个模块

# 交互式 shell（推荐）
mill -i
> compileAll
> superscalar.compile
```

### 前端测试

```bash
# 运行前端测试
./test_frontend.sh basic          # 基础测试
./test_frontend.sh cache          # ICache 测试
./test_frontend.sh buffer         # FetchBuffer 测试
```

### Verilator 仿真

```bash
cd sim

# 构建
make -f Makefile.new clean
make -f Makefile.new emu

# 运行
./emu_new                          # 交互式调试
./emu_new --help                   # 查看帮助
```

## 🏗️ 架构概览

### 超标量前端

- **取指单元 (Fetch)**: 支持超标量取指
- **ICache**: 2KB 直接映射指令缓存
- **FetchBuffer**: FIFO 缓冲，解耦前后端
- **分支预测**: 简单的 BTB（计划中）

### 后端

- **译码 (Decode)**: 并行译码多条指令
- **重命名 (Rename)**: 寄存器重命名（计划中）
- **发射 (Issue)**: 乱序发射
- **执行 (Execute)**: 多个功能单元
- **ROB**: 顺序提交

### 验证

- **Difftest**: 与 NEMU/Spike 进行差分测试
- **Chisel 测试**: 单元测试和集成测试
- **Verilator**: C++ 协同仿真

## 🔬 集成的工具

### Difftest（香山）

用于协同仿真和验证：

```scala
import difftest._

// 在指令提交处
val commit = DifftestModule(new DiffInstrCommit)
commit.valid := io.commit.valid
commit.pc := io.commit.pc
commit.instr := io.commit.instr
```

详见 [Difftest 集成指南](doc/DIFFTEST_INTEGRATION_GUIDE.md)

### RocketChip (UC Berkeley)

可以使用 Rocket 核心和组件：

```bash
# 生成 Rocket 核心
cd generators/rocket-chip
mill rocketchip[6.7.0].elaborate \\
  --dir ../../generated/rocket \\
  --config freechips.rocketchip.system.DefaultConfig
```

详见 [RocketChip 集成指南](doc/ROCKETCHIP_INTEGRATION_GUIDE.md)

## 📊 状态

- ✅ 前端基本功能完成
- ✅ ICache 实现并测试
- ✅ FetchBuffer 实现并测试
- ✅ Difftest 集成完成
- ✅ RocketChip 集成完成
- 🚧 后端乱序执行（开发中）
- 🚧 分支预测器（计划中）
- 🚧 L1 DCache（计划中）

## 🤝 贡献

欢迎贡献！请查看各个文档了解详细信息。

## 📖 参考资料

- [Chisel](https://www.chisel-lang.org/)
- [香山处理器](https://github.com/OpenXiangShan/XiangShan)
- [Difftest](https://github.com/OpenXiangShan/difftest)
- [RocketChip](https://github.com/chipsalliance/rocket-chip)
- [RISC-V 规范](https://riscv.org/technical/specifications/)

## 📝 License

MIT License
