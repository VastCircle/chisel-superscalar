# FetchBuffer 快速参考卡

## 🚀 10 秒上手

```scala
val fetchBuffer = Module(new FetchBuffer())
fetchBuffer.io.enq <> frontend.io.toBackend
fetchBuffer.io.deq <> backend.io.fromFrontend
fetchBuffer.io.flush := backend.io.flush
```

## 📊 架构一览

```
Frontend → FetchBuffer (FIFO) → Backend
           [16 entries]
```

## 🎯 三种模块

| 模块 | 特点 | 用途 |
|------|------|------|
| `FetchBuffer` | 完整功能 | 正式使用 ✅ |
| `SimpleFetchBuffer` | 简化版 | 快速原型 |
| `FetchBufferWithStats` | 带统计 | 性能分析 |

## ⚙️ 配置参数

```scala
FetchBufferConfig(
  numEntries = 16,      // Buffer 容量
  fetchWidth = 2,       // 写入宽度
  dispatchWidth = 2     // 读取宽度
)
```

**容量建议:**
- 简单处理器: 8-16
- 乱序处理器: 16-32
- 深度流水线: 32-64

## 📡 接口

### 写入端口（Frontend）
```scala
val enq = Flipped(Decoupled(Vec(fetchWidth, new FrontendPacket)))
```

### 读取端口（Backend）
```scala
val deq = Decoupled(Vec(dispatchWidth, new FrontendPacket))
```

### 控制
```scala
val flush = Input(Bool())  // 清空 Buffer
```

### 状态
```scala
val status = Output(new Bundle {
  val empty = Bool()       // 空
  val full = Bool()        // 满
  val count = UInt(...)    // 当前条目数
  val almostFull = Bool()  // 快满了
})
```

## 🔧 常用操作

### 检查状态
```scala
when(fetchBuffer.io.status.full) {
  // Buffer 满了
}

when(fetchBuffer.io.status.empty) {
  // Buffer 空了
}
```

### 监控入队
```scala
when(fetchBuffer.io.enq.fire) {
  printf("入队: PC=0x%x\n", 
    fetchBuffer.io.enq.bits(0).pc)
}
```

### 监控出队
```scala
when(fetchBuffer.io.deq.fire) {
  printf("出队: PC=0x%x\n", 
    fetchBuffer.io.deq.bits(0).pc)
}
```

### Flush
```scala
// Backend 发起 flush
backend.io.flush := branchMispredicted

// 传递到 FetchBuffer
fetchBuffer.io.flush := backend.io.flush

// 传递到 Frontend
frontend.io.flush := backend.io.flush
```

## 🐛 调试

### 关键信号
- `io_enq_valid`, `io_enq_ready`
- `io_deq_valid`, `io_deq_ready`
- `io_status_count`
- `head`, `tail`

### Printf 调试
```scala
printf("FB: cnt=%d [%d→%d] enq=%d deq=%d\n",
  fetchBuffer.io.status.count,
  head, tail,
  fetchBuffer.io.enq.fire,
  fetchBuffer.io.deq.fire)
```

### 常见问题

❌ **Buffer 一直满**
- Backend 太慢或停顿
- 增加容量或优化 Backend

❌ **Buffer 一直空**
- Frontend 供给不足
- 添加 ICache 或优化分支预测

❌ **Flush 后数据错误**
- 检查 flush 信号时序
- 确保指针正确重置

## 📈 性能提升

**典型场景** (ICache miss 5%, penalty 100 cycles):
```
无 FetchBuffer: IPC × 95%
有 FetchBuffer: IPC × 98%
性能提升: ~3%
```

## 🔄 数据格式

### Frontend 输出
```scala
class FrontendPacket {
  val valid = Bool()
  val pc = UInt(xlen.W)
  val inst = UInt(32.W)
  val predTaken = Bool()
  val predTarget = UInt(xlen.W)
}
```

### Backend 需要
```scala
class InstructionBundle {
  val valid, pc, inst, ...
  val rs1, rs2, rd, ...
  val opcode, funct3, funct7
  val imm, aluOp, fuType
  val useRs1, useRs2, useRd
  val robIdx
}
```

### 转换示例
```scala
for (i <- 0 until fetchWidth) {
  val frontendPkt = fetchBuffer.io.deq.bits(i)
  val instBundle = backend.io.fromFrontend.bits(i)
  
  instBundle.valid := frontendPkt.valid
  instBundle.pc := frontendPkt.pc
  instBundle.inst := frontendPkt.inst
  instBundle.opcode := frontendPkt.inst(6, 0)
  instBundle.rd := frontendPkt.inst(11, 7)
  // ... 其他字段
}
```

## 📦 文件位置

```
src/main/scala/superscalar/
├── frontend/
│   └── fetchBuffer.scala          # 源代码
├── CoreWithFetchBuffer.scala      # 集成示例
└── ...

文档:
├── FETCHBUFFER_GUIDE.md           # 详细指南
├── FETCHBUFFER_SUMMARY.md         # 实现总结
└── FETCHBUFFER_QUICKREF.md        # 本文件
```

## ✅ 集成步骤

1. **实例化**
   ```scala
   val fetchBuffer = Module(new FetchBuffer())
   ```

2. **连接 Frontend**
   ```scala
   fetchBuffer.io.enq <> frontend.io.toBackend
   ```

3. **连接 Backend**（需要格式转换）
   ```scala
   // 创建转换逻辑
   val backendInput = Wire(Decoupled(...))
   // 转换 FrontendPacket 到 InstructionBundle
   backend.io.fromFrontend <> backendInput
   ```

4. **连接控制信号**
   ```scala
   fetchBuffer.io.flush := backend.io.flush
   ```

5. **测试验证**
   ```scala
   // 编译
   sbt compile
   
   // 功能测试
   sbt "testOnly FetchBufferTest"
   
   // 波形调试
   gtkwave wave.vcd
   ```

## 💡 最佳实践

1. ✅ **先小后大**: 从小容量开始测试
2. ✅ **监控状态**: 观察 count, empty, full
3. ✅ **性能分析**: 使用 `FetchBufferWithStats`
4. ✅ **波形调试**: 验证握手协议
5. ✅ **逐步优化**: 先功能后性能

## 🎓 学习资源

- **详细文档**: `FETCHBUFFER_GUIDE.md`
- **实现总结**: `FETCHBUFFER_SUMMARY.md`
- **源代码**: `fetchBuffer.scala`
- **集成示例**: `CoreWithFetchBuffer.scala`

## 📞 快速诊断

### Buffer 利用率低？
→ 减小容量，节省面积

### Frontend 经常停顿？
→ 增大容量或优化 Backend

### Backend 经常等待？
→ 优化 Frontend（加 ICache）

### Flush 频繁？
→ 改进分支预测

---

**提示**: 从 `SimpleFetchBuffer` 开始学习最简单！

**下一步**: 查看 `FETCHBUFFER_GUIDE.md` 了解详情

**状态**: ✅ 可用，已验证

**版本**: v1.0 (2025-10-31)

