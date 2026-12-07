# 编译与运行命令指南

这份文档整理当前仓库常用的编译、测试、Verilog 生成和仿真命令。

适用范围：
- 根目录 `src/main/scala` 下的 standalone Scala/Chisel 开发流
- Difftest/Verilator 仿真流
- vendored Chipyard 集成流

当前建议：
- 日常开发优先使用 `mill`
- 根目录 `Makefile` 里仍保留了一部分旧的 `sbt` 入口，主要用于兼容旧流程
- Chipyard 相关命令统一走 `make chipyard-*` 或 `./chipyard.sh`

## 1. 环境准备

首次配置建议：

```bash
conda env create -f environment.yml
conda activate chisel-superscalar
```

常见依赖：
- `mill`
- `java`
- `verilator`
- `firtool`
- `make`

如果你要运行 Difftest workload，通常还需要：

```bash
source env.sh
```

## 2. 命令速查

推荐最常用的一组命令：

```bash
mill compileAll
mill superscalar.test
mill superscalar.test.testOnly superscalar.CoreTest
mill superscalar.runMain top.GenerateSimTop --target-dir build
make emu EMU_TRACE=fst -j2
source env.sh && ./build/verilator-compile/emu -i workload/<image>.bin --diff "$REF_SO"
make chipyard-sync
make chipyard-compile
make chipyard-verilog
make chipyard-sim
make chipyard-run BINARY=<elf>
```

## 3. Standalone Scala/Chisel 开发流

### 3.1 编译整个工程

```bash
mill compileAll
```

用途：
- 编译 Rocket Chip 依赖、`Utility`、`difftest` 和 superscalar 设计本体

适合场景：
- 刚拉代码后先确认环境正常
- 改了 RTL/配置后先做一次全量编译检查

### 3.2 运行全部测试

```bash
mill superscalar.test
```

用途：
- 运行当前 superscalar ScalaTest/ChiselTest 测试集

### 3.3 运行单个测试类

```bash
mill superscalar.test.testOnly superscalar.CoreTest
```

也可以替换成其他测试类，例如：

```bash
mill superscalar.test.testOnly superscalar.backend.datapath.DataPathIntegrationTest
```

适合场景：
- 只改了某个模块，先做窄范围回归

## 4. 生成 Verilog 和 Difftest 仿真

### 4.1 生成 SimTop Verilog

```bash
mill superscalar.runMain top.GenerateSimTop --target-dir build
```

输出：
- `build/SimTop.sv`

用途：
- 给 Difftest/Verilator 流程生成顶层 RTL

如果你习惯走 `make`，下面这个目标会自动先做这一步：

```bash
make emu EMU_TRACE=fst -j2
```

### 4.2 构建 Difftest 仿真器

```bash
make emu EMU_TRACE=fst -j2
```

输出目录：
- `build/verilator-compile/emu`

用途：
- 基于 `build/SimTop.sv` 构建 Verilator 仿真器

### 4.3 运行 workload

```bash
source env.sh
./build/verilator-compile/emu -i workload/<image>.bin --diff "$REF_SO"
```

说明：
- `<image>.bin` 替换成你的 workload 镜像
- `REF_SO` 需要指向参考模型 so 文件

### 4.4 批量跑 riscv-tests

```bash
make riscv-test-rv64ui
make soc-riscv-test-rv64ui
make riscv-test-rv64um
make soc-riscv-test-rv64um
make riscv-test-rv64ui-p
make soc-riscv-test-rv64ui-v
make riscv-test-rv64
make soc-riscv-test-rv64
make riscv-test-errors
make riscv-test-errors GROUP=rv64ui-p
```

用途：
- 运行 `workload/riscv-tests/isa` 下的 rv64ui/rv64um 测试
- 也支持按更细的文件名前缀分组运行，例如 `rv64ui-p`、`rv64ui-v`、`rv64ua-v`
- `soc-*` 版本使用 SoC 级仿真器
- `make riscv-test-errors` 默认输出最近一次 `rv64` 汇总失败列表，也可以通过 `GROUP=<prefix>` 指定分组

## 5. Vendored Chipyard 流程

### 5.1 先理解这套流在编什么

Chipyard 不是直接读取根目录 `generated/`。

它实际编的是：
- vendored Chipyard 内的 `generators/chipyard/generators/superscalar/src/main/scala/**`

这份源码副本现在通过同步脚本维护。

### 5.2 同步根目录源码到 vendored Chipyard

```bash
make chipyard-sync
```

等价于：

```bash
./generators/superscalar/chipyard-1.13.0/sync-into-local-chipyard.sh
```

用途：
- 把根目录仓库里的 superscalar/utility/tilelink/generator wrapper 同步到 vendored Chipyard

说明：
- 这一步会覆盖 vendored Chipyard 中受管的 superscalar 源码目录
- 当前仓库里 `make chipyard-compile`、`make chipyard-verilog`、`make chipyard-sim`、`make chipyard-run*` 已经自动依赖 `chipyard-sync`

### 5.3 编译 vendored Chipyard

```bash
make chipyard-compile
```

等价底层入口：

```bash
./chipyard.sh compile
```

用途：
- 进入 `generators/chipyard`，执行 `sbt "project chipyard" compile`

### 5.4 生成 Chipyard Verilog

```bash
make chipyard-verilog
```

等价底层入口：

```bash
./chipyard.sh verilog
```

### 5.5 构建 Chipyard 仿真器

```bash
make chipyard-sim
```

等价底层入口：

```bash
./chipyard.sh sim
```

### 5.6 运行 ELF

```bash
make chipyard-run BINARY=/path/to/program.elf
make chipyard-run-fast BINARY=/path/to/program.elf
make chipyard-run-debug BINARY=/path/to/program.elf
```

也可以直接调用：

```bash
./chipyard.sh run-binary /path/to/program.elf
./chipyard.sh run-binary-fast /path/to/program.elf
./chipyard.sh run-binary-debug /path/to/program.elf
```

### 5.7 进入 Chipyard 环境 shell

```bash
./chipyard.sh shell
```

用途：
- 进入 vendored Chipyard 的环境，手动调试 `sbt` 或 `make`

## 6. 独立的小型生成/测试流

### 6.1 rename testbench

```bash
make -C test/rename_tb test
```

用途：
- 重新生成 rename 相关 RTL
- 运行 standalone SystemVerilog testbench

### 6.2 dcache cocotb 相关 RTL

仓库里有单独的 dcache Verilog 生成器，输出一般落到：

```text
generated/dcache/
```

这类命令是模块级验证用途，不是 Chipyard 主编译入口。

## 7. 旧命令和兼容入口

历史 SBT 快速开始脚本已从根目录移入本地 `tmp/` 归档，不属于当前支持的
Git 工作流。日常开发使用 Mill 和顶层 Makefile：

```bash
mill compileAll
mill superscalar.test
make emu EMU_TRACE=fst -j2
```

需要复查旧脚本时，可在本机 `tmp/archive-root/scripts/` 中找到；这些文件不随
仓库发布。

## 8. 常见输出目录

常见产物位置：
- `build/SimTop.sv`：Difftest 顶层 Verilog
- `build/verilator-compile/emu`：Difftest 仿真器
- `generated/`：一些 standalone 模块生成脚本输出目录
- `generators/chipyard/sims/verilator/generated-src/`：Chipyard 生成产物目录
- `generators/chipyard/generators/superscalar/src/main/scala/`：Chipyard 实际编译使用的 superscalar 源码副本

## 9. 推荐工作流

如果你只是修改根目录 RTL，通常可以按下面顺序：

1. `mill compileAll`
2. `mill superscalar.test.testOnly <你改到的测试类>`
3. `mill superscalar.test`
4. 需要 Difftest 时跑 `make emu EMU_TRACE=fst -j2`
5. 需要 Chipyard 集成验证时直接跑 `make chipyard-verilog` 或 `make chipyard-sim`

如果你不确定该用哪个命令，先看：

```bash
make help
```
