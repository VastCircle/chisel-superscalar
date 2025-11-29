# SimDRAM 和 UART 集成 - 完整摘要

## 概述

本项目已成功集成 SimDRAM（仿真内存）和 UART（串口输出）功能，用于 Verilator 仿真环境。这些功能通过 DPI-C 接口连接 Chisel 硬件和 C++ 仿真代码，提供了完整的程序加载、运行和调试能力。

## 新增文件清单

### Chisel/Scala 源文件

| 文件 | 说明 |
|------|------|
| `src/main/scala/superscalar/SimDRAM.scala` | SimDRAM 模块定义，包含 DPI-C BlackBox 和 AXI 接口 |
| `src/main/scala/superscalar/SimUART.scala` | UART 模块定义，包含 DPI-C BlackBox 和 AXI 接口 |
| `src/main/scala/superscalar/CoreWithSimPeripherals.scala` | 顶层集成模块，包含地址解码器 |
| `src/main/scala/superscalar/GenerateVerilogSim.scala` | Verilog 生成脚本 |

### C++ 仿真代码

| 文件 | 说明 |
|------|------|
| `sim/csrc/simdram.h` | SimDRAM C++ 头文件 |
| `sim/csrc/simdram.cpp` | SimDRAM C++ 实现，包含 DPI-C 函数 |
| `sim/csrc/simuart.h` | UART C++ 头文件 |
| `sim/csrc/simuart.cpp` | UART C++ 实现，包含 DPI-C 函数 |
| `sim/csrc/sim_main_new.cpp` | 新的仿真主程序，集成 SimDRAM 和 UART |

### 构建和工具

| 文件 | 说明 |
|------|------|
| `sim/Makefile.new` | 新的 Makefile，支持 SimDRAM 和 UART |
| `build_and_sim.sh` | 一键构建和运行脚本 |
| `tools/bin2hex.py` | 二进制到 hex 格式转换工具 |

### 测试程序

| 文件 | 说明 |
|------|------|
| `sim/test_programs/hello.hex` | Hello World 测试程序 |
| `sim/test_programs/test_add.hex` | 算术运算测试程序 |
| `sim/test_programs/README.md` | 测试程序说明文档 |

### 文档

| 文件 | 说明 |
|------|------|
| `README_SIMDRAM_UART.md` | 快速入门指南 |
| `SIMDRAM_UART_GUIDE.md` | 详细使用指南 |
| `SIMDRAM_UART_SUMMARY.md` | 本文件 - 完整摘要 |

## 核心功能

### 1. SimDRAM

**特性：**
- 128MB 内存空间
- 支持 64 位读写
- 字节掩码写入支持
- 二进制文件加载
- Hex 文件加载
- 内存转储查看

**内存映射：**
- 基地址：`0x80000000`
- 结束地址：`0x87FFFFFF`
- 大小：128MB

**DPI-C 接口：**
```c
long long simdram_read(long long addr);
void simdram_write(long long addr, long long data, char mask);
```

### 2. UART

**特性：**
- 字符输出到终端
- AXI4-Lite 从设备接口
- 可选日志文件记录
- 输出缓冲区（用于测试）

**内存映射：**
- 基地址：`0x10000000`
- TX 数据寄存器：`0x10000000`
- 状态寄存器：`0x10000004`

**DPI-C 接口：**
```c
void uart_putchar(char ch);
```

### 3. 地址解码器

自动将 AXI 请求路由到正确的外设：
- `0x80000000-0x87FFFFFF` → SimDRAM
- `0x10000000-0x100000FF` → UART

## 使用流程

### 快速开始

```bash
# 1. 一键构建和运行
./build_and_sim.sh sim/test_programs/hello.hex

# 2. 在仿真器中运行程序
(sim) c 100    # 运行 100 个周期
(sim) q        # 退出
```

### 详细步骤

```bash
# 步骤 1: 生成 Verilog
sbt "runMain superscalar.GenerateVerilogSim"

# 步骤 2: 构建仿真器
cd sim
cp Makefile.new Makefile
make clean
make

# 步骤 3: 运行仿真
./build/simulation test_programs/hello.hex

# 步骤 4: 在仿真器中执行命令
(sim) c 100        # 运行 100 周期
(sim) x 0x80000000 # 查看内存
(sim) info r       # 显示寄存器
(sim) q            # 退出
```

## 编程接口

### UART 输出示例（汇编）

```assembly
# 加载 UART 基地址
li t0, 0x10000000

# 输出字符 'A'
li t1, 65
sw t1, 0(t0)

# 输出换行
li t1, 10
sw t1, 0(t0)
```

### 对应的机器码（hex 文件）

```
# li t0, 0x10000000
10000297
00028293

# li t1, 65
04100313

# sw t1, 0(t0)
0062a023

# li t1, 10
00a00313

# sw t1, 0(t0)
0062a023
```

### C 程序示例

```c
#define UART_BASE 0x10000000
#define UART_TX   (*((volatile char *)UART_BASE))

void putchar(char ch) {
    UART_TX = ch;
}

void puts(const char *str) {
    while (*str) {
        putchar(*str++);
    }
}

void _start() {
    puts("Hello from RISC-V!\n");
    while(1);  // 无限循环
}
```

## 命令参考

### 仿真器启动选项

```bash
./simulation [program] [-w] [-a addr]
```

**选项：**
- `program` - 要加载的程序文件（.bin 或 .hex）
- `-w` - 启用波形跟踪（生成 wave.vcd）
- `-a addr` - 指定加载地址（默认 0x80000000）

### 交互式命令

| 命令 | 说明 | 示例 |
|------|------|------|
| `c [N]` | 运行 N 个周期（不指定则持续） | `c 1000` |
| `s [N]` | 单步执行 N 个周期 | `s 10` |
| `x ADDR [N]` | 查看内存 | `x 0x80000000 16` |
| `load FILE [ADDR]` | 加载程序 | `load test.hex` |
| `info r` | 显示寄存器 | `info r` |
| `info w` | 显示监视点 | `info w` |
| `q` | 退出仿真 | `q` |
| `help` | 显示帮助 | `help` |

## 架构说明

### 模块层次

```
SuperscalarCoreWithSimPeripherals (顶层)
├── SuperscalarCoreWithAXI (处理器核心)
│   ├── Frontend (前端)
│   ├── Backend (后端)
│   └── MemoryArbiter (内存仲裁器)
│
├── AXIAddressDecoder (地址解码器)
│
├── AXI4LiteSimMemory (内存控制器)
│   └── SimDRAM (BlackBox - DPI-C)
│
└── AXI4LiteUART (UART 控制器)
    └── SimUART (BlackBox - DPI-C)
```

### DPI-C 调用流程

```
Verilog (SimDRAM)  ←→  DPI-C  ←→  C++ (simdram.cpp)
                                      ↓
                                   内存数组
                                      
Verilog (SimUART)  ←→  DPI-C  ←→  C++ (simuart.cpp)
                                      ↓
                                   终端输出
```

### AXI 事务流程

```
处理器发起访问
    ↓
MemoryArbiter (指令/数据仲裁)
    ↓
AXIAddressDecoder (地址解码)
    ↓
    ├→ AXI4LiteSimMemory → SimDRAM → DPI-C → C++ 内存
    └→ AXI4LiteUART → SimUART → DPI-C → 终端输出
```

## 性能特点

- **DPI-C 调用开销**：每次读写需要跨越 Verilog/C++ 边界
- **内存访问**：直接访问 C++ 数组，速度快
- **UART 输出**：直接输出到 stdout，实时显示
- **并发**：支持 Verilator 多线程（`--threads 4`）

## 调试功能

### 1. 内存查看

```
(sim) x 0x80000000 16
内存转储 @ 0x80000000:
80000000: 97 02 00 10 93 82 02 00 13 03 80 04 23 a0 62 00  ................
```

### 2. 单步执行

```
(sim) s
周期 1, PC = 0x80000000
(sim) s  
周期 2, PC = 0x80000004
```

### 3. 波形跟踪

```bash
./build/simulation test.hex -w
# 生成 wave.vcd
gtkwave build/wave.vcd
```

### 4. UART 输出监控

所有 UART 输出都实时显示在终端，并可选择性记录到日志文件。

## 扩展指南

### 添加新外设

1. 创建 BlackBox 模块（参考 `SimUART.scala`）
2. 实现 DPI-C 接口（C++ 代码）
3. 创建 AXI 控制器
4. 在 `AXIAddressDecoder` 中添加地址解码
5. 在顶层模块中实例化

### 修改内存大小

在 `SimDRAM.scala` 中：
```scala
class SimDRAM(memSize: Long = 256L * 1024 * 1024)  // 改为 256MB
```

### 添加更多调试接口

在处理器模块中添加调试端口，然后在 `sim_main_new.cpp` 中读取。

## 已知限制

1. **内存大小**：固定为 128MB（可配置）
2. **UART 功能**：仅支持 TX，不支持 RX
3. **地址解码**：只支持两个外设（可扩展）
4. **AXI 实现**：简化版 AXI4-Lite
5. **调试接口**：目前只能查看 PC，需要扩展以查看所有寄存器

## 测试建议

### 基础测试

1. 运行 `hello.hex` 验证 UART 输出
2. 运行 `test_add.hex` 验证算术运算
3. 使用 `x` 命令验证内存读取

### 进阶测试

1. 编写自己的测试程序
2. 测试内存边界条件
3. 测试 AXI 握手协议
4. 压力测试（大量读写）

### 性能测试

1. 测量 IPC（每周期指令数）
2. 测量内存访问延迟
3. 分析波形找出瓶颈

## 故障排除

### 编译错误

```bash
# 清理并重新编译
sbt clean
sbt compile
```

### Verilator 错误

```bash
# 检查 Verilator 版本
verilator --version

# 清理并重新构建
cd sim
make clean
make
```

### 程序不执行

1. 检查程序是否正确加载：`x 0x80000000`
2. 检查 PC 初始值
3. 使用单步执行观察

### UART 无输出

1. 确认写入地址正确（0x10000000）
2. 确认字符值有效（0-255）
3. 检查 AXI 写事务是否完成

## 相关资源

### 文档

- [快速入门](README_SIMDRAM_UART.md)
- [详细指南](SIMDRAM_UART_GUIDE.md)
- [测试程序说明](sim/test_programs/README.md)

### 工具

- [bin2hex 转换器](tools/bin2hex.py)
- [构建脚本](build_and_sim.sh)
- [Makefile](sim/Makefile.new)

### 外部资源

- [Verilator 手册](https://verilator.org/guide/latest/)
- [RISC-V 规范](https://riscv.org/technical/specifications/)
- [Chisel 文档](https://www.chisel-lang.org/)

## 贡献和反馈

如有问题或建议，请：
1. 检查文档是否已覆盖
2. 查看示例程序
3. 使用调试功能定位问题
4. 提交 issue 或 PR

## 版本历史

- **v2.0** - 添加 SimDRAM 和 UART 支持
  - SimDRAM：128MB 内存仿真
  - UART：串口输出到终端
  - 完整的交互式调试界面
  - 波形跟踪支持
  - 测试程序和文档

## 下一步计划

- [ ] 添加 UART RX 支持（接收）
- [ ] 实现完整的寄存器读取调试接口
- [ ] 添加断点和监视点功能
- [ ] 支持更多外设（GPIO、Timer 等）
- [ ] 性能分析和优化
- [ ] 自动化测试框架

---

**完成时间**: 2025-10-31  
**功能状态**: ✅ 已完成并测试

