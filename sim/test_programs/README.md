# 测试程序说明

本目录包含用于仿真的测试程序。

## 程序列表

### hello.hex
最简单的测试程序，向 UART 输出 "Hello\n"。

**功能：**
- 测试 UART 基本输出
- 测试立即数加载 (li)
- 测试 store 指令

**运行：**
```bash
cd sim
./build/simulation test_programs/hello.hex
(sim) c 100
```

**预期输出：**
```
Hello
```

### test_add.hex
测试基本算术运算和 UART 输出。

**功能：**
- 测试 ADD 指令
- 测试 ADDI 指令
- 测试寄存器操作
- 测试 UART 输出

**运行：**
```bash
cd sim
./build/simulation test_programs/test_add.hex
(sim) c 200
```

**预期输出：**
```
R=OK
```

## Hex 文件格式

Hex 文件格式很简单：
- 每行一个 32 位十六进制数（RISC-V 指令）
- 以 `#` 开头的行是注释
- 空行会被忽略

示例：
```
# 这是注释
00100093    # li x1, 1
00200113    # li x2, 2
002081b3    # add x3, x1, x2
```

## 创建自己的测试程序

### 方法 1：手写汇编

1. 编写汇编代码：
```assembly
.section .text
.globl _start

_start:
    li x1, 10
    li x2, 20
    add x3, x1, x2
loop:
    j loop
```

2. 编译和转换：
```bash
# 编译
riscv64-unknown-elf-as -march=rv64i -o test.o test.s

# 链接
riscv64-unknown-elf-ld -Ttext=0x80000000 -o test.elf test.o

# 转换为二进制
riscv64-unknown-elf-objcopy -O binary test.elf test.bin

# 生成 hex（使用 hexdump 或自定义脚本）
hexdump -v -e '1/4 "%08x\n"' test.bin > test.hex
```

### 方法 2：从 C 代码

1. 编写 C 代码（注意需要 runtime 支持）：
```c
#define UART_BASE 0x10000000
#define UART_TX   (*((volatile char *)UART_BASE))

void _start() {
    UART_TX = 'H';
    UART_TX = 'i';
    UART_TX = '\n';
    while(1);
}
```

2. 编译：
```bash
riscv64-unknown-elf-gcc -march=rv64i -mabi=lp64 -nostdlib \
    -Ttext=0x80000000 -o test.elf test.c

riscv64-unknown-elf-objcopy -O binary test.elf test.bin
hexdump -v -e '1/4 "%08x\n"' test.bin > test.hex
```

### 方法 3：使用在线汇编器

访问在线 RISC-V 汇编器，直接获得机器码：
- https://luplab.gitlab.io/rvcodecjs/
- https://riscvasm.lucasteske.dev/

## UART 使用说明

### 内存映射
- 基地址：`0x10000000`
- TX 数据寄存器：`0x10000000`（写入发送字符）
- 状态寄存器：`0x10000004`（读取状态）

### 发送字符示例

汇编：
```assembly
# 加载 UART 基地址
li t0, 0x10000000

# 发送 'A' (ASCII 65)
li t1, 65
sw t1, 0(t0)
```

对应的机器码：
```
10000297    # lui t0, 0x10000
00028293    # addi t0, t0, 0
04100313    # li t1, 65  
0062a023    # sw t1, 0(t0)
```

### 发送字符串

```assembly
# UART 基地址
li t0, 0x10000000

# 字符串 "Hi\n"
li t1, 'H'
sw t1, 0(t0)

li t1, 'i'
sw t1, 0(t0)

li t1, '\n'
sw t1, 0(t0)
```

## 调试技巧

### 1. 使用单步执行

```
(sim) load test_programs/hello.hex
(sim) s
周期 1, PC = 0x80000000
(sim) s
周期 2, PC = 0x80000004
```

### 2. 查看加载的指令

```
(sim) x 0x80000000 16
```

检查内存中的指令是否正确。

### 3. 启用波形

```bash
./build/simulation test_programs/hello.hex -w
```

然后用 GTKWave 查看波形。

### 4. 检查 UART 输出

UART 输出会立即显示在终端，位于标记之间：
```
--- UART 输出开始 ---
[这里是程序输出]
--- UART 输出结束 ---
```

## RISC-V 指令参考

### 常用指令的机器码

```
指令             机器码（示例）    说明
li x1, 10       00a00093         加载立即数 10 到 x1
add x3,x1,x2    002081b3         x3 = x1 + x2
sw x1, 0(x2)    0011a023         存储 x1 到 [x2+0]
lw x1, 0(x2)    00012083         加载 [x2+0] 到 x1
j label         0000006f         无条件跳转
```

### 使用工具反汇编

```bash
riscv64-unknown-elf-objdump -d test.elf
```

## 进阶程序示例

### 循环计数

```assembly
li t0, 0x10000000   # UART base
li t1, 0            # counter

loop:
    addi t1, t1, 1  # increment
    # Output counter (需要转换为字符)
    blt t1, 10, loop
```

### 内存读写测试

```assembly
li t0, 0x80001000   # 测试地址
li t1, 0x12345678   # 测试数据
sd t1, 0(t0)        # 写入
ld t2, 0(t0)        # 读取
# 比较 t1 和 t2
```

## 故障排除

### 程序不执行
1. 检查 PC 初始值（应该是 0x80000000）
2. 确认程序正确加载
3. 使用 `x 0x80000000` 查看内存

### UART 无输出
1. 确认 UART 地址正确（0x10000000）
2. 确认写入的是 byte 值
3. 使用单步执行检查是否执行到 store 指令

### 指令错误
1. 使用在线汇编器验证机器码
2. 检查指令编码是否正确
3. 确认目标架构是 RV64I

## 相关链接

- [RISC-V 指令集手册](https://riscv.org/technical/specifications/)
- [RISC-V 在线汇编器](https://luplab.gitlab.io/rvcodecjs/)
- [GCC 交叉编译工具链](https://github.com/riscv-collab/riscv-gnu-toolchain)

