# ICache 设计文档

## 概述

ICache（指令缓存）是超标量处理器前端的关键组件，负责缓存指令以减少访问内存的延迟。

## 架构特性

### 基本参数（可配置）

```scala
case class ICacheConfig(
  numSets: Int = 64,        // 缓存组数：64
  blockSize: Int = 32,      // 块大小：32字节（8条指令）
  numWays: Int = 1          // 路数：1（直接映射）
)
```

### 缓存结构

- **总容量**: 64 sets × 32 bytes = 2KB
- **映射方式**: 直接映射（Direct-Mapped）
- **缓存块**: 32 字节 = 8 条 RISC-V 指令
- **替换策略**: 直接映射，无需替换策略

### 地址格式（64位）

```
|-------- Tag --------|-- Index --|-- Offset --|
|     53 bits          |  6 bits   |   5 bits   |
```

- **Offset (5 bits)**: 块内字节偏移（0-31）
- **Index (6 bits)**: 选择哪个缓存组（0-63）
- **Tag (53 bits)**: 用于判断是否命中

## 模块结构

### 1. ICache 核心模块

```scala
class ICache(cacheConfig: ICacheConfig)(implicit config: SuperscalarConfig)
```

**接口：**

#### CPU 侧（Frontend）
```scala
val cpu = new Bundle {
  val req = Flipped(Valid(new Bundle {
    val addr = UInt(config.xlen.W)
  }))
  val resp = Output(new Bundle {
    val valid = Bool()
    val data = Vec(config.fetchWidth, UInt(32.W))
    val ready = Bool()
  })
}
```

#### 内存侧（AXI）
```scala
val mem = new Bundle {
  val req = Decoupled(new Bundle {
    val addr = UInt(config.xlen.W)
  })
  val resp = Flipped(Valid(new Bundle {
    val data = UInt(64.W)
  }))
}
```

### 2. ICacheWrapper 适配器

将 ICache 的请求/响应接口适配到 Frontend 的简单接口。

```scala
class ICacheWrapper(cacheConfig: ICacheConfig)(implicit config: SuperscalarConfig)
```

## 工作原理

### 状态机

ICache 使用 6 状态状态机：

```
1. sIdle       - 空闲，等待请求
2. sReadTag    - 读取标签（同步读取需要1周期）
3. sCompareTag - 比较标签，判断命中/缺失
4. sMemReq     - 发起内存读取请求
5. sMemResp    - 等待内存响应
6. sRefill     - 填充缓存块
```

### 访问流程

#### 缓存命中（3 周期）

```
周期1: sIdle -> sReadTag (发起标签读取)
周期2: sReadTag -> sCompareTag (标签到达)
周期3: sCompareTag -> sIdle (命中，返回数据)
```

#### 缓存缺失（N 周期）

```
周期1: sIdle -> sReadTag
周期2: sReadTag -> sCompareTag
周期3: sCompareTag -> sMemReq (缺失，发起内存请求)
周期4-N: sMemReq <-> sMemResp <-> sRefill (读取整个缓存块)
最后: sRefill -> sCompareTag -> sIdle (重新比较，这次命中)
```

### 缓存填充策略

- **块大小**: 32 字节 = 4 个双字（64位）
- **填充方式**: 每次从内存读取 64 位，需要 4 次读取填充整个块
- **对齐**: 读取地址按块大小对齐

## 超标量支持

ICache 支持每周期取 `fetchWidth` 条指令（配置为 2）：

```scala
val data = Vec(config.fetchWidth, UInt(32.W))  // 一次返回2条指令
```

**注意事项：**
- 如果取指地址跨越缓存块边界，可能需要额外处理
- 当前实现假设取指不跨块（简化版本）

## 性能特性

### 优点
- ✅ 命中时单周期访问（3周期总延迟）
- ✅ 支持超标量取指
- ✅ 简单的直接映射，硬件开销小
- ✅ 整块填充，利用空间局部性

### 局限
- ⚠️ 直接映射可能导致冲突缺失
- ⚠️ 缺失惩罚较大（需要填充整个块）
- ⚠️ 不支持跨块取指

### 性能计数器

ICache 内置性能计数器：
```scala
val hitCounter = RegInit(0.U(32.W))   // 命中次数
val missCounter = RegInit(0.U(32.W))  // 缺失次数
```

**命中率计算**: `hitRate = hitCounter / (hitCounter + missCounter)`

## 使用示例

### 在 Frontend 中集成

```scala
class FrontendWithCache(implicit config: SuperscalarConfig) extends Module {
  val io = IO(new Bundle {
    // 对外的内存接口
    val mem = new Bundle {
      val req = Decoupled(new Bundle {
        val addr = UInt(config.xlen.W)
      })
      val resp = Flipped(Valid(new Bundle {
        val data = UInt(64.W)
      }))
    }
    // ... 其他接口
  })
  
  // 实例化 ICache
  val icache = Module(new ICacheWrapper())
  
  // 连接 Frontend 和 ICache
  icache.io.cpu.addr := pc
  val fetchedInsts = icache.io.cpu.inst
  val instsValid = icache.io.cpu.valid
  
  // 连接 ICache 和内存
  icache.io.mem <> io.mem
}
```

### 配置参数调整

```scala
// 创建更大的缓存（4KB，4路组相联）
val largeCacheConfig = ICacheConfig(
  numSets = 64,
  blockSize = 64,
  numWays = 4
)

val icache = Module(new ICache(largeCacheConfig))
```

## 调试和测试

### 测试模块

使用内置的 `ICacheTest` 模块进行功能测试：

```scala
val test = Module(new ICacheTest)
test.io.addr := testAddr
test.io.start := true.B

// 等待完成
when(test.io.done) {
  printf("Got instructions: %x, %x\n", 
    test.io.inst(0), test.io.inst(1))
}
```

### 波形调试

重点观察的信号：
- `state`: 状态机状态
- `io_cpu_req_valid`: CPU 请求有效
- `io_cpu_resp_valid`: 响应有效
- `readTag`, `savedTag`: 标签比较
- `hitCounter`, `missCounter`: 性能计数

### 常见问题

#### 1. 命中率低
**原因**: 可能是工作集太大或冲突缺失多
**解决**: 增加缓存大小或使用组相联

#### 2. 缺失惩罚大
**原因**: 填充整个块需要多次内存访问
**解决**: 使用 Critical Word First 或 Early Restart 策略

#### 3. 跨块访问失败
**原因**: 当前实现不支持跨块取指
**解决**: 需要增加跨块处理逻辑

## 扩展建议

### 短期优化
1. [ ] 添加预取机制
2. [ ] 支持跨块取指
3. [ ] 实现 Critical Word First

### 中期优化
1. [ ] 改为组相联（2路或4路）
2. [ ] 添加 LRU 替换策略
3. [ ] 实现非阻塞缓存

### 长期优化
1. [ ] 多级缓存（L1 + L2）
2. [ ] 流水线化缓存访问
3. [ ] 自适应预取

## 性能分析

### 理论性能

假设：
- 内存延迟：100 周期
- 缓存命中率：95%
- 缓存命中延迟：3 周期

**平均访问时间**:
```
AMAT = HitTime + MissRate × MissPenalty
     = 3 + 0.05 × 100
     = 8 周期
```

### 实测建议

1. 运行标准测试程序（如 CoreMark）
2. 记录 hitCounter 和 missCounter
3. 分析不同工作负载的表现

## 参考资料

- [Hennessy & Patterson: Computer Architecture](https://www.elsevier.com/books/computer-architecture/hennessy/978-0-12-383872-8)
- [Cache Memory Design](https://en.wikipedia.org/wiki/CPU_cache)
- [RISC-V Privileged Specification](https://riscv.org/technical/specifications/)

## 版本历史

- **v1.0** (2025-10-31): 初始版本
  - 直接映射 ICache
  - 2KB 容量
  - 支持超标量取指

---

**文件位置**: `src/main/scala/superscalar/frontend/icache.scala`  
**维护者**: Chisel Superscalar Team  
**最后更新**: 2025-10-31

