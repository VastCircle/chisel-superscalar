# Chisel Superscalar Processor - 项目分析文档

> **最后更新**: 2025-01-XX  
> **状态**: 活跃开发中

## 📋 目录

1. [项目概述](#项目概述)
2. [构建系统](#构建系统)
3. [依赖版本](#依赖版本)
4. [项目结构](#项目结构)
5. [构建和运行](#构建和运行)
6. [环境配置](#环境配置)
7. [关键配置](#关键配置)
8. [已知问题](#已知问题)
9. [过时文档和脚本](#过时文档和脚本)

---

## 项目概述

这是一个使用 **Chisel 7.0.0** 实现的 **2-way 超标量乱序 RISC-V 处理器**。项目采用 **Mill** 构建系统，集成了 **Difftest** 框架进行验证。

### 核心特性

- **2-way 超标量架构**: Fetch=4, Decode=2, Issue=2, Commit=2
- **乱序执行**: 完整的重排序缓冲区（ROB）和寄存器重命名
- **解耦前端/后端**: 前端和后端通过队列解耦
- **非阻塞数据缓存**: 支持多流水线和 MSHR
- **Difftest 集成**: 与 NEMU 参考模型进行协同仿真验证

---

## 构建系统

### ⚠️ 重要：项目使用 Mill，不是 SBT

项目已从 SBT 迁移到 **Mill** 构建系统。所有构建命令都应使用 `mill`，而不是 `sbt`。

### Mill 模块结构

根据 `build.sc`，项目包含以下模块：

1. **difftest** - Difftest 验证框架模块
2. **macros** - RocketChip 宏模块
3. **cde** - RocketChip 配置模块
4. **hardfloat** - 浮点运算库
5. **diplomacy** - RocketChip 互连协议
6. **rocketchip** - RocketChip 核心库
7. **utility** - 工具模块
8. **superscalar** - 主处理器模块

---

## 依赖版本

### 核心依赖

| 组件 | 版本 | 说明 |
|------|------|------|
| Scala | 2.13.14 | Scala 语言版本 |
| Chisel | 7.0.0 | 硬件描述语言（注意：注释中提到 7.3.0，但实际使用 7.0.0） |
| Mill | - | 构建系统 |
| Verilator | 5.044 | Verilog 仿真器（通过 conda 安装） |

### Chisel 版本说明

- `build.sc` 中注释提到 "升级到 7.3.0 以匹配 difftest"
- 但实际代码中使用的是 `chiselV = "7.0.0"`
- Difftest README 提到支持 Chisel 7.3.0
- **建议**: 确认是否需要升级到 7.3.0

### RocketChip 依赖版本

- **macros, hardfloat, diplomacy, rocketchip**: 使用 Chisel 6.7.0
- **superscalar, utility, difftest**: 使用 Chisel 7.0.0

**注意**: 存在版本不一致，可能需要统一。

---

## 项目结构

```
chisel-superscalar/
├── build.sc                    # Mill 构建配置（主要配置文件）
├── environment.yml             # Conda 环境配置
├── Makefile                    # 顶层 Makefile（调用 difftest）
├── difftest/                   # Difftest 子模块
│   ├── Makefile               # Difftest 构建配置
│   ├── verilator.mk           # Verilator 编译规则
│   └── src/                   # Difftest 源代码
├── generators/                 # RocketChip 依赖
│   └── rocket-chip/           # RocketChip 源代码
├── src/                        # 主源代码
│   └── main/scala/
│       ├── top/               # 顶层模块
│       │   └── SimTop.scala   # SimTop 生成器（Difftest 集成）
│       └── superscalar/       # 处理器核心
│           ├── Core.scala     # 顶层核心
│           ├── frontend/      # 前端模块
│           ├── backend/       # 后端模块
│           └── lsu/           # 加载存储单元
├── Utility/                    # 工具模块
└── build/                      # 构建输出目录
    └── verilator-compile/     # Verilator 编译输出
```

---

## 构建和运行

### 1. 环境准备

#### Conda 环境

```bash
# 创建 conda 环境
conda env create -f environment.yml

# 激活环境
conda activate chisel-superscalar
```

环境包含：
- Verilator 5.044
- zlib（用于压缩支持）
- Python >= 3.8

#### 环境变量

确保设置 `CONDA_PREFIX`（激活 conda 环境后自动设置），以便 Makefile 能找到 zlib 头文件。

### 2. 编译 Chisel 代码

```bash
# 编译所有模块
mill compileAll

# 或单独编译
mill superscalar.compile
mill difftest.compile
```

### 3. 生成 Verilog（用于 Difftest）

```bash
# 生成 SimTop.sv
mill superscalar.runMain top.GenerateSimTop --target-dir build
```

输出文件：`build/SimTop.sv`

### 4. 构建仿真器

```bash
# 使用顶层 Makefile（推荐）
make emu

# 或直接使用 difftest Makefile
cd difftest
make emu \
  WITH_CHISELDB=0 \
  WITH_CONSTANTIN=0 \
  BUILD_DIR=$(PWD)/../build \
  SIM_TOP_V=$(PWD)/../build/SimTop.sv \
  NUM_CORES=1
```

输出文件：`build/verilator-compile/emu`

### 5. 运行仿真

```bash
# 运行测试程序
./build/verilator-compile/emu -i <test_image>

# 查看帮助
./build/verilator-compile/emu --help
```

### 6. 完整构建流程

```bash
# 1. 激活 conda 环境
conda activate chisel-superscalar

# 2. 生成 Verilog
mill superscalar.runMain top.GenerateSimTop --target-dir build

# 3. 构建仿真器
make emu

# 4. 运行测试
./build/verilator-compile/emu -i <test_image>
```

---

## 环境配置

### Conda 环境配置 (`environment.yml`)

```yaml
name: chisel-superscalar
channels:
  - conda-forge
  - defaults
dependencies:
  - verilator=5.044
  - zlib
  - python>=3.8
  - pip
```

### Makefile 配置

`difftest/Makefile` 已配置自动检测 conda 环境：

```makefile
# 如果 CONDA_PREFIX 存在，自动添加 conda 环境的 include 和 lib 路径
ifneq ($(CONDA_PREFIX),)
SIM_CXXFLAGS += -I$(CONDA_PREFIX)/include
SIM_LDFLAGS  += -L$(CONDA_PREFIX)/lib
endif
```

这解决了 zlib 头文件找不到的问题。

---

## 关键配置

### 处理器参数 (`SSCoreParams`)

默认配置（在 `src/main/scala/superscalar/common/Config.scala` 中定义）：

- **XLEN**: 64
- **Fetch Width**: 4
- **Decode Width**: 2
- **Issue Width**: 2
- **Commit Width**: 2
- **FTQ Size**: 16
- **ROB Entries**: 32
- **Physical Registers**: 128
- **Load Queue**: 8 entries
- **Store Queue**: 8 entries

### Difftest 配置

- **NUM_CORES**: 1（单核配置）
- **WITH_CHISELDB**: 0（禁用）
- **WITH_CONSTANTIN**: 0（禁用）

---

## 已知问题

### 1. Chisel 版本不一致

- RocketChip 依赖使用 Chisel 6.7.0
- 主项目使用 Chisel 7.0.0
- 可能导致兼容性问题

### 2. 访存违例检查不完整

参考 `VIOLATION_AUDIT.md`：
- ✅ RAW 检查已实现（但有问题）
- ❌ WAR/WAW/RAR 检查未实现
- RAW 检查存在年龄比较和地址匹配问题

### 3. 文档过时

多个文档和脚本仍引用 SBT，需要更新（见下方）。

---

## 过时文档和脚本

### ❌ 需要更新的文件

#### 1. `CLAUDE.md`
- **问题**: 所有命令都使用 `sbt`，但项目已迁移到 Mill
- **状态**: 需要全面重写
- **建议**: 更新所有命令为 Mill 格式

#### 2. `quickstart.sh`
- **问题**: 使用 `sbt` 命令
- **状态**: 完全过时
- **建议**: 重写为 Mill 版本或删除

#### 3. `Makefile` (顶层)
- **状态**: 部分可用，但引用了不存在的 `sim/` 目录
- **建议**: 更新为只使用 difftest 构建流程

### ✅ 当前可用的文档

- `difftest/README.md` - Difftest 使用说明（最新）
- `VIOLATION_AUDIT.md` - 访存违例检查审计（最新）
- `build.sc` - Mill 构建配置（最新）
- `environment.yml` - Conda 环境配置（最新）

---

## 开发工作流

### 添加新功能

1. **修改 Chisel 代码** (`src/main/scala/superscalar/`)
2. **编译**: `mill superscalar.compile`
3. **生成 Verilog**: `mill superscalar.runMain top.GenerateSimTop --target-dir build`
4. **构建仿真器**: `make emu`
5. **运行测试**: `./build/verilator-compile/emu -i <test>`

### 调试技巧

1. **启用波形生成**:
   ```bash
   make emu EMU_TRACE=1
   ./build/verilator-compile/emu -i <test> --dump-wave
   ```

2. **查看 Difftest 日志**:
   - Difftest 会自动输出指令提交和状态信息
   - 检查是否有 difftest 错误

3. **使用 printf 调试**:
   ```scala
   when(io.debug_enable) {
     printf("Debug: value=%d\n", someSignal)
   }
   ```

---

## 下一步建议

### 优先级 1: 文档更新
- [ ] 更新 `CLAUDE.md` 为 Mill 版本
- [ ] 重写或删除 `quickstart.sh`
- [ ] 创建新的 `README.md`

### 优先级 2: 版本统一
- [ ] 确认 Chisel 版本（7.0.0 vs 7.3.0）
- [ ] 统一 RocketChip 依赖的 Chisel 版本
- [ ] 测试兼容性

### 优先级 3: 功能完善
- [ ] 修复 RAW 检查问题（见 `VIOLATION_AUDIT.md`）
- [ ] 实现 RAR 检查（多核支持）
- [ ] 完善测试套件

---

## 参考资源

- [Mill 文档](https://com-lihaoyi.github.io/mill/)
- [Chisel 文档](https://www.chisel-lang.org/)
- [Difftest 文档](difftest/README.md)
- [RocketChip](https://github.com/chipsalliance/rocket-chip)

---

## 联系方式

如有问题或建议，请参考项目 issue 或联系维护者。
