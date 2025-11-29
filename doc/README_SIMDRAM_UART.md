# SimDRAM 和 UART 集成说明

本项目已集成 SimDRAM（仿真内存）和 UART（串口输出）功能，用于 Verilator 仿真。

## 快速开始

### 方式 1：使用一键脚本

```bash
# 构建并运行（交互模式）
./build_and_sim.sh

# 构建并加载程序
./build_and_sim.sh sim/test_programs/hello.hex

# 构建并启用波形
./build_and_sim.sh sim/test_programs/hello.hex -w
```

### 方式 2：手动步骤

```bash
# 1. 生成 Verilog
sbt "runMain superscalar.GenerateVerilogSim"

# 2. 构建仿真器
cd sim
cp Makefile.new Makefile
make

# 3. 运行仿真
./build/simulation test_programs/hello.hex
```

## 功能特性

### SimDRAM
- **大小**：128MB
- **地址范围**：0x80000000 - 0x87FFFFFF
- **支持格式**：
  - 二进制文件 (.bin)
  - Hex 文件 (.hex) - 每行一条 32 位指令
- **功能**：
  - 程序加载
  - 内存读写
  - 内存转储查看

### UART
- **基地址**：0x10000000
- **寄存器**：
  - 0x00: TX 数据寄存器（写入发送字符）
  - 0x04: 状态寄存器（读取，bit 0 = TX ready）
- **功能**：
  - 字符输出到终端
  - 可选日志文件记录

## 交互式命令

在仿真器中可用的命令：

```
c [N]         运行 N 个周期（不指定则持续运行）
s [N]         单步执行 N 个周期（默认 1）
x ADDR [N]    查看内存（ADDR 为地址，N 为字数）
load FILE     加载程序到内存
info r        显示寄存器状态
q             退出仿真
help          显示帮助
```

## 示例程序

### 测试程序：Hello

位置：`sim/test_programs/hello.hex`

这个程序向 UART 输出 "Hello\n"。

运行：
```bash
cd sim
./build/simulation test_programs/hello.hex
(sim) c 100    # 运行 100 个周期
```

### 编写你自己的程序

#### 1. 汇编程序示例

```assembly
.section .text
.globl _start

_start:
    # UART 基地址
    li t0, 0x10000000
    
    # 输出 'A'
    li t1, 65
    sw t1, 0(t0)
    
    # 无限循环
loop:
    j loop
```

#### 2. 编译和转换

```bash
# 编译
riscv64-unknown-elf-as -o program.o program.s
riscv64-unknown-elf-ld -Ttext=0x80000000 -o program.elf program.o

# 转换为二进制
riscv64-unknown-elf-objcopy -O binary program.elf program.bin

# 或转换为 hex（需要自定义脚本）
# 每行一个 32 位指令的十六进制值
```

#### 3. 创建 Hex 文件

Hex 文件格式很简单，每行一个 32 位十六进制数：

```
# 注释以 # 开头
00100293    # li t0, 1
00200313    # li t1, 2
006281b3    # add x3, t0, t1
```

## 内存映射

```
地址范围                    用途
0x80000000 - 0x87FFFFFF    内存 (128MB)
0x10000000 - 0x100000FF    UART
```

## 调试技巧

### 1. 查看内存内容

```
(sim) x 0x80000000 16
```

### 2. 观察 PC 变化

```
(sim) s
周期 1, PC = 0x80000000
(sim) s  
周期 2, PC = 0x80000004
```

### 3. 启用波形跟踪

```bash
./build/simulation test.hex -w
# 生成 wave.vcd，使用 GTKWave 查看
gtkwave build/wave.vcd
```

### 4. 内存转储

在交互模式下使用 `x` 命令查看内存：

```
(sim) x 0x80000000 32
```

## 文件结构

```
chisel-superscalar/
├── src/main/scala/superscalar/
│   ├── SimDRAM.scala                    # SimDRAM 模块
│   ├── SimUART.scala                    # UART 模块  
│   ├── CoreWithSimPeripherals.scala     # 顶层集成
│   └── GenerateVerilogSim.scala         # Verilog 生成
│
├── sim/
│   ├── csrc/
│   │   ├── simdram.{h,cpp}             # SimDRAM C++ 实现
│   │   ├── simuart.{h,cpp}             # UART C++ 实现
│   │   └── sim_main_new.cpp            # 仿真主程序
│   ├── test_programs/                   # 测试程序
│   │   └── hello.hex                    # Hello 示例
│   └── Makefile.new                     # 构建文件
│
├── build_and_sim.sh                     # 一键构建脚本
├── SIMDRAM_UART_GUIDE.md               # 详细使用指南
└── README_SIMDRAM_UART.md              # 本文件
```

## 常见问题

**Q: 编译 Chisel 时出错？**

确保安装了 sbt 和 Chisel 依赖：
```bash
sbt compile
```

**Q: Verilator 构建失败？**

检查是否安装了 Verilator：
```bash
verilator --version  # 需要 4.0 或更高版本
```

**Q: 程序没有输出？**

1. 确认 PC 是否正确（应该从 0x80000000 开始）
2. 使用单步命令观察执行流程
3. 检查 UART 写入地址是否正确（0x10000000）

**Q: 如何停止运行？**

在仿真器中，Ctrl+C 会中断当前命令但不退出。使用 `q` 命令退出仿真器。

## 进阶用法

详细的进阶用法和 DPI-C 接口说明请参考：
- [完整使用指南](SIMDRAM_UART_GUIDE.md)

## 下一步

1. 尝试运行示例程序
2. 编写自己的测试程序
3. 添加更多外设（参考 UART 实现）
4. 集成调试器功能

## 相关文档

- `SIMDRAM_UART_GUIDE.md` - 详细使用指南
- `ARCHITECTURE.md` - 处理器架构说明
- `AXI_MEMORY.md` - AXI 总线说明

## 技术支持

如有问题，请检查：
1. Verilog 是否正确生成
2. Verilator 编译日志
3. 内存地址映射是否正确
4. PC 和指令执行流程

