## 前端测试指南

本指南说明如何测试前端（Frontend）模块是否正常工作。

## 🎯 测试内容

### 1. 基础前端测试（FrontendBasicTest）
- ✅ 测试基本的取指功能
- ✅ 验证 PC 更新
- ✅ 检查指令输出
- ✅ 无 ICache，直接内存访问

### 2. 带 ICache 的测试（FrontendWithCacheTest）
- ✅ 测试 ICache 命中/缺失
- ✅ 验证缓存填充
- ✅ 统计缓存性能

### 3. FetchBuffer 集成测试（FetchBufferIntegrationTest）
- ✅ 测试 Frontend → FetchBuffer 流程
- ✅ 验证指令缓冲
- ✅ 测试 Buffer 满/空情况

## 🚀 快速开始（3 种方法）

### 方法 1：生成 Verilog 并手动仿真（推荐）

```bash
# 1. 生成基础前端测试的 Verilog
cd /home/wzy/project/chisel-superscalar
sbt "runMain superscalar.frontend.RunFrontendTest basic"

# 2. 编译 Verilator 仿真
cd sim
verilator --cc --exe --build --trace \
  ../generated/test/FrontendBasicTest.sv \
  csrc/test_frontend.cpp \
  -CFLAGS "-std=c++17" \
  -Mdir build/test_obj \
  -o ../test_frontend

# 3. 运行测试
./test_frontend

# 4. 查看波形（可选）
gtkwave wave.vcd
```

### 方法 2：测试带 ICache 的前端

```bash
# 生成 Verilog
sbt "runMain superscalar.frontend.RunFrontendTest cache"

# 编译运行
cd sim
verilator --cc --exe --build --trace \
  ../generated/test/FrontendWithCacheTest.sv \
  csrc/test_frontend.cpp \
  -CFLAGS "-std=c++17" \
  -Mdir build/test_obj \
  -o ../test_cache

./test_cache
```

### 方法 3：测试 FetchBuffer 集成

```bash
# 生成 Verilog
sbt "runMain superscalar.frontend.RunFrontendTest buffer"

# 编译运行
cd sim
verilator --cc --exe --build --trace \
  ../generated/test/FetchBufferIntegrationTest.sv \
  csrc/test_frontend.cpp \
  -CFLAGS "-std=c++17" \
  -Mdir build/test_obj \
  -o ../test_buffer

./test_buffer
```

## 📊 测试输出示例

### 成功的输出

```
========================================
  前端测试
========================================
开始测试...
[Cycle 10] PC=0x80000000, Inst=0x00100093, Valid=1
[Cycle 11] PC=0x80000008, Inst=0x00200113, Valid=1
[Cycle 12] PC=0x80000010, Inst=0x002081b3, Valid=1
...
测试完成！
- 运行周期: 100
- 取指数量: 50
- 有效指令: 48
- 测试结果: ✓ PASSED
```

### 失败的输出

```
[Cycle 100] PC=0x80000000, Inst=0x00000000, Valid=0
测试完成！
- 运行周期: 100
- 取指数量: 0
- 有效指令: 0
- 测试结果: ✗ FAILED
```

## 🔍 调试指南

### 问题 1: 没有取到指令

**症状:**
```
Valid=0 持续多个周期
```

**检查:**
1. 内存模拟器是否正常工作
2. 内存接口连接是否正确
3. PC 是否在正确地址（0x80000000）

**解决:**
```scala
// 检查 PC
printf("PC = 0x%x\n", frontend.io.imem.addr)

// 检查内存响应
printf("MemValid = %d\n", memSim.io.resp.valid)
```

### 问题 2: ICache 一直 Miss

**症状:**
```
cacheMiss 持续增加，cacheHit 为 0
```

**检查:**
1. ICache 初始化是否正确
2. 标签比较逻辑
3. 内存填充是否完成

**解决:**
```bash
# 查看波形
gtkwave wave.vcd

# 重点观察信号：
- io_mem_req_valid
- io_mem_resp_valid
- state
- readTag vs savedTag
```

### 问题 3: FetchBuffer 一直满

**症状:**
```
bufferCount = 16（最大值）
fetchedInsts 不再增加
```

**检查:**
1. Backend 模拟是否正确接收
2. deq.ready 信号
3. Flush 信号是否错误触发

**解决:**
```scala
// 确保 Backend 接收
fetchBuffer.io.deq.ready := true.B  // 或周期性 true/false
```

## 📝 测试配置

### 默认配置

```scala
implicit val config = SuperscalarConfig(
  xlen = 64,
  fetchWidth = 2,      // 每周期取 2 条指令
  decodeWidth = 2,
  issueWidth = 2,
  commitWidth = 2
)
```

### 修改测试参数

编辑 `FrontendTest.scala`:

```scala
// 修改运行周期数
when(cycleCounter >= 200.U) {  // 改为 200
  state := sDone
}

// 修改测试程序
val testProgram = VecInit(Seq(
  // 添加你的测试指令
  ...
))
```

## 🧪 添加自定义测试

### 创建新测试模块

```scala
class MyFrontendTest extends Module {
  val io = IO(new Bundle {
    val start = Input(Bool())
    val done = Output(Bool())
    val passed = Output(Bool())
  })
  
  val frontend = Module(new Frontend)
  val memSim = Module(new SimpleMemorySimulator)
  
  // 连接...
  
  // 你的测试逻辑...
}
```

### 添加到运行器

编辑 `RunFrontendTest.scala`:

```scala
case "mytest" =>
  println("生成我的测试...")
  val verilog = circt.stage.ChiselStage.emitSystemVerilog(
    new MyFrontendTest,
    ...
  )
  writeVerilog("MyFrontendTest", verilog)
```

## 📈 性能验证

### 期望的性能指标

| 指标 | 无 ICache | 有 ICache |
|------|----------|----------|
| 取指延迟 | 1-2 周期 | 3-5 周期（首次） |
| 命中延迟 | N/A | 3 周期 |
| 缺失惩罚 | N/A | ~40 周期 |
| 命中率 | N/A | >90% |

### 测量方法

```scala
// 在测试模块中添加
val latencySum = RegInit(0.U(32.W))
val requestCount = RegInit(0.U(32.W))

when(requestSent) {
  requestTime := cycleCounter
}

when(responseReceived) {
  val latency = cycleCounter - requestTime
  latencySum := latencySum + latency
  requestCount := requestCount + 1.U
}

// 平均延迟
val avgLatency = latencySum / requestCount
```

## 🔄 持续集成

### 自动化测试脚本

创建 `run_frontend_tests.sh`:

```bash
#!/bin/bash
set -e

echo "运行所有前端测试..."

# 基础测试
echo "1. 基础前端测试..."
sbt "runMain superscalar.frontend.RunFrontendTest basic"
cd sim && make test_frontend && ./test_frontend && cd ..

# ICache 测试
echo "2. ICache 测试..."
sbt "runMain superscalar.frontend.RunFrontendTest cache"
cd sim && make test_cache && ./test_cache && cd ..

# FetchBuffer 测试
echo "3. FetchBuffer 测试..."
sbt "runMain superscalar.frontend.RunFrontendTest buffer"
cd sim && make test_buffer && ./test_buffer && cd ..

echo "✓ 所有测试通过！"
```

## 💡 最佳实践

1. **从简单开始**: 先测试基础前端，再测试 ICache
2. **逐步添加**: 一次只测试一个功能
3. **使用波形**: 遇到问题立即查看波形
4. **保存日志**: 记录测试输出用于对比
5. **自动化**: 编写脚本批量运行测试

## 📚 相关文件

- **测试模块**: `src/main/scala/superscalar/frontend/FrontendTest.scala`
- **运行器**: `src/main/scala/superscalar/frontend/RunFrontendTest.scala`
- **C++ 测试**: `sim/csrc/test_frontend.cpp`
- **前端源码**: `src/main/scala/superscalar/frontend/Frontend.scala`
- **ICache 源码**: `src/main/scala/superscalar/frontend/icache.scala`
- **FetchBuffer 源码**: `src/main/scala/superscalar/frontend/fetchBuffer.scala`

## ✅ 检查清单

### 测试前
- [ ] 确认测试目标（基础/ICache/FetchBuffer）
- [ ] 检查配置参数
- [ ] 准备测试程序

### 测试中
- [ ] 观察输出日志
- [ ] 检查关键信号
- [ ] 记录性能数据

### 测试后
- [ ] 验证测试通过
- [ ] 分析性能指标
- [ ] 保存波形文件
- [ ] 记录问题和改进

## 🎓 学习资源

1. **基础**: 先阅读 `Frontend.scala` 了解前端结构
2. **ICache**: 阅读 `ICACHE_DESIGN.md` 了解缓存设计
3. **FetchBuffer**: 阅读 `FETCHBUFFER_GUIDE.md` 了解缓冲机制
4. **测试**: 查看 `FrontendTest.scala` 学习测试方法

---

**提示**: 如果第一次测试失败，不要气馁！使用波形调试是最有效的方法。

**下一步**: 测试通过后，可以集成到完整的处理器中。

**状态**: ✅ 测试框架已就绪

