# 快速开始 - SimDRAM 和 UART 仿真

## 30 秒快速开始

```bash
# 一键构建和运行
./build_and_sim.sh sim/test_programs/hello.hex
```

在仿真器中输入：
```
(sim) c 100
(sim) q
```

你应该看到 "Hello" 输出！

## 5 分钟完整教程

### 步骤 1：生成 Verilog（约 1 分钟）

```bash
sbt "runMain superscalar.GenerateVerilogSim"
```

生成的文件：`generated/SuperscalarCoreWithSimPeripherals.sv`

### 步骤 2：构建仿真器（约 2 分钟）

```bash
cd sim
cp Makefile.new Makefile
make clean
make
```

生成的可执行文件：`sim/build/simulation`

### 步骤 3：运行测试程序（约 1 分钟）

```bash
cd sim
./build/simulation test_programs/hello.hex
```

### 步骤 4：在仿真器中执行

```
(sim) help          # 查看帮助
(sim) c 100         # 运行 100 个周期
(sim) x 0x80000000  # 查看内存
(sim) q             # 退出
```

## 常用命令

### 构建

```bash
# 完整构建
./build_and_sim.sh

# 只构建不运行
sbt "runMain superscalar.GenerateVerilogSim"
cd sim && make
```

### 运行

```bash
# 交互模式
./build/simulation

# 加载程序
./build/simulation test_programs/hello.hex

# 启用波形
./build/simulation test_programs/hello.hex -w
```

### 调试

```bash
# 查看内存
(sim) x 0x80000000 16

# 单步执行
(sim) s

# 运行指定周期
(sim) c 1000

# 加载新程序
(sim) load test.hex
```

## 编写程序

### 最简单的程序（Hex 格式）

创建 `test.hex`：
```
# Output 'A' to UART
10000297    # li t0, 0x10000000
00028293
04100313    # li t1, 65
0062a023    # sw t1, 0(t0)
0000006f    # j loop
```

运行：
```bash
./build/simulation test.hex
(sim) c 50
```

### 使用汇编

创建 `test.s`：
```assembly
.section .text
.globl _start
_start:
    li t0, 0x10000000
    li t1, 65
    sw t1, 0(t0)
loop:
    j loop
```

编译：
```bash
riscv64-unknown-elf-as -o test.o test.s
riscv64-unknown-elf-ld -Ttext=0x80000000 -o test.elf test.o
riscv64-unknown-elf-objcopy -O binary test.elf test.bin
./tools/bin2hex.py test.bin test.hex
```

### 使用 C 语言

创建 `test.c`：
```c
#define UART_TX (*((volatile char *)0x10000000))

void _start() {
    UART_TX = 'H';
    UART_TX = 'i';
    UART_TX = '\n';
    while(1);
}
```

编译：
```bash
riscv64-unknown-elf-gcc -march=rv64i -mabi=lp64 -nostdlib \
    -Ttext=0x80000000 -o test.elf test.c
riscv64-unknown-elf-objcopy -O binary test.elf test.bin
./tools/bin2hex.py test.bin test.hex
```

## 内存映射

```
0x80000000 - 0x87FFFFFF    内存 (128MB)
0x10000000                 UART TX 寄存器
0x10000004                 UART 状态寄存器
```

## UART 使用

### 发送单个字符

```assembly
li t0, 0x10000000    # UART 基地址
li t1, 65            # ASCII 'A'
sw t1, 0(t0)         # 写入 TX 寄存器
```

### 发送字符串

```assembly
li t0, 0x10000000
li t1, 72            # 'H'
sw t1, 0(t0)
li t1, 105           # 'i'
sw t1, 0(t0)
li t1, 10            # '\n'
sw t1, 0(t0)
```

## 故障排除

### 问题：编译失败

```bash
# 解决：清理并重新编译
sbt clean compile
```

### 问题：Verilator 构建失败

```bash
# 解决：检查 Verilator 版本
verilator --version  # 需要 >= 4.0

# 清理并重建
cd sim
make clean
make
```

### 问题：程序不执行

```bash
# 1. 检查程序是否加载
(sim) x 0x80000000 16

# 2. 使用单步执行
(sim) s
周期 1, PC = 0x80000000

# 3. 检查 PC 值
(sim) info r
```

### 问题：UART 无输出

1. 确认地址：必须是 `0x10000000`
2. 确认值：必须是 0-255
3. 检查是否执行到 store 指令

## 示例会话

```
$ ./build/simulation test_programs/hello.hex

========================================
  超标量处理器仿真器 v2.0
  带 SimDRAM 和 UART 支持
========================================

功能特性:
  • SimDRAM: 128MB 内存模拟
  • UART: 串口输出到终端
  • 交互式调试界面

内存映射:
  0x80000000 - 0x87FFFFFF: 内存 (128MB)
  0x10000000 - 0x100000FF: UART

输入 'help' 查看命令列表

✓ 成功加载 hex 文件: test_programs/hello.hex
  指令数: 13
  基地址: 0x80000000

✓ 处理器已复位

--- UART 输出开始 ---

(sim) c 100
运行 100 个周期...
✓ 已执行 100 个周期，总周期数: 100
(sim) 
Hello
(sim) q
退出仿真
总周期数: 100

--- UART 输出结束 ---
```

## 更多信息

- **详细指南**: `SIMDRAM_UART_GUIDE.md`
- **完整摘要**: `SIMDRAM_UART_SUMMARY.md`
- **测试程序**: `sim/test_programs/README.md`

## 下一步

1. ✅ 运行示例程序
2. ✅ 编写自己的测试程序
3. ⬜ 添加更多功能（中断、Timer 等）
4. ⬜ 性能优化和分析

祝你使用愉快！🚀

