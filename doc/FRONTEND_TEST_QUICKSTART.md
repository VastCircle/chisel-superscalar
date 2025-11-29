# 前端测试 - 快速开始

## 🚀 最快的方法（一键测试）

```bash
# 在项目根目录
./test_frontend.sh basic
```

就这么简单！脚本会自动：
1. 生成 Verilog
2. 编译 Verilator 仿真器
3. 运行测试
4. 生成波形文件

## 📋 三种测试类型

### 1. 基础前端测试（推荐首次使用）

```bash
./test_frontend.sh basic
```

**测试内容:**
- ✅ 基本取指功能
- ✅ PC 更新
- ✅ 指令输出
- ⏱️ 约 1-2 分钟

### 2. 带 ICache 的测试

```bash
./test_frontend.sh cache
```

**测试内容:**
- ✅ ICache 命中/缺失
- ✅ 缓存填充
- ✅ 缓存性能
- ⏱️ 约 2-3 分钟

### 3. FetchBuffer 集成测试

```bash
./test_frontend.sh buffer
```

**测试内容:**
- ✅ Frontend → FetchBuffer 流程
- ✅ 指令缓冲
- ✅ Buffer 满/空处理
- ⏱️ 约 2-3 分钟

## 📊 预期输出

### 成功的测试

```
=========================================
 前端测试快速运行脚本
=========================================

测试类型: 基础前端测试

步骤 1/3: 生成 Verilog...
正在生成用于仿真的 Verilog 代码...
✓ Verilog 生成成功

步骤 2/3: 编译 Verilator 仿真器...
✓ 编译成功

步骤 3/3: 运行测试...

========================================
  FrontendBasicTest
========================================

✓ 复位完成
启动测试...
运行测试（最多 500 周期）...

周期 50...
周期 100...

========================================
  测试结果
========================================
运行周期: 100
测试状态: ✓ PASSED

波形文件已保存: wave.vcd

=========================================
 ✓ 测试通过！
=========================================

波形文件: sim/wave.vcd
查看波形: cd sim && gtkwave wave.vcd
```

## 🔍 查看波形

测试完成后会生成波形文件 `sim/wave.vcd`：

```bash
cd sim
gtkwave wave.vcd
```

**重点观察的信号:**
- `clock`, `reset`
- `io_start`, `io_done`, `io_passed`
- `io_debug_pc` - 程序计数器
- `io_debug_fetchedInsts` - 取指数量
- Frontend 内部信号

## ⚙️ 自定义测试

### 修改测试周期数

编辑 `sim/csrc/test_frontend.cpp`:

```cpp
int max_cycles = 500;  // 改为你想要的值
```

或在运行时指定：

```bash
cd sim
./test_basic --cycles 1000
```

### 修改测试程序

编辑 `src/main/scala/superscalar/frontend/FrontendTest.scala`:

```scala
val testProgram = VecInit(Seq(
  // 添加你的测试指令（RISC-V 机器码）
  Cat("h00100093".U(32.W), "h00000013".U(32.W)),
  ...
))
```

## 🐛 故障排除

### 问题: 测试超时

```
测试状态: ⚠ TIMEOUT (未在 500 周期内完成)
```

**解决:**
1. 增加周期数：`--cycles 1000`
2. 查看波形确认是否在运行
3. 检查内存模拟器是否正常

### 问题: 测试失败

```
测试状态: ✗ FAILED
```

**解决:**
1. 查看波形: `gtkwave sim/wave.vcd`
2. 检查 PC 是否正确（应该是 0x80000000）
3. 检查指令是否被取出
4. 查看 Printf 输出

### 问题: 编译错误

```
错误: Verilator 编译失败
```

**解决:**
1. 检查 Verilator 是否安装: `verilator --version`
2. 检查 Verilog 文件: `ls generated/test/`
3. 手动编译查看详细错误

## 📝 手动运行步骤

如果你想手动控制每个步骤：

### 步骤 1: 生成 Verilog

```bash
sbt "runMain superscalar.frontend.RunFrontendTest basic"
```

### 步骤 2: 编译

```bash
cd sim
verilator --cc --exe --build --trace \
  -CFLAGS "-std=c++17" \
  -Mdir build/test_obj \
  -o ../test_basic \
  ../generated/test/FrontendBasicTest.sv \
  csrc/test_frontend.cpp
```

### 步骤 3: 运行

```bash
./test_basic --wave
```

### 步骤 4: 查看波形

```bash
gtkwave wave.vcd
```

## 🎓 学习资源

- **详细指南**: `FRONTEND_TEST_GUIDE.md`
- **源代码**: `src/main/scala/superscalar/frontend/FrontendTest.scala`
- **ICache 文档**: `ICACHE_DESIGN.md`
- **FetchBuffer 文档**: `FETCHBUFFER_GUIDE.md`

## 💡 使用建议

1. **从 basic 开始**: 先确保基础功能正常
2. **观察波形**: 波形是最好的调试工具
3. **增量测试**: 一次只测试一个功能
4. **保存日志**: 记录测试结果用于对比

## 🎯 下一步

测试通过后，你可以：

1. **添加更多测试指令**: 测试不同的指令序列
2. **测试分支预测**: 添加分支指令
3. **压力测试**: 增加测试周期，运行更长的程序
4. **集成到完整处理器**: 与后端连接

## 📞 需要帮助？

- 查看波形: `gtkwave sim/wave.vcd`
- 阅读详细指南: `FRONTEND_TEST_GUIDE.md`
- 检查源代码: `src/main/scala/superscalar/frontend/`

---

**提示**: 第一次运行可能需要几分钟来编译 Verilator，之后会快很多！

**快捷命令**:
```bash
./test_frontend.sh basic    # 基础测试
./test_frontend.sh cache    # ICache 测试
./test_frontend.sh buffer   # FetchBuffer 测试
```

**状态**: ✅ 测试框架已就绪，可以开始使用！

