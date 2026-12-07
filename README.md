# Superscalar：基于 Chisel 的 RISC-V 乱序处理器

本项目实现一个 RV64 超标量乱序处理器，以及配套的 SoC、NEMU DiffTest、RTL 仿真、ASIC 综合和 Xilinx Alveo U280 FPGA 验证流程。处理器具备分支预测、寄存器重命名、乱序执行、顺序提交、独立指令/数据缓存和 Sv39 虚拟内存，用于微架构研究、性能分析和 Linux 启动验证。

**本文统一介绍 `three-wide-fetch8` 配置。** 除特别说明外，命令均显式使用 `CORE_CONFIG=three-wide-fetch8 STORAGE=sram`。当前 Makefile 默认仍为 `baseline` / `reg`，省略参数会生成另一套硬件。`fetch8` 指 **8 个 16 位取指槽位，即 16 字节取指块**；译码、重命名、分派和提交宽度均为 3。

## 导航

- [CPU 参数](#cpu-参数)
- [系统架构](#系统架构)
- [目录与环境](#目录与环境)
- [RTL 生成与单元测试](#rtl-生成与单元测试)
- [Verilator 与 VCS](#verilator-与-vcs)
- [典型 workload](#典型-workload)
- [Design Compiler 与 SRAM](#design-compiler-与-sram)
- [U280 FPGA](#u280-fpga)
- [调试与开发约定](#调试与开发约定)

## CPU 参数

参数入口为 [Config.scala](src/main/scala/superscalar/common/Config.scala)，缓存参数分别见 [ICacheTypes.scala](src/main/scala/superscalar/frontend/icache/ICacheTypes.scala) 和 [DCacheParams.scala](src/main/scala/superscalar/lsu/dcache/DCacheParams.scala)。

| 项目 | `three-wide-fetch8` |
| --- | --- |
| 执行模型 | 单核、超标量、乱序执行、顺序提交 |
| 指令与特权 | RV64IMAC、Zicsr、Zifencei；M/S/U；无 F/D/V 执行单元 |
| 虚拟内存 | Sv39，硬件页表遍历，8 个 PMP 条目 |
| 每次取指 | 16 字节，8 个 16 位槽位，支持 RVC/RVI 混合 |
| 译码 / 重命名 / 分派 / 提交 | 各 3 条/周期 |
| 架构 / 物理整数寄存器 | 32 / 128 |
| ROB | 96 项 |
| 整数发射队列 | StaticIssueQueue，24 项，5 个专用发射端口 |
| 整数执行单元 | 2 ALU + 1 BRU + 1 CSR + 1 MGU（乘除） |
| 访存发射队列 | StaticIssueQueue，20 项，1 个发射端口 |
| LoadQueue / StoreQueue | 各 24 项；下游 load / store 流水线分离 |
| Store Buffer | 4 个缓存行条目 |
| 写回宽度 | 6 |
| FTQ / IBuffer | 各 32 项 |
| 重命名快照 | 启用，4 个槽位 |
| 分支预测 | 第一级 uBTB；第二级 L1BTB 提供目标/类型、GShare 提供条件分支方向 |
| 预测器容量 | uBTB 16 项；L1BTB 256 组 × 2 路，每取指块 8 个 bank；GShare 1024 行、每槽位 2 位计数器、64 位全局历史 |
| L1 ICache | 16 KiB，4 路，64 字节缓存行，2 个 MSHR |
| L1 DCache | 16 KiB，4 路，64 字节缓存行，16 个 MSHR |
| 存储实现 | 本文采用 `sram`：同步存储器模型，供仿真及后续宏替换 |
| FPGA 时钟 | 当前直接 XDMA 工程目标为 50 MHz；实际频率以所下载 bitstream 为准 |

“3 宽”描述流水线入口和提交带宽，不能理解为任意 3 条指令都能同时执行。整数端口按功能分工，访存仍为单发射；MGU 位于整数发射队列。ALU fast issue / wakeup 与数据旁路用于缩短相关指令的等待，但不代表所有变延迟单元都支持预测唤醒。

## 系统架构

```mermaid
flowchart TD
  BPU["uBTB / L1BTB / GShare"] --> FTQ["FTQ：取指与预测元数据"]
  FTQ --> IFU["IFU / ICache / 预译码"]
  IFU --> IB["IBuffer"]
  IB --> REN["3 宽译码 / 重命名 / 分派"]
  REN --> IIQ["静态 INT IQ"]
  REN --> MIQ["静态 MEM IQ"]
  IIQ --> EXU["2 ALU / BRU / CSR / MGU"]
  MIQ --> LSU["Load / Store 流水线、LQ / SQ"]
  LSU --> SB["已提交 store → SBuffer"]
  SB --> DC["DCache"]
  LSU --> DC
  EXU --> ROB["ROB / 3 宽提交"]
  LSU --> ROB
  ROB -->|恢复与训练| FTQ
  ROB -->|提交与恢复| REN
  MMU["ITLB / DTLB / PTW / PMP"] --- IFU
  MMU --- LSU
  IFU --> TL["TileLink / 总线适配"]
  DC --> TL
  MMU --> TL
  TL --> MEM["仿真内存 / AXI DDR"]
  TL --> IO["BootROM / CLINT / PLIC / SiFive UART"]
```

前端将预测、取指和译码解耦；IFU 处理指令边界及直接跳转修正，FTQ 保存恢复和训练所需的信息。后端通过物理寄存器重命名消除假相关，发射队列等待操作数及执行资源就绪，结果经旁路和写回送达消费者。ROB 负责按程序顺序提交及精确异常恢复。LSU 处理地址转换、访存依赖、重放与异常，已提交 store 经 Store Buffer 写入 DCache。

工程有三类常用顶层，选择时应区分验证范围：

| 顶层 | 用途 |
| --- | --- |
| `top.GenerateSimTop` | 裸核 DiffTest 仿真，适合 ISA 测试与核心调试 |
| `top.GenerateSocSimTop` | 带总线、BootROM、中断控制器和 UART 的 SoC；可选仿真内存或 FPGA 外部内存 |
| `top.GenerateDCCoreTop` | 面向综合的裸核封装，导出指令、数据、非缓存及 PTW 的 TileLink 接口；不含完整 SoC 外设 |

SoC 集成使用 Rocket Chip 的 TileLink 基础设施。当前 bring-up 地址布局如下，最终以本次生成的 DTS / Address Map 为准：

| 设备 | 地址范围 |
| --- | --- |
| BootROM | `0x00010000`–`0x0001ffff` |
| CLINT | `0x02000000`–`0x0200ffff` |
| PLIC | `0x0c000000`–`0x0fffffff` |
| SiFive UART | `0x10000000`–`0x10000fff` |
| 外部 MMIO 窗口 | `0x60000000`–`0x7fffffff` |
| 主存 | `0x80000000`–`0x8fffffff`，256 MiB |

SoC 从 BootROM 启动，再跳转到 `0x80000000`。Linux 路径为 **BootROM → OpenSBI（M 模式）→ Linux（S 模式）→ `/init`（U 模式）**。U280 的物理 DDR 容量、主机 BAR 窗口大小和上述 CPU 地址空间是不同概念。

## 目录与环境

```text
src/main/scala/
  superscalar/        CPU、MMU、Tile、Subsystem、System 与性能计数器
    frontend/         BPU、FTQ、IFU、ICache、IBuffer
    backend/          译码、重命名、IQ、执行器、DataPath、ROB
    lsu/              Load/Store 流水线、队列、SBuffer、DCache
  soc/                总线及协议适配
  top/                RTL、仿真、SoC、综合顶层生成入口
src/test/scala/       ScalaTest / ChiselTest
sim/                  Verilator、VCS 及存储模型配套代码
test/                 独立 RTL testbench 与回归资产
tools/perf/           仿真性能计数器、运行与分析工具
tools/lsu/            LSU 验证入口
tools/u280/           FPGA / FireSim / 直接 XDMA 工具
workload/             workload 源码和镜像的本地放置目录
bootrom/              BootROM 源码
generators/           Rocket Chip、Chipyard 等子模块
difftest/、Utility/   DiffTest 与公共工具子模块
build/                生成结果、日志、波形、综合与 FPGA 工程
```

主构建系统为 **Mill 0.11.7、Scala 2.13.14、Chisel 6.7.0、Java 17**。建议使用 Linux，安装 C/C++ 编译器、Make、Python、设备树编译器 `dtc`，并准备以下工具：

| 工具 | 用途 |
| --- | --- |
| Verilator 5.044、zlib | 开源 RTL 仿真；Conda 环境提供主要依赖 |
| `riscv64-unknown-elf-*` | BootROM、裸机测试、CoreMark |
| `riscv64-linux-gnu-*` | Linux、OpenSBI 和用户态测试 init |
| NEMU shared interpreter | DiffTest 参考模型，需与本仓库 DiffTest 接口兼容 |
| VCS / Design Compiler | 商业仿真 / 综合，需要独立安装及许可证 |
| Vivado | U280 综合、实现、下载；现有板级脚本基于 2021.1 |

```bash
git clone --recurse-submodules https://github.com/VastCircle/chisel-superscalar.git
cd chisel-superscalar
git submodule update --init --recursive

conda env create -f environment.yml
conda activate chisel-superscalar
java -version
mill --version
verilator --version

source env.sh
export NEMU_HOME="${NEMU_HOME:-$PWD/../xs-env/NEMU}"
export REF_SO="$NEMU_HOME/build-shared/riscv64-nemu-interpreter-so"
test -f "$REF_SO"
```

`NEMU_HOME` 可指向其他位置。`REF_SO` 必须是按 NEMU 文档编译的共享解释器，不能用普通 NEMU 可执行文件替代。仓库不再携带机器相关的 NEMU 二进制。

**外部 workload 并非随 clone 自动提供。** `workload/riscv-tests`、`workload/riscv-coremark`、Linux、OpenSBI 和生成镜像通常位于被忽略的本地目录。可分别参考 [riscv-tests](https://github.com/riscv-software-src/riscv-tests)、[riscv-coremark](https://github.com/riscv-boom/riscv-coremark)、[Linux](https://www.kernel.org/) 和 [OpenSBI](https://github.com/riscv-software-src/opensbi) 准备源码；裸机运行时还需要适配本工程的 UART、链接地址和退出协议。下面的 workload 构建命令以这些源码及适配已就绪为前提。

## RTL 生成与单元测试

```bash
mill compileAll

# 裸核 RTL：build/SimTop.sv
make sim-verilog CORE_CONFIG=three-wide-fetch8 STORAGE=sram

# 完整 SoC RTL：build/soc/SimTop.sv；同时构建 BootROM
make soc-sim-verilog CORE_CONFIG=three-wide-fetch8 STORAGE=sram

# 聚焦运行一个测试 / 运行完整测试集
mill superscalar.test.testOnly superscalar.CoreTest
mill superscalar.test
```

也可直接调用生成器，例如：

```bash
mill superscalar.runMain top.GenerateSimTop \
  --core-config three-wide-fetch8 --storage sram --target-dir build
```

顶层 Makefile 中 `compile`、`test`、`verilog` 等部分旧入口仍调用 SBT；新开发使用上述 Mill 命令。完整测试集会先编译所有测试，单个测试与整套回归应分别记录结果。

## Verilator 与 VCS

以下 `IMAGE` 选用链接在 `0x80000000` 的 ELF 或对应裸二进制，例如下一节生成的 `qsort.riscv`。裸核与 SoC 仿真器、以及不同配置生成的 DiffTest 头文件不能混用。

### Verilator

```bash
export IMAGE="$PWD/workload/riscv-tests/benchmarks/qsort.riscv"

# 裸核
make emu CORE_CONFIG=three-wide-fetch8 STORAGE=sram EMU_TRACE=fst -j2
./build/verilator-compile/emu -i "$IMAGE" --diff "$REF_SO" -C 10000000

# SoC
make soc-emu CORE_CONFIG=three-wide-fetch8 STORAGE=sram EMU_TRACE=fst -j2
./build/soc/build/verilator-compile/emu \
  -i "$IMAGE" --diff "$REF_SO" -C 10000000 -- +uart_tx=0
```

`+uart_tx=0` 使用仿真 UART 输出路径。抓波形可在模拟器选项中增加 `--dump-wave-full --wave-path "$PWD/build/latest.fst"`，并放在 `--` 分隔符之前；FST 可用 GTKWave 查看。长 workload 建议先缩小问题范围，再开启全量波形。

### VCS

将 `vcs` 放入 `PATH`，或向 Make 传入 `VCS` / `VCS_HOME`：

```bash
make vcs-emu CORE_CONFIG=three-wide-fetch8 STORAGE=sram -j2
./build/simv +workload="$IMAGE" +diff="$REF_SO" +max-cycles=10000000

make soc-vcs-emu CORE_CONFIG=three-wide-fetch8 STORAGE=sram -j2
./build/soc/build/simv \
  +workload="$IMAGE" +diff="$REF_SO" +max-cycles=10000000 +uart_tx=0
```

VCS 使用 `+workload` / `+diff` 等 plusargs，Verilator 使用 `-i` / `--diff`，两者命令行不同。VCS 的 `+no-diff` 可用于关闭比较的观察运行，不能据此宣称差分验证通过。性能计数器分析优先使用下面的专用 VCS 构建脚本，它同时设置 DPI step 所需的时间精度。

## 典型 workload

### ISA 回归

准备已适配的 `workload/riscv-tests` 后，可先编译整数及乘除分组：

```bash
make -C workload/riscv-tests/isa rv64ui rv64um

# 裸核 Verilator：先按上节构建 emu
make riscv-test-rv64 CORE_CONFIG=three-wide-fetch8 STORAGE=sram REF_SO="$REF_SO"

# SoC Verilator
make soc-riscv-test-rv64 CORE_CONFIG=three-wide-fetch8 STORAGE=sram REF_SO="$REF_SO"

# SoC VCS：先构建模拟器，再明确开启 DiffTest
make soc-vcs-emu CORE_CONFIG=three-wide-fetch8 STORAGE=sram -j2
make soc-vcs-riscv-test-rv64 CORE_CONFIG=three-wide-fetch8 STORAGE=sram \
  SOC_VCS_DIFF=1 SOC_VCS_REF_SO="$REF_SO"
```

`riscv-test-rv64` 当前聚合 `rv64ui` / `rv64um`，不表示运行所有 RV64 扩展。可用 `soc-riscv-test-rv64ua-p`、`soc-riscv-test-rv64uc-p` 等目标选择已编译的其他分组。原生 SoC VCS 批量目标默认 `SOC_VCS_DIFF=0`，做功能回归时务必显式置 1。非对齐访存等测试还需核对实现与测试所要求的异常语义。

日志分别位于 `build/riscv-tests/`、`build/soc/riscv-tests/` 和 `build/soc/riscv-tests-vcs/`，可用 `make soc-riscv-test-errors GROUP=rv64ui-p` 查看对应失败列表。

裸机测试通常通过 **`a0=退出码` + `.word 0x0005006b`** 向 CPU / NEMU 报告结束。上游只写 `tohost` 的运行时需要移植这个约定；FireSim 的 HTIF 退出协议另见后文。

### qsort 等整数 benchmark

使用不依赖 F/D 扩展的编译参数：

```bash
make -C workload/riscv-tests/benchmarks \
  XLEN=64 ABI=lp64 RISCV_MARCH=rv64imac \
  median.riscv qsort.riscv rsort.riscv towers.riscv vvadd.riscv \
  memcpy.riscv multiply.riscv dhrystone.riscv pmp.riscv

./build/soc/build/verilator-compile/emu \
  -i workload/riscv-tests/benchmarks/qsort.riscv \
  --diff "$REF_SO" -C 10000000 -- +uart_tx=0
```

其他 ELF 可替换 `-i` 逐个运行。`benchmarks/common` 中的链接脚本、UART 和结束函数需要采用本工程移植版本；上游默认的 `rv64gc` / `lp64d` 不是本核的目标配置。

### CoreMark 与性能分析

CoreMark 源码放在 `workload/riscv-coremark/`，包括其 `coremark/` 子模块和已移植的 `riscv64-baremetal/` 端口。构建 helper 使用 `rv64imac` / `lp64`、`-O2`，在独立目录复制端口并加入周期、指令数和结束标记，不修改 CoreMark 算法。当前脚本还依赖 `/usr/include/newlib` 下的头文件。

```bash
# 1 次用于仿真分析；换成 10、1000 等可增加运行长度。
# 输出目录已有 ELF 时 helper 会拒绝覆盖，请为新实验使用新目录。
VCS_PERF_MARKERS=1 bash tools/u280/difftest/build_perf_coremark.sh \
  1 "$PWD/build/coremark/iterations-1"
```

输出为 `coremark.bare.riscv` 和记录迭代数、编译端口及哈希的 `workload-manifest.json`。先检查 CRC、退出码及 DiffTest，再讨论性能。

为 SoC 仿真开启细粒度性能计数器：

```bash
perf_dir="$PWD/build/perf-three-wide-fetch8"
mkdir -p "$perf_dir/design"
make bootrom CORE_CONFIG=three-wide-fetch8 STORAGE=sram
NOOP_HOME="$perf_dir/design" mill -i superscalar.runMain top.GenerateSocSimTop \
  --core-config three-wide-fetch8 --storage sram --difftest-config B \
  --perf-counters --target-dir "$perf_dir/design"
bash tools/perf/build_vcs.sh "$perf_dir/design"

python3 tools/perf/run_vcs.py \
  --simv "$perf_dir/design/build/simv" \
  --image "$PWD/build/coremark/iterations-1/coremark.bare.riscv" \
  --reference "$REF_SO" --output "$perf_dir/runs/coremark-1" \
  --max-cycles 10000000 --timeout 7200

python3 tools/perf/analyze_vcs_counters.py \
  "$perf_dir/runs/coremark-1/sim.log" \
  --counter-log "$perf_dir/runs/coremark-1/counters.log" \
  --run-metadata "$perf_dir/runs/coremark-1/run.json" \
  --coremark-iterations 1 --json "$perf_dir/runs/coremark-1/analysis.json"
```

运行器保留命令、镜像/参考模型哈希和退出状态。计数器可分析取指供给、FTQ / IBuffer、重命名阻塞、IQ 发射与唤醒、提交、分支预测、缓存查询和 load 重放；具体口径见 [性能工具](tools/perf/README.md)、[细粒度计数器](tools/perf/DETAILED-COUNTERS.md) 和 [分支准确率](tools/perf/BPU-ACCURACY.md)。

IPC 必须用同一测量窗口的 `instret / cycles`。CoreMark/MHz 可由 `迭代数 × 10^6 / CoreMark计时周期数` 计算；UART 窗口还包含标记和读取 CSR 的开销，不能与更窄的 CoreMark 计时窗口混算。构建 helper 中的 50 MHz 用于时间换算，并不代表 RTL 仿真的真实物理频率；短迭代用于诊断，正式评分还需满足 CoreMark 的运行时长与验证要求。仿真内存模型也不等同于板上 DDR 延迟。

### Linux / OpenSBI / 可退出 init

默认源码布局为 `workload/linux-6.6.0-superscalar/` 和 `workload/opensbi/`，也可通过 `LINUX_WORKDIR` / `OPENSBI_WORKDIR` 指向自己的移植版本。Linux 构建还需要常规内核依赖，例如 `bc`、Bison、Flex、OpenSSL 和 ELF 开发包。

下面先生成一个内存冒烟测试 initramfs，再创建不含个人路径的配置片段。这个 `/init` 会运行测试、打印结果并请求关机，适合判断是否真正完成启动；它不是 BusyBox 交互式根文件系统。

```bash
mkdir -p build/linux
python3 tools/u280/difftest/build_linux_test_initramfs.py \
  --output build/linux/linux-test-initramfs.cpio.gz

cat > build/linux/superscalar.fragment <<EOF
CONFIG_INITRAMFS_SOURCE="$PWD/build/linux/linux-test-initramfs.cpio.gz"
CONFIG_CMDLINE="console=ttySIF0,115200 earlycon=sbi rdinit=/init loglevel=8"
CONFIG_CMDLINE_FORCE=y
CONFIG_RISCV_SBI_V01=y
CONFIG_SERIAL_EARLYCON_RISCV_SBI=y
CONFIG_SERIAL_SIFIVE=y
CONFIG_SERIAL_SIFIVE_CONSOLE=y
CONFIG_NONPORTABLE=y
CONFIG_PHYS_RAM_BASE_FIXED=y
CONFIG_PHYS_RAM_BASE=0x80000000
# CONFIG_EFI is not set
# CONFIG_RISCV_ISA_C is not set
EOF

# soc-dts 生成 DTS；随后显式编译 DTB
make soc-dts CORE_CONFIG=three-wide-fetch8 STORAGE=sram
dtc -I dts -O dtb \
  -o build/soc/dts/superscalar.system.SuperscalarBringupConfig.dtb \
  build/soc/dts/superscalar.system.SuperscalarBringupConfig.dts

make linux-payload CORE_CONFIG=three-wide-fetch8 STORAGE=sram \
  LINUX_CONFIG_FRAGMENT="$PWD/build/linux/superscalar.fragment" \
  LINUX_CROSS_COMPILE=riscv64-linux-gnu- \
  OPENSBI_CROSS_COMPILE=riscv64-linux-gnu-

./build/soc/build/verilator-compile/emu \
  -i workload/opensbi/build/platform/generic/firmware/fw_payload.bin \
  --diff "$REF_SO" -C 1000000000 -- +uart_tx=0
```

`linux-payload` 构建内核 `Image`，再将其与 DTB 封装到 OpenSBI `fw_payload.bin`；它要求 DTB 已存在。也可分别执行 `linux-image` 和 `opensbi-payload`，或用 `FW_FDT_PATH` 指定设备树。现有内核构建目标会重新应用 defconfig / fragment，并禁用 EFI 和内核 RVC；这属于 bring-up 配置，并不表示硬件不支持压缩指令。

检查串口中 OpenSBI、Linux、`/init` 测试结果及关机行为。Linux 运行时间远长于裸机测试，应结合提交进度、UART 和 DiffTest 日志判断状态，而非仅依据进程是否还在运行。

## Design Compiler 与 SRAM

### 生成综合输入

```bash
mill superscalar.runMain top.GenerateDCCoreTop \
  --core-config three-wide-fetch8 --storage sram --target-dir build/dc/rtl

# 需要完整 SoC、拆分 RTL 与存储器清单时
make soc-sim-collateral CORE_CONFIG=three-wide-fetch8 STORAGE=sram \
  SOC_COLLATERAL_SRAM_TECH=behavioral
```

SoC collateral 位于 `build/soc/collateral/`，包含 `filelist.f`、用于仿真的 `difftest.f` / `vcs.f`、`metadata/seq_mems.json` 和 `seq_mems.conf`。`sram` 仅选择同步存储语义；绑定真实工艺宏还需要匹配深度、位宽、mask、端口和读延迟，并提供宏的 Verilog / Liberty / LEF 等视图。

可先验证拆分后的 RTL：

```bash
make soc-collateral-vcs-riscv-test-rv64 \
  CORE_CONFIG=three-wide-fetch8 STORAGE=sram \
  SOC_COLLATERAL_SRAM_TECH=behavioral SOC_COLLATERAL_VCS_REF_SO="$REF_SO"
```

已有 TSMC28 集成入口 `SOC_COLLATERAL_SRAM_TECH=tsmc28`，但工艺编译器和库文件需要在本地另行提供；它们不随 GitHub 仓库分发。更换配置后必须重新生成存储清单及对应宏包装，不能复用旧配置的宽度或 mask 元数据。

### 运行 DC

DC 需要本地 PDK、标准单元 `.db`、SRAM `.db` 和约束脚本。当前没有通用 `make dc` 目标；[prepare_dccore_dc.py](tools/prepare_dccore_dc.py) 的旧配置选项也尚未覆盖 `three-wide-fetch8`，不能直接套用到本配置的 SRAM 映射。

若先评估逻辑综合，可显式生成 **`reg` 版本**，在本地 DC 脚本中读取 `DCCoreTop.sv`、设置库和时钟后综合：

```bash
mill superscalar.runMain top.GenerateDCCoreTop \
  --core-config three-wide-fetch8 --storage reg --target-dir build/dc/reg-rtl

# DC_SCRIPT 由本地工艺集成提供，需读取以上 RTL、指定库和约束。
: "${DC_SCRIPT:?请设置本地 DC 综合脚本路径}"
set -o pipefail
dc_shell -f "$DC_SCRIPT" | tee build/dc/dc.log
```

脚本的主要步骤为 `analyze -format sverilog` → `elaborate DCCoreTop` → `link` / `check_design` → `create_clock` 与 IO 约束 → `compile_ultra` → `report_area` / `report_timing` / `report_qor`，最后导出网表和 SDC。DCCoreTop 的中断在封装中固定，复位 PC 为 `0x80000000`，应按裸核接口施加约束。`reg` 版本会把存储结构实现为寄存器，面积不能当作 SRAM 宏版本的面积；正式 ASIC 评估应完成宏绑定后再综合。

## U280 FPGA

### 两条流程

| 流程 | 主要入口 | 主机与 FPGA 的约定 |
| --- | --- | --- |
| 直接 XDMA DiffTest / 性能模式 | [tools/u280/difftest](tools/u280/difftest) | 真实 SoC 接 DDR；BAR 控制/装载，C2H 传输 DiffTest；性能模式使用独立 mailbox |
| FireSim / Golden Gate | [tools/u280/README.md](tools/u280/README.md) | 对目标设计进行仿真变换，经 bridge 和 FireSim driver 运行 |

两者都可通过 XDMA 使用 PCIe，但 workload 装载、复位、数据帧和结束协议不同。FireSim 的 host、bitstream 与 HTIF 程序不能直接替换直接 XDMA DiffTest 的对应部分。FireSim 文档中的频率和实测状态属于其记录的工程版本。

### 直接 XDMA：生成与实现

下面生成 `three-wide-fetch8` 的 FPGA SoC 输入：

```bash
export U280_DIFFTEST_BUILD_DIR="$PWD/build/u280-difftest"
mkdir -p "$U280_DIFFTEST_BUILD_DIR/rtl"
make bootrom CORE_CONFIG=three-wide-fetch8 STORAGE=sram
NOOP_HOME="$U280_DIFFTEST_BUILD_DIR" mill -i superscalar.runMain top.GenerateSocSimTop \
  --core-config three-wide-fetch8 --storage sram --hardware-memory \
  --difftest-config BF --target-dir "$U280_DIFFTEST_BUILD_DIR/rtl"
```

生成结果、DiffTest 头文件、主机程序和板级包装层必须配套。**当前受跟踪的 `U280DiffSoc.sv` / ILA Tcl 中仍有固定队列及 ROB 调试位宽；换成本文配置时，需要对照生成的 `u280Debug` 端口适配并检查截断告警。以下 Vivado 步骤以包装层已匹配为前提，不是任意配置的一键适配器。**

```bash
vivado -mode batch -source tools/u280/difftest/create_system.tcl
vivado -mode batch -source tools/u280/difftest/synth_system.tcl
vivado -mode batch -source tools/u280/difftest/impl_system.tcl

bash tools/u280/difftest/build_linux_host.sh
```

Vivado 工程位于 `$U280_DIFFTEST_BUILD_DIR/vivado/`，bitstream 位于其 implementation run 目录，配套调试探针为 `.ltx`。检查综合、实现及最终时序报告后，通过 Vivado Hardware Manager 选择目标板卡下载 `.bit`；抓 ILA 时加载同一次构建的 `.ltx`。生成 bitstream 与下载到板卡是两个独立步骤。

`build_linux_host.sh` 当前固定使用 `build/u280-difftest` 作为设计目录；自定义 `U280_DIFFTEST_BUILD_DIR` 时，还需同步主机构建的 `DESIGN_DIR`，不能只修改 Vivado 目录。50 MHz 是当前直接 XDMA Tcl 的目标频率，功能运行成功也不替代时序收敛检查。

### 装载、复位与验证

直接 XDMA 的主要通路为：

- `/dev/xdmaN_bypass`：映射 DDR 装载窗口，写入镜像并回读；高地址镜像由 staging 工具处理。
- `/dev/xdmaN_user`：GPIO 复位及性能 mailbox 控制。
- `/dev/xdmaN_c2h_0`：接收硬件 DiffTest 数据流，按该构建生成的布局解析并驱动 NEMU。

下载后先用 `lspci -D -k` 和设备节点核对目标卡及 `N`。驱动枚举编号可能变化；进程需要相应设备访问权限，可使用设备所属组 / udev 规则，或只对运行命令使用 `sudo env`。

```bash
export XDMA_ID=1  # 按本次枚举结果设置
sudo env DIFFTEST_XDMA_ID="$XDMA_ID" \
  "$PWD/build/u280-difftest/build/fpga-host-linux-watch" \
  --diff "$REF_SO" \
  -i "$PWD/build/coremark/iterations-1/coremark.bare.riscv" --max-instrs 100000000
```

主机应在核复位期间装载镜像，校验回读，处理复位前的残留数据，再释放核并接收 DiffTest。只读到 GPIO 写入值，不能单独证明所有流水线和传输状态均已正确复位；DDR 回读成功也只证明该窗口的数据一致。短 DMA read 应由主机协议正确处理，不能把任意读取边界直接当作完整 DiffTest 帧边界。

Linux 板上运行入口是 [run_linux.py](tools/u280/difftest/run_linux.py)，可设置 `--kernel`、`--initramfs`、`--host`、`--xdma-id`、超时及输出目录。它会装载高地址镜像并保留 `result.json`、主机日志和控制台输出。**运行前需匹配板上设备树：当前 `u280-linux.dts` 模板仍记录 60 MHz，而上述工程目标为 50 MHz，应同步 CPU、UART 和 timebase 的实际时钟。** 该 runner 的 NEMU 路径目前也按相邻 `xs-env/NEMU` 布局选择，不读取前文的 `REF_SO`；其他布局需先适配 runner。DDR 复位后不会自动清零，做差分时还要确保 DUT / REF 对未装载内存的初始内容一致。

### 连续时钟性能模式

验证模式会受 DiffTest 流的背压及门控影响；仅关闭 NEMU 比较，不一定解除硬件端门控。评估板上性能应使用支持性能 mailbox 的 bitstream 和 [run_perf.py](tools/u280/difftest/run_perf.py)：

```bash
bash tools/u280/difftest/build_perf_coremark.sh \
  5000 "$PWD/build/coremark/iterations-5000"
sudo python3 tools/u280/difftest/run_perf.py \
  build/coremark/iterations-5000/coremark.bare.riscv \
  --iterations 5000 --xdma-id "$XDMA_ID" \
  --output build/coremark/u280-run-5000 --timeout 600
```

运行器检查模式切换、50 MHz mailbox、连续时钟、结束标记和结果。迭代数应足够长，具体由运行结果判断；较短冒烟测试可用 `--allow-short`，不作为正式成绩。协议和测量边界见 [U280 性能模式](tools/u280/difftest/PERFORMANCE.md)，其中历史配置参数不替代本文的配置表。

## 调试与开发约定

先用单元测试及 RTL DiffTest 复现功能问题，再使用 VCS 性能计数器定位供指、预测、发射或访存瓶颈。FPGA 调试可通过导出的提交/队列状态及 ILA 抓取停顿附近信号；ILA 的深度、触发条件和探针必须在生成 bitstream 前确定。LSU 专项验证入口见 [tools/lsu/README.md](tools/lsu/README.md)，BTB 更新设计见 [docs/BTB-UPDATES.md](docs/BTB-UPDATES.md)。

修改前阅读 [CONTRIBUTING.md](CONTRIBUTING.md)、[AGENTS.md](AGENTS.md) 和统一的 [BOOM 风格命名规范](docs/NAMING.md)；历史改名映射见 [NAMING-MIGRATION.md](docs/NAMING-MIGRATION.md)。硬件信号使用 `snake_case`，Scala 配置/构造辅助方法使用 `lowerCamelCase`，类型使用 `PascalCase`。

生成 RTL、模拟器、镜像、波形、EDA 日志和 FPGA 工程放在 `build/`；临时归档放在被 Git 忽略的 `tmp/`。提交源码、脚本、配置及可复现的说明，避免提交个人绝对路径、EDA 工艺库和生成二进制。每次实验记录源码版本、`CORE_CONFIG`、存储实现、镜像及参考模型版本；修改子模块时同时保留其准确版本和所需补丁。
