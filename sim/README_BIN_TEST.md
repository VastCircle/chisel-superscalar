# 使用 Bin 文件进行前端测试

## 概述

现在前端测试支持从 bin 文件加载指令，通过 DPI-C 接口实现 Chisel 和 C++ 之间的内存访问。

## 工作原理

1. **Chisel 端**：`FrontendTopForCppTest` 通过 DPI-C 接口调用 C++ 函数读取内存
2. **C++ 端**：`memory_read_dpi()` 函数从内存哈希表中读取数据
3. **加载**：使用 `load_binary_file()` 将 bin 文件加载到内存

## 使用方法

### 1. 准备 bin 文件

#### 方法 A：使用 RISC-V 工具链编译

```bash
# 编写汇编代码 test.S
cat > test.S << 'EOF'
.section .text
.globl _start
_start:
    addi x1, x0, 10      # x1 = 10
    addi x2, x0, 20      # x2 = 20
    add  x3, x1, x2      # x3 = x1 + x2 = 30
    sub  x4, x3, x1      # x4 = x3 - x1 = 20
    beq  x1, x2, skip    # if x1 == x2, jump to skip
    addi x5, x0, 1       # x5 = 1 (not taken)
skip:
    addi x6, x0, 2       # x6 = 2
    j _start             # loop
EOF

# 编译为 bin 文件
riscv64-unknown-elf-as -march=rv64i -o test.o test.S
riscv64-unknown-elf-ld -Ttext=0x80000000 -o test.elf test.o
riscv64-unknown-elf-objcopy -O binary test.elf test.bin
```

#### 方法 B：使用 Python 生成简单测试

```python
#!/usr/bin/env python3
import struct

# RISC-V 指令（小端序）
instructions = [
    0x00a00093,  # addi x1, x0, 10
    0x01400113,  # addi x2, x0, 20
    0x002081b3,  # add  x3, x1, x2
    0x40118233,  # sub  x4, x3, x1
    0x00208463,  # beq  x1, x2, 8
    0x00100293,  # addi x5, x0, 1
    0x00200313,  # addi x6, x0, 2
    0xfe5ff06f,  # j -28 (loop back)
]

# 写入 bin 文件
with open('test.bin', 'wb') as f:
    for inst in instructions:
        f.write(struct.pack('<I', inst))  # 小端序

print(f"Generated test.bin with {len(instructions)} instructions")
```

### 2. 运行测试

#### 使用默认地址（0x80000000）

```bash
cd sim
./test_frontend_cpp.sh
./frontend_nemu_backend -f test.bin
```

#### 启用波形输出

```bash
./frontend_nemu_backend -f test.bin -w
```

#### 指定加载地址

```bash
./frontend_nemu_backend -f test.bin -a 0x80000000
```

#### 使用便捷脚本

```bash
./run_with_bin.sh test.bin          # 基本运行
./run_with_bin.sh test.bin -w       # 启用波形
```

### 3. 查看帮助

```bash
./frontend_nemu_backend -h
```

## 输出示例

```
[Memory] 正在加载 test.bin (32 字节) 到地址 0x0000000080000000
[Memory] ✓ 成功加载 32 字节
[Memory] 前4条指令:
  [0] 0x0000000080000000: 0x00a00093
  [1] 0x0000000080000004: 0x01400113
  [2] 0x0000000080000008: 0x002081b3
  [3] 0x000000008000000c: 0x40118233

========================================
  前端测试 - NEMU 风格模块化后端
========================================

✓ 复位完成
Cycle | Lane | Valid | PC       | Instruction | Disasm              | Pred | Actual | Status
------|------|-------|----------|-------------|---------------------|------|--------|--------
  273 |    0 |     Y | 0x80000000 | 0x00a00093 | addi ra, zero, 10   |    N |      - | ✓
  273 |    1 |     Y | 0x80000004 | 0x01400113 | addi sp, zero, 20   |    N |      - | ✓
...
```

## 注意事项

1. **地址对齐**：bin 文件会被加载到指定地址，默认是 0x80000000
2. **字节序**：RISC-V 使用小端序，确保 bin 文件也是小端序
3. **文件大小**：理论上支持任意大小，但建议不超过几 MB
4. **内存模型**：使用哈希表实现，只有被访问的地址才会占用内存

## 调试技巧

### 查看加载的指令

修改 `memory.c` 中的 `load_binary_file()` 函数，增加显示的指令数量：

```c
// 显示前16条指令
printf("[Memory] 前16条指令:\n");
for (int i = 0; i < 16; i++) {
    uint32_t inst = (uint32_t)memory_read(load_addr + i * 4, 4);
    printf("  [%d] 0x%016lx: 0x%08x\n", i, load_addr + i * 4, inst);
}
```

### 内存转储

在 C++ 代码中调用：

```c
memory_dump(0x80000000, 64);  // 转储64字节
```

### 波形分析

使用 GTKWave 查看生成的 `frontend_nemu_backend.vcd` 文件：

```bash
gtkwave frontend_nemu_backend.vcd
```

## 故障排除

### 问题：无法加载文件

```
[Memory] 错误：无法打开文件 test.bin
```

**解决**：检查文件路径是否正确，确保文件存在

### 问题：读取到全0指令

**原因**：bin 文件可能为空或格式不正确

**解决**：使用 `hexdump` 检查 bin 文件内容：

```bash
hexdump -C test.bin
```

### 问题：编译错误

如果修改了 Scala 代码，需要重新生成 Verilog：

```bash
cd sim
./test_frontend_cpp.sh
```

## 高级用法

### 加载多个程序段

可以多次调用 `load_binary_file()` 加载到不同地址：

```c
load_binary_file("code.bin", 0x80000000);
load_binary_file("data.bin", 0x80010000);
```

### 自定义内存初始化

在 `init_memory()` 后直接写入：

```c
init_memory();
memory_write(0x80000000, 0x00a00093, 4);  // 写入一条指令
```
