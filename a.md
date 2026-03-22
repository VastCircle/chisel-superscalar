比方说我 对 8000014 ， 8000015 ， 8000016 做了1字节的store , 然后同时对8000014 做四字节的load ，这个也需要处理的吧
我去看一下 XiangShan 的 StoreQueue / StoreBuffer 代码和已有文档，重点找处理“部分重叠 store 与 load”的转发和排序逻辑，然后结合你举的 1B store + 4B load 的例子给你画清楚整个处理流程。

[8 tools called]

### 场景回顾

你举的例子是：

- 有三条 1 字节 store：`8000014`、`8000015`、`8000016`
- 同时有一条 4 字节 load：`8000014`–`8000017`

这是典型的“**部分重叠 store → load 转发**”场景，XiangShan 的 StoreQueue 是按 **字节粒度** 来做 forward 的，能精确处理这种情况。

---

### 1. SQ 里是“按字节”存的

`sqData8Module` 可以看出，SQ 对每个 entry 维护的是 8bit 粒度：

```93:99:src/main/scala/xiangshan/mem/lsqueue/StoreQueueData.scala
class SQData8Entry(implicit p: Parameters) extends XSBundle {
  val valid = Bool() // this byte is valid
  val data = UInt((XLEN/8).W)
}
```

- 对每个 store，写入时会把对应字节的 `valid` 置 1，并写 `data`。
- 比如你那三条 1B store，对应 entry 在各自字节上的 `valid` 只覆盖一个 bit。

---

### 2. load 发起 forward 查询：按地址+mask 选中“它之前的 store”

在 `StoreQueue` 的 forward 部分（load_s1）：

```620:648:src/main/scala/xiangshan/mem/lsqueue/StoreQueue.scala
for (i <- 0 until LoadPipelineWidth) {
  ...
  val differentFlag = deqPtrExt(0).flag =/= io.forward(i).sqIdx.flag
  val forwardMask = io.forward(i).sqIdxMask
  ...
  val allValidVec  = VecInit((0 until StoreQueueSize).map(j => addrvalid(j) && datavalid(j) && allocated(j)))
  ...
  val forwardMask1 = Mux(differentFlag, ~deqMask, deqMask ^ forwardMask)
  val forwardMask2 = Mux(differentFlag, forwardMask, 0.U(StoreQueueSize.W))
  val canForward1 = forwardMask1 & allValidVec.asUInt
  val canForward2 = forwardMask2 & allValidVec.asUInt
  val needForward = Mux(differentFlag, ~deqMask | forwardMask, deqMask ^ forwardMask)
  ...
  dataModule.io.needForward(i)(0) := canForward1 & vaddrModule.io.forwardMmask(i).asUInt
  dataModule.io.needForward(i)(1) := canForward2 & vaddrModule.io.forwardMmask(i).asUInt

  vaddrModule.io.forwardMdata(i) := io.forward(i).vaddr
  vaddrModule.io.forwardDataMask(i) := io.forward(i).mask
  paddrModule.io.forwardMdata(i) := io.forward(i).paddr
  paddrModule.io.forwardDataMask(i) := io.forward(i).mask
}
```

关键点：

- `sqIdxMask` / `deqMask` 用来只选 **“比这条 load 更老的 store”**（按环形指针和 flag 做年龄判断），保证顺序正确。
- `paddrModule` / `vaddrModule` 的 `forwardMmask` 再根据 **地址+字节 mask** 过滤出真正重叠的 SQ entry：
  - 只要 store 的地址行对得上，且 `(storeMask & loadMask).orR`，就认为这条 store 可能对这次 load 的某些字节有贡献。
- `canForward1/2` 把这些 entry 里 **addrvalid & datavalid & allocated** 的挑出来，组成对 data 模块的 `needForward` 信号。

---

### 3. SQData8Module：对每个字节选“最近的老 store”并给出 byte-level forwardData

在 `SQData8Module` 里：

```120:126:src/main/scala/xiangshan/mem/lsqueue/StoreQueueData.scala
val needForward = Input(Vec(numForward, Vec(2, UInt(numEntries.W))))
val forwardValidFast = Vec(numForward, Output(Bool()))
val forwardValid = Vec(numForward, Output(Bool()))
val forwardData = Vec(numForward, Output(UInt(8.W)))
```

以及下面的 `parallelFwd` 归约逻辑（略在片段里）：

- 对每个 load，每个 SQ entry，如果 `needForward(i)(k)(j)` 为真且该字节 `valid`，则在 `matchResultVec` 中打上一个候选。
- 再用 `ParallelOperation` 从这些候选里 **按“entry 越年轻优先级越高”** 归约，得到某个字节最终应该从哪条 store 拿数据。
- 结果按 **字节** 给出：`forwardMask`（哪个字节被 forward）+ `forwardData`（每个字节 8bit 数据）。

因此：

- 对你这个例子里的 load（`8000014..17`，mask 覆盖4个字节）：
  - 对地址 14 的那个字节，SQ 会找到 **最年轻的、地址=14 且覆盖这个字节的 store**，拿它的 1B 数据；
  - 对地址 15、16 同理；
  - 对地址 17，如果没有任何老 store 覆盖，就 **不 forward**，这个字节保持由 DCache 提供。

最后，在 LoadUnit 里，**按字节把 forwardData 覆盖到从 DCache 拿到的 32bit/64bit load 数据上**，形成最终 load 结果。

---

### 4. 部分重叠 & 数据还没 ready 的情况

还有两类保护逻辑：

```692:697:src/main/scala/xiangshan/mem/lsqueue/StoreQueue.scala
val dataInvalidMask1 = ((addrValidVec.asUInt & ~dataValidVec.asUInt & vaddrModule.io.forwardMmask(i).asUInt) | unaligned.asUInt & allocated.asUInt) & forwardMask1.asUInt
val dataInvalidMask2 = ((addrValidVec.asUInt & ~dataValidVec.asUInt & vaddrModule.io.forwardMmask(i).asUInt) | unaligned.asUInt & allocated.asUInt) & forwardMask2.asUInt
val dataInvalidMask = dataInvalidMask1 | dataInvalidMask2
io.forward(i).dataInvalidFast := dataInvalidMask.orR
```

- 若有老 store 的 **地址已经 match**，但 **数据还没写完 SQ（`datavalid=0`）**，或者这条 store 记为 `unaligned`，就置 `dataInvalidFast`。
- LoadUnit 收到 `dataInvalidFast / dataInvalid` 会 **重放 load**，等这些 store 的数据 ready 后再 forward，防止拿错/不完整的数据。

---

### 5. 结合你给的具体例子

指令顺序大致是：

1. `sb  ... , 8000014`  
2. `sb  ... , 8000015`  
3. `sb  ... , 8000016`  
4. `lw  x?, 8000014`  （掩码覆盖 14,15,16,17 四个字节）

假设这三条 store 都已经：

- 进了 SQ 且 `allocated=1`
- 地址 `addrvalid=1`
- 数据 `datavalid=1`（且 mask 只包含自身的那个字节）

那么：

- load 发起 SQ forward 查询时：
  - SQ 用 paddr/vaddr+mask 找到这三条 store，且都在 load 之前。
  - 对 14、15、16 这三个字节，SQData8Module 会分别选出对应的那条 store 的 1B 数据。
  - 对 17 这个字节，没有匹配的 store，forwardMask 对应 bit=0，保持 DCache 原值。
- LoadUnit 把这 4 个字节拼起来，得到的结果就是：
  - 低 3 字节来自 SQ（刚刚那三个 sb），
  - 第 4 字节来自 L1D（或更下层内存）。

如果有某条 store 地址已知但数据还没写完（`addrvalid=1, datavalid=0`），那一拍就会打 `dataInvalid`，这条 load 被重放，等数据 ready 后再 forward，**不会读到部分更新的数据**。

---

### 小结

- **XiangShan 的 SQ 是按字节存数+按字节 forward 的**，可以精细处理你的“多个 1B store + 一个 4B load 部分重叠”的情况。
- Forward 只考虑 **比 load 老的 store**，并对每个字节选 **最近的老 store**；没被覆盖到的字节从 DCache 读。
- 若有匹配的老 store 但地址/数据尚未 ready 或存在 `unaligned` 特殊情况，就通过 `dataInvalid/addrInvalid` 让 load 重放，保证不会拿到错误或部分更新的数据。