# ICache 快速参考

## 🎯 核心特性

- **类型**: 直接映射指令缓存
- **容量**: 2KB (可配置)
- **块大小**: 32 字节 = 8 条指令
- **访问延迟**: 
  - 命中: 3 周期
  - 缺失: ~100+ 周期（取决于内存延迟）
- **超标量**: 支持每周期取 2 条指令

## 📦 模块清单

| 模块 | 文件 | 用途 |
|------|------|------|
| `ICache` | `icache.scala` | 核心缓存模块 |
| `ICacheWrapper` | `icache.scala` | Frontend 接口适配器 |
| `FrontendWithCache` | `FrontendWithCache.scala` | 集成示例 |
| `ICachePerformanceTest` | `FrontendWithCache.scala` | 性能测试 |

## 🔧 基本用法

### 1. 创建 ICache 实例

```scala
val icache = Module(new ICacheWrapper())
```

### 2. 连接接口

```scala
// CPU 侧
icache.io.cpu.addr := pc
val instructions = icache.io.cpu.inst
val valid = icache.io.cpu.valid

// 内存侧
icache.io.mem.req <> memReqPort
icache.io.mem.resp <> memRespPort
```

### 3. 配置参数

```scala
// 自定义配置
val myConfig = ICacheConfig(
  numSets = 128,      // 128 组
  blockSize = 64,     // 64 字节/块
  numWays = 2         // 2 路组相联
)

val icache = Module(new ICache(myConfig))
```

## 📊 地址映射

```
示例地址: 0x80001234

二进制: 1000 0000 0000 0000 0001 0010 0011 0100
           |------ Tag -------|Index|Offset|
                                  |     |
                           选择组    块内偏移
```

- **Offset (5 bits)**: 0x14 = 字节 20
- **Index (6 bits)**: 0x09 = 组 9
- **Tag (53 bits)**: 0x100000002

## 🔄 状态转换

```
正常流程（命中）:
Idle → ReadTag → CompareTag → Idle (3 周期)

缺失流程:
Idle → ReadTag → CompareTag → MemReq → MemResp → Refill
  ↑                                                   |
  └───────────────────────────────────────────────────┘
```

## ⚡ 性能优化建议

### 提高命中率
1. **增加容量**: `numSets` 或 `blockSize`
2. **组相联**: 设置 `numWays > 1`
3. **代码对齐**: 循环和热点函数对齐到缓存块边界

### 减少缺失惩罚
1. **预取**: 实现硬件预取器
2. **Critical Word First**: 先返回需要的字
3. **非阻塞**: 允许缓存缺失时继续处理其他请求

## 🐛 调试清单

### 检查信号

| 信号 | 预期值 | 问题 |
|------|--------|------|
| `io_cpu_req_valid` | 1 | CPU 没有发起请求 |
| `io_cpu_resp_ready` | 1 | ICache 没有准备好 |
| `io_mem_req_fire` | 偶尔为 1 | 永远不触发 = 配置问题 |
| `state` | 循环变化 | 卡死在某个状态 |

### 常见问题

#### ❌ 问题: 总是缺失
```scala
// 检查 valid 数组是否正确初始化
val validArray = RegInit(VecInit(Seq.fill(numSets)(false.B)))
```

#### ❌ 问题: 标签不匹配
```scala
// 检查标签计算
val tag = addr(config.xlen - 1, offsetBits + indexBits)
```

#### ❌ 问题: 数据读取错误
```scala
// 检查数据数组索引
val dataAddr = (index ## wordOffset)(totalBits - 1, 0)
```

## 📈 性能分析

### 理论命中率估算

| 程序特征 | 预期命中率 |
|----------|-----------|
| 顺序执行（无跳转） | 95-99% |
| 小循环（< 缓存大小） | 90-95% |
| 大循环或随机跳转 | 60-80% |

### 计算平均访问时间

```
AMAT = Hit_Time + Miss_Rate × Miss_Penalty

示例:
Hit_Time = 3 周期
Miss_Rate = 5%
Miss_Penalty = 100 周期

AMAT = 3 + 0.05 × 100 = 8 周期
```

## 🧪 测试命令

### 编译测试

```bash
cd /home/wzy/project/chisel-superscalar
sbt "testOnly superscalar.frontend.ICacheSpec"
```

### 波形调试

```bash
# 生成 Verilog
sbt "runMain superscalar.GenerateVerilogSim"

# 查看波形（需要集成到仿真器）
gtkwave wave.vcd
```

### 关键波形信号

```
- clock
- reset
- state
- io_cpu_req_valid
- io_cpu_req_bits_addr
- io_cpu_resp_valid
- io_mem_req_fire
- readTag vs savedTag
```

## 📝 集成步骤

### Step 1: 添加到 Frontend

```scala
class MyFrontend extends Module {
  val icache = Module(new ICacheWrapper())
  icache.io.cpu.addr := pc
  // ... 连接其他接口
}
```

### Step 2: 连接到内存系统

```scala
// 在顶层模块
frontend.io.mem <> memArbiter.io.ifetch
```

### Step 3: 配置参数

```scala
implicit val icacheConfig = ICacheConfig(
  numSets = 64,
  blockSize = 32,
  numWays = 1
)
```

### Step 4: 测试验证

```scala
// 运行测试程序
val test = Module(new ICachePerformanceTest())
test.io.start := true.B

// 查看统计
when(test.io.done) {
  printf("Hit Rate: %d%%\n", test.io.stats.hitRate)
}
```

## 🔍 常用调试技巧

### 1. 打印状态转换

```scala
when(state =/= RegNext(state)) {
  printf("State: %d -> %d\n", RegNext(state), state)
}
```

### 2. 监控命中/缺失

```scala
when(state === sCompareTag) {
  when(hit) {
    printf("HIT @ 0x%x\n", savedAddr)
  }.otherwise {
    printf("MISS @ 0x%x\n", savedAddr)
  }
}
```

### 3. 验证数据正确性

```scala
when(io.cpu.resp.valid) {
  printf("Inst[0] = 0x%x @ PC=0x%x\n", 
    io.cpu.resp.data(0), savedAddr)
}
```

## 📚 相关文档

- **详细设计**: `ICACHE_DESIGN.md`
- **源代码**: `src/main/scala/superscalar/frontend/icache.scala`
- **使用示例**: `src/main/scala/superscalar/frontend/FrontendWithCache.scala`

## 💡 提示

- ✅ 先用小程序测试（顺序执行）
- ✅ 观察缺失模式，调整参数
- ✅ 使用性能计数器分析
- ⚠️ 注意跨块边界情况
- ⚠️ 考虑与分支预测的交互

---

**快速开始**: 从 `ICacheWrapper` 开始，它提供了最简单的接口！
**遇到问题**: 检查状态机和内存接口连接
**性能不佳**: 分析命中率，考虑增加容量或改为组相联

**最后更新**: 2025-10-31

