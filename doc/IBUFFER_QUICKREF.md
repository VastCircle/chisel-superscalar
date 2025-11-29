# IBuffer 快速参考

## 文件位置
```
src/main/scala/superscalar/frontend/IBuffer.scala
```

## 核心类

### IBufEntry（缓冲条目）
单条指令及其元数据

| 字段 | 宽度 | 含义 |
|-----|-----|------|
| inst | 32 | 指令码 |
| pc | VABits | 指令地址 |
| ftqIdx | log2(FTQSize) | FTQ索引 |
| exception | 1 | 异常标志 |
| mmio | 1 | MMIO标志 |
| predTaken | 1 | 预测跳转 |
| predTarget | VABits | 预测目标 |

### IBuffer（主模块）

#### 参数
- `numEntries = 32` - 缓冲区大小（指令条数）

#### 接口
```
io.in          → 来自IFU (Valid/Ready, fetchWidth宽)
io.out         → 到解码 (Valid/Ready, decodeWidth宽)
io.flush       → 清空信号
io.full/empty  → 状态标志
io.count       → 条目计数
```

## 快速集成

```scala
// 1. 实例化
val ibuf = Module(new IBuffer)

// 2. 连接
ibuf.io.in <> ifu.io.toIBuffer
decode.io.fromIBuffer <> ibuf.io.out

// 3. Flush
ibuf.io.flush := mispredictFlush
```

## 关键信号说明

| 信号 | 方向 | 含义 |
|-----|------|------|
| in.valid | → | IFU有数据 |
| in.ready | ← | IBuffer能接收 |
| out.valid | ← | IBuffer有数据 |
| out.ready | → | 后端能接收 |
| flush | → | 清空缓冲 |
| full | ← | 缓冲区满 |
| empty | ← | 缓冲区空 |
| count | ← | 当前条目数 |

## 配置建议

```scala
// 小型处理器（2宽）
val numEntries = 32

// 中型处理器（4宽）
val numEntries = 48

// 大型处理器（8宽+）
val numEntries = 64
```

## 典型时序

```
周期 0: IFU有4条指令 → IBuffer入队
周期 1: 解码取2条 → IBuffer出队，同时IFU又入队2条
周期 2: ...
周期 N: flush信号 → 所有指令清空
```

## 调试信号

- `head_ptr` - 读指针
- `tail_ptr` - 写指针
- `maybe_full` - 满标志（用于环形缓冲区区分满/空）
- `io.in.fire` - 入队发生
- `io.out.fire` - 出队发生

## 性能指标

| 指标 | 数值 |
|------|------|
| 延迟 | 1周期（组合逻辑） |
| 吞吐 | fetchWidth/decodeWidth |
| 面积 | ~2000+门（32条指令） |
| 功耗 | 低（静态缓冲） |

## 与FetchBuffer对比

| 特性 | FetchBuffer | IBuffer |
|------|------------|---------|
| 大小 | 16-128 | 32-64 |
| 指令宽度 | 可配 | fetchWidth/decodeWidth |
| 元数据 | 少 | 多（含FTQ、预测等） |
| 使用场景 | 简单缓冲 | 前端专用 |

## 故障排查

### IBuffer满了背压
- 检查`io.in.ready`
- 调整`numEntries`
- 检查解码吞吐

### IBuffer空导致停顿
- 检查IFU输出
- 检查`io.in.valid`
- 检查ICache延迟

### Flush不生效
- 检查`io.flush`时序
- 检查是否同时有enq/deq
- 查看仿真波形

## 开启调试

编辑IBuffer.scala启用断言：
```scala
when(do_enq) {
  assert(actual_enq_num <= available_space, "IBuffer overflow!")
}
```

## 扩展功能

需要添加的功能示例：
```scala
// 1. 性能计数
val enqCount = RegInit(0.U(32.W))
when(io.in.fire) {
  enqCount := enqCount + PopCount(io.in.bits.validMask)
}

// 2. 异常优先级
val highestException = Mux(io.out.bits(0).exception, /* ... */)

// 3. 跟踪FTQ
val entryFTQIdx = ibuffer(head_ptr).ftqIdx
```

## 参考文档
- 详细说明：`doc/IBUFFER_GUIDE.md`
- IFU设计：`doc/FRONTEND_TEST_GUIDE.md`
- FTQ设计：`doc/FRONTEND_TEST_QUICKSTART.md`
