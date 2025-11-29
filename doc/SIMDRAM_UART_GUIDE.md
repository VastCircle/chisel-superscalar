# SimDRAM 和 UART 使用指南

本文档介绍如何使用 SimDRAM 和 UART 进行 Verilator 仿真。

## 概述

### SimDRAM
SimDRAM 是一个用于 Verilator 仿真的内存模拟器，通过 DPI-C 接口与 Verilog 代码交互。

**特性：**
- 128MB 内存空间
- 支持加载二进制镜像文件（.bin）
- 支持加载 hex 格式程序（.hex）
- 提供内存转储功能用于调试

**内存映射：**
- 基地址：`0x80000000`
- 大小：128MB（0x80000000 - 0x87FFFFFF）

### SimUART
SimUART 是一个简单的串口模拟器，用于将处理器输出显示到终端。

**特性：**
- 字符输出到终端
- 可选的日志文件记录
- 内存映射 I/O 接口

**内存映射：**
- 基地址：`0x10000000`
- TX 数据寄存器：`0x10000000`（写入发送字符）
- 状态寄存器：`0x10000004`（读取状态，bit 0 = TX ready）

## 构建和运行

### 1. 生成 Verilog 代码

```bash
# 在项目根目录
sbt "runMain superscalar.GenerateVerilogSim"
```

这将生成 `generated/SuperscalarCoreWithSimPeripherals.sv`。

### 2. 构建仿真器

```bash
cd sim
cp Makefile.new Makefile
make clean
make
```

构建完成后，可执行文件位于 `sim/build/simulation`。

### 3. 运行仿真

#### 方式 1：交互式模式（无程序）

```bash
cd sim
./build/simulation
```

在交互式界面中使用 `load` 命令加载程序。

#### 方式 2：直接加载程序

```bash
# 加载 hex 文件
./build/simulation test_programs/hello.hex

# 加载二进制文件
./build/simulation program.bin

# 指定加载地址
./build/simulation program.bin -a 0x80000000
```

#### 方式 3：启用波形跟踪

```bash
./build/simulation test_programs/hello.hex -w
```

波形文件将保存为 `wave.vcd`，可用 GTKWave 查看。

## 交互式命令

在仿真器中可以使用以下命令：

### 基本命令

- `help` - 显示帮助信息
- `q` / `quit` - 退出仿真

### 执行控制

- `c [N]` - 持续运行（或运行 N 个周期）
  ```
  (sim) c 1000      # 运行 1000 个周期
  (sim) c           # 持续运行直到按 Ctrl+C
  ```

- `s [N]` - 单步执行（默认 1 个周期）
  ```
  (sim) s           # 单步执行 1 个周期
  (sim) s 10        # 单步执行 10 个周期
  ```

### 内存操作

- `x ADDR [N]` - 查看内存（N 为字数，默认 4）
  ```
  (sim) x 0x80000000        # 查看地址 0x80000000 开始的 4 个字
  (sim) x 0x80000000 16     # 查看 16 个字
  ```

- `load FILE [ADDR]` - 加载程序到内存
  ```
  (sim) load test.hex                # 加载到默认地址 0x80000000
  (sim) load test.bin 0x80001000     # 加载到指定地址
  ```

### 信息查询

- `info r` - 显示寄存器状态
- `info w` - 显示监视点（待实现）

## 编写程序

### UART 输出示例（汇编）

```assembly
# 向 UART 输出 "Hello"
.text
    # Load UART base address
    li t0, 0x10000000
    
    # Output 'H'
    li t1, 'H'
    sw t1, 0(t0)
    
    # Output 'e'
    li t1, 'e'
    sw t1, 0(t0)
    
    # Output 'l'
    li t1, 'l'
    sw t1, 0(t0)
    
    # Output 'l'
    li t1, 'l'
    sw t1, 0(t0)
    
    # Output 'o'
    li t1, 'o'
    sw t1, 0(t0)
    
    # Output newline
    li t1, '\n'
    sw t1, 0(t0)
    
    # Infinite loop
loop:
    j loop
```

### Hex 文件格式

每行一个 32 位十六进制数（指令）：

```
# 这是注释
00001297    # li t0, 0x10000000
00028293
04800313    # li t1, 'H'
0062a023    # sw t1, 0(t0)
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

int main() {
    puts("Hello from RISC-V!\n");
    
    // 计算示例
    int a = 10, b = 20;
    int sum = a + b;
    
    // 你需要实现整数到字符串的转换来输出结果
    
    while (1);  // 无限循环
    return 0;
}
```

编译：
```bash
riscv64-unknown-elf-gcc -march=rv64i -mabi=lp64 -nostdlib -T link.ld -o program.elf program.c
riscv64-unknown-elf-objcopy -O binary program.elf program.bin
```

## 调试技巧

### 1. 查看程序是否正确加载

```
(sim) x 0x80000000 16
```

检查内存中的指令是否正确。

### 2. 单步执行观察 PC

```
(sim) s
周期 1, PC = 0x80000000
(sim) s
周期 2, PC = 0x80000004
```

### 3. 波形调试

使用 `-w` 选项启用波形跟踪，然后用 GTKWave 查看：

```bash
./build/simulation test.hex -w
gtkwave build/wave.vcd
```

### 4. UART 输出日志

UART 输出会实时显示在终端。输出会在两个标记之间：

```
--- UART 输出开始 ---
Hello from RISC-V!
--- UART 输出结束 ---
```

## DPI-C 接口详解

### SimDRAM DPI-C 函数

在 C++ 代码中：

```cpp
extern "C" {
    long long simdram_read(long long addr);
    void simdram_write(long long addr, long long data, char mask);
}
```

在 Verilog 中：

```verilog
import "DPI-C" function longint simdram_read(input longint addr);
import "DPI-C" function void simdram_write(input longint addr, input longint data, input byte mask);
```

### SimUART DPI-C 函数

在 C++ 代码中：

```cpp
extern "C" {
    void uart_putchar(char ch);
}
```

在 Verilog 中：

```verilog
import "DPI-C" function void uart_putchar(input byte ch);
```

## 常见问题

### Q: 为什么 UART 没有输出？

A: 检查以下几点：
1. 确认写入的地址是 `0x10000000`
2. 确认写入的是字节值（0-255）
3. 检查处理器是否正确执行到 store 指令

### Q: 如何查看内存内容？

A: 使用 `x` 命令：
```
(sim) x 0x80000000 16
```

### Q: 程序加载后没有执行？

A: 检查：
1. PC 初始值是否正确（应该是 0x80000000）
2. 复位是否正确
3. 使用单步命令观察 PC 变化

### Q: 如何停止持续运行？

A: 按 Ctrl+C 会停止当前命令，但不会退出仿真器。

## 高级用法

### 自定义内存大小

在 `SimDRAM.scala` 中修改：

```scala
class SimDRAM(memSize: Long = 256L * 1024 * 1024)  // 改为 256MB
```

### 添加更多外设

1. 创建新的 BlackBox 模块（类似 SimUART）
2. 在 `CoreWithSimPeripherals.scala` 中添加地址解码
3. 在 C++ 中实现 DPI-C 函数

### UART 日志记录

在 `sim_main_new.cpp` 中启用日志：

```cpp
uart = new SimUART();
uart->enable_logging("uart_output.log");
```

## 项目结构

```
chisel-superscalar/
├── src/main/scala/superscalar/
│   ├── SimDRAM.scala              # SimDRAM 模块定义
│   ├── SimUART.scala              # UART 模块定义
│   ├── CoreWithSimPeripherals.scala   # 顶层集成模块
│   └── GenerateVerilogSim.scala   # Verilog 生成脚本
├── sim/
│   ├── csrc/
│   │   ├── simdram.h/cpp          # SimDRAM C++ 实现
│   │   ├── simuart.h/cpp          # UART C++ 实现
│   │   └── sim_main_new.cpp       # 仿真主程序
│   ├── test_programs/             # 测试程序
│   └── Makefile.new               # 构建脚本
└── generated/
    └── SuperscalarCoreWithSimPeripherals.sv  # 生成的 Verilog
```

## 参考资料

- [Verilator 用户手册](https://verilator.org/guide/latest/)
- [DPI-C 标准](https://www.accellera.org/images/downloads/standards/systemverilog/SystemVerilog_3.1a.pdf)
- [RISC-V 指令集手册](https://riscv.org/technical/specifications/)

