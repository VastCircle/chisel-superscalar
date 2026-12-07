# 快速开始 - 使用 Bin 文件测试前端

## 一分钟快速测试

```bash
cd sim

# 1. 生成测试 bin 文件
python3 gen_test_bin.py -o test.bin

# 2. 编译并运行测试
./test_frontend_cpp.sh
./frontend_nemu_backend -f test.bin -w

# 3. 查看波形（可选）
gtkwave frontend_nemu_backend.vcd
```

## 详细步骤

### 步骤 1：生成测试程序

#### 选项 A：使用 Python 脚本（推荐）

```bash
# 查看可用的示例
python3 gen_test_bin.py --list-examples

# 生成简单测试
python3 gen_test_bin.py -o simple.bin --example simple

# 生成分支测试
python3 gen_test_bin.py -o branch.bin --example branch

# 生成循环测试
python3 gen_test_bin.py -o loop.bin --example loop

# 生成完整测试（默认）
python3 gen_test_bin.py -o test.bin --example full
```

#### 选项 B：自定义指令

```bash
# 使用自定义指令（逗号分隔的十六进制）
python3 gen_test_bin.py -o custom.bin --custom "0x00a00093,0x01400113,0x002081b3"
```

### 步骤 2：编译测试程序

```bash
# 首次运行或修改了 Scala 代码后需要编译
./test_frontend_cpp.sh
```

这会：
1. 生成 Verilog 代码
2. 使用 Verilator 编译
3. 编译 C++ 后端
4. 链接生成可执行文件 `frontend_nemu_backend`

### 步骤 3：运行测试

#### 基本运行

```bash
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

#### 查看帮助

```bash
./frontend_nemu_backend -h
```

### 步骤 4：分析结果

#### 查看终端输出

测试会显示：
- 每条指令的执行情况
- PC、指令编码、反汇编
- 分支预测结果
- CPU 寄存器状态
- 统计信息

示例输出：
```
Cycle | Lane | Valid | PC       | Instruction | Disasm              | Pred | Actual | Status
------|------|-------|----------|-------------|---------------------|------|--------|--------
  273 |    0 |     Y | 0x80000000 | 0x00a00093 | addi ra, zero, 10   |    N |      - | ✓
  273 |    1 |     Y | 0x80000004 | 0x01400113 | addi sp, zero, 20   |    N |      - | ✓
  274 |    0 |     Y | 0x80000008 | 0x002081b3 | add gp, ra, sp      |    N |      - | ✓
```

#### 查看波形

```bash
gtkwave frontend_nemu_backend.vcd
```

关键信号：
- `clock`, `reset`
- `io_to_backend_bits_*` - 前端输出的指令
- `io_redirect_*` - 重定向信号
- `frontend.bpu.*` - BPU 内部信号
- `frontend.ftq.*` - FTQ 内部信号
- `frontend.ifu.*` - IFU 内部信号

## 常用测试场景

### 测试 1：基本指令流

```bash
python3 gen_test_bin.py -o test.bin --example simple
./frontend_nemu_backend -f test.bin
```

验证：
- ✓ 指令能正确取出
- ✓ PC 连续递增
- ✓ 多发射工作正常

### 测试 2：分支预测

```bash
python3 gen_test_bin.py -o test.bin --example branch
./frontend_nemu_backend -f test.bin -w
```

验证：
- ✓ 分支指令被识别
- ✓ 分支预测器工作
- ✓ 预测错误时重定向

### 测试 3：循环程序

```bash
python3 gen_test_bin.py -o test.bin --example loop
./frontend_nemu_backend -f test.bin
```

验证：
- ✓ 后向分支预测
- ✓ BTB 训练和命中
- ✓ 循环多次执行

### 测试 4：完整功能

```bash
python3 gen_test_bin.py -o test.bin --example full
./frontend_nemu_backend -f test.bin -w
```

验证：
- ✓ 各种指令类型
- ✓ 分支预测
- ✓ 多发射
- ✓ 流水线工作

## 故障排除

### 问题：找不到 python3

```bash
# Ubuntu/Debian
sudo apt install python3

# 或使用 python
python gen_test_bin.py -o test.bin
```

### 问题：编译失败

```bash
# 清理并重新编译
rm -rf build_frontend/
./test_frontend_cpp.sh
```

### 问题：运行时错误

检查：
1. bin 文件是否存在
2. 文件路径是否正确
3. 是否有读取权限

```bash
ls -l test.bin
hexdump -C test.bin | head
```

### 问题：没有输出

检查：
1. 是否指定了 `-f` 参数
2. bin 文件是否为空
3. 加载地址是否正确

## 下一步

1. **编写自己的测试程序**
   - 使用 RISC-V 汇编
   - 编译为 bin 文件
   - 运行测试

2. **分析性能**
   - 查看 IPC
   - 分析分支预测准确率
   - 优化 BTB 参数

3. **调试问题**
   - 使用波形分析
   - 添加调试输出
   - 修改测试程序

4. **扩展功能**
   - 添加更多指令支持
   - 改进分支预测器
   - 优化 ICache
