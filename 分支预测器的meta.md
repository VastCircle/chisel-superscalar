
### 整体图：meta 是“各子预测器内部状态的打包快照”

在香山里，**“分支预测 meta” 不是某一个模块单独算出来的一坨东西，而是每个预测器组件算出自己的 meta，再由 `Composer` 串起来**，最终变成：

- 预测时：`BranchPredictionResp.last_stage_meta`
- 提交更新时：`BranchPredictionUpdate.meta`

核心打包逻辑在 `Composer`：

```23:26:src/main/scala/xiangshan/frontend/Composer.scala
class Composer(implicit p: Parameters) extends BasePredictor ... {
  val (components, resp) = getBPDComponents(io.in.bits.resp_in(0), p)
  io.out := resp
```

```35:61:src/main/scala/xiangshan/frontend/Composer.scala
var metas   = 0.U(1.W)
var meta_sz = 0
for (c <- components) {
  ...
  if (c.meta_size > 0) {
    metas = (metas << c.meta_size) | c.io.out.last_stage_meta(c.meta_size - 1, 0)
  }
  meta_sz = meta_sz + c.meta_size
}
require(meta_sz <= MaxMetaLength)
io.out.last_stage_meta := metas
```

注意两点：

- **每个组件 `c` 自己定义 `meta_size` 和 `io.out.last_stage_meta`（局部 meta）**；
- `Composer` 把所有组件的 meta 按顺序拼成一个大 `UInt`，放进 `BranchPredictionResp.last_stage_meta`：

```711:721:src/main/scala/xiangshan/frontend/FrontendBundle.scala
class BranchPredictionResp ... {
  ...
  val last_stage_meta      = UInt(MaxMetaLength.W)
  val last_stage_spec_info = new Ftq_Redirect_SRAMEntry
  val last_stage_ftb_entry = new FTBEntry
}
```

FTQ 在 BPU s3 阶段把这个 meta 写进自己的 SRAM：

```668:673:src/main/scala/xiangshan/frontend/NewFtq.scala
ftq_meta_1r_sram.io.wen             := io.fromBpu.resp.bits.lastStage.valid(3)
ftq_meta_1r_sram.io.waddr           := io.fromBpu.resp.bits.lastStage.ftq_idx.value
ftq_meta_1r_sram.io.wdata.meta      := io.fromBpu.resp.bits.last_stage_meta
ftq_meta_1r_sram.io.wdata.ftb_entry := io.fromBpu.resp.bits.last_stage_ftb_entry
```

提交时，FTQ 读出这一坨 `meta`，塞进 `BranchPredictionUpdate.meta`，再喂回 BPU 训练：

```754:769:src/main/scala/xiangshan/frontend/FrontendBundle.scala
class BranchPredictionUpdate ... {
  ...
  val meta = UInt(MaxMetaLength.W)
  ...
}
```

而在 BPU 侧，`Composer` 再把这坨 `meta` **反向拆开**发还给每个组件：

```73:78:src/main/scala/xiangshan/frontend/Composer.scala
var update_meta = io.update.bits.meta
for (c <- components.reverse) {
  c.io.update           := io.update
  c.io.update.bits.meta := update_meta
  update_meta = update_meta >> c.meta_size
}
```

---

### 具体组件里 meta 是什么：举几个代表

#### 1. Bim（双位饱和计数器表）的 meta：就是“当时读到的计数器”

```54:57:src/main/scala/xiangshan/frontend/Bim.scala
val s1_latch_meta       = s1_read.asUInt  // 所有way的 2-bit counter 拼成一坨
override val meta_size = s1_latch_meta.getWidth

io.out.last_stage_meta :=
  RegEnable(RegEnable(s1_latch_meta, io.s1_fire(0)), io.s2_fire(0))
```

- **生成时机**：s1 读出 BIM 的各个计数器 → s2/s3 寄存后作为 `last_stage_meta`。
- **内容**：当前 fetch block 对应的所有候选分支在 BIM 里的原始 2-bit 计数器。
- **用途（update 阶段）**：更新 BIM 时，用 meta 里的旧计数器做饱和加减，避免再读一遍表：

```80:85:src/main/scala/xiangshan/frontend/Bim.scala
val oldCtrs =
  VecInit((0 until numBr).map(i =>
    Mux(wrbypass.io.hit && wrbypass.io.hit_data(i).valid,
      wrbypass.io.hit_data(i).bits,
      update.meta(2*i+1, 2*i)  // 从 meta 取旧 ctr
    )
  ))
```

#### 2. TAGE 的 meta：`TageMeta`，描述“哪个表提供、计数器、SC 相关信息等”

定义：

```118:135:src/main/scala/xiangshan/frontend/Tage.scala
class TageMeta(implicit p: Parameters) extends TageBundle with HasSCParameter {
  val providers     = Vec(numBr, ValidUndirectioned(UInt(log2Ceil(TageNTables).W)))
  val providerResps = Vec(numBr, new TageResp_meta)
  val altUsed       = Vec(numBr, Bool())
  val basecnts      = Vec(numBr, UInt(2.W))
  val allocates     = Vec(numBr, UInt(TageNTables.W))
  val scMeta        = if (EnableSC) Some(new SCMeta(SCNTables)) else None
  val pred_cycle    = if (!env.FPGAPlatform) Some(UInt(64.W)) else None
  val use_alt_on_na = if (!env.FPGAPlatform) Some(Vec(numBr, Bool())) else None
}
```

在 `Tage` 里：

```616:617:src/main/scala/xiangshan/frontend/Tage.scala
val resp_meta          = Wire(new TageMeta)
override val meta_size = resp_meta.getWidth
...
io.out.last_stage_meta := resp_meta.asUInt
```

`resp_meta` 在 s2/s3 用各张 TAGE 表的选中 provider、备选 provider、SC 输出、base Bim 计数器等信息填好（代码略多，就不全贴），它回答的问题是：

- 每个分支 **是哪个 TAGE 表** 提供预测？
- 提供者/备用者的 **计数器值** 是多少？
- SC 的各个子表在这一拍给了什么预测/计数？
- 哪些位置要给 TAGE 分配新表项（`allocates`）？

在 update 端，TAGE 和 SC 都把 `BranchPredictionUpdate.meta` 反解释成 `TageMeta` 使用：

```693:711:src/main/scala/xiangshan/frontend/Tage.scala
val u_meta     = io.update.bits.meta.asTypeOf(new TageMeta)
val updateMeta = Wire(new TageMeta)
update.meta := updateMeta.asUInt
updateMeta  := RegEnable(u_meta, io.update.valid)
for (i <- 0 until numBr) {
  updateMeta.providers(i).bits := RegEnable(
    u_meta.providers(i).bits,
    u_meta.providers(i).valid && u_valids_for_cge(i)
  )
  updateMeta.providerResps(i) := RegEnable(
    u_meta.providerResps(i),
    u_meta.providers(i).valid && u_valids_for_cge(i)
  )
  ...
}
```

再比如 `SC.scala` 里也会拿 `updateTageMeta = updateMeta`，利用里面的 provider/ctr 信息来训练自举校正器。

#### 3. ITTAGE 的 meta：`ITTageMeta`，记录 JALR 预测的 provider/target

定义/生成：

```106:107:src/main/scala/xiangshan/frontend/ITTAGE.scala
class ITTageMeta(implicit p: Parameters) extends XSBundle with ITTageParams { ... }

467:469:src/main/scala/xiangshan/frontend/ITTAGE.scala
val resp_meta = WireInit(0.U.asTypeOf(new ITTageMeta))
io.out.last_stage_meta := resp_meta.asUInt
```

更新时再次反解释：

```487:500:src/main/scala/xiangshan/frontend/ITTAGE.scala
val u_meta = io.update.bits.meta.asTypeOf(new ITTageMeta)
updateMeta := RegEnable(u_meta, io.update.valid)
updateMeta.provider.bits := RegEnable(
  u_meta.provider.bits,
  io.update.valid && u_meta.provider.valid
)
updateMeta.providerTarget := RegEnable(
  u_meta.providerTarget,
  io.update.valid && u_meta.provider.valid
)
updateMeta.allocate.bits := RegEnable(
  u_meta.allocate.bits,
  io.update.valid && u_meta.allocate.valid
)
updateMeta.altProvider.bits := RegEnable(
  u_meta.altProvider.bits,
  io.update.valid && u_meta.altProvider.valid
)
...
```

ITTAGE 用这些 meta 来决定：

- 哪一级 ITTAGE 表承担了这次 JALR 的预测；
- provider/altProvider 的旧 target/ctr 是多少；
- 这次要不要重写 target / 分配新 entry / 调整 useful 位。

#### 4. RAS 的 meta：`RASMeta`，记录返回栈关键指针（ssp / TOSW）

在新 RAS 中：

```696:706:src/main/scala/xiangshan/frontend/newRAS.scala
val last_stage_meta = Wire(new RASMeta)
last_stage_meta.ssp  := s3_meta.ssp
last_stage_meta.TOSW := s3_meta.TOSW

io.out.last_stage_meta              := last_stage_meta.asUInt
io.out.last_stage_spec_info.sctr    := s3_meta.sctr
io.out.last_stage_spec_info.ssp     := s3_meta.ssp
io.out.last_stage_spec_info.TOSW    := s3_meta.TOSW
io.out.last_stage_spec_info.TOSR    := s3_meta.TOSR
io.out.last_stage_spec_info.NOS     := s3_meta.NOS
io.out.last_stage_spec_info.topAddr := s3_top
```

- `meta` 里只放最关键、更新时需要的 `ssp` / `TOSW`；
- 其他更大的状态（NOS、topAddr 等）放在 `last_stage_spec_info`，由 FTQ 单独存，用于 redirect 时恢复。

更新时，RAS 反解释 `BranchPredictionUpdate.meta` 为 `RASMeta`，用于在 miss-predicted call/ret 上修栈（对应 `stack.redirect_*` 那一大串逻辑）。

#### 5. FTB / Fake FTB / 其他组件

类似：

- `FTB.scala`：`override val meta_size = WireInit(0.U.asTypeOf(new FTBMeta)).getWidth`，meta 中记录 FTB 命中路、是否多 entry 命中、强偏置信息等；
- `FauFTB.scala`：有自己定义的 `FauFTBMeta`，存的是 fast uBTB 的状态；
- 某些组件若不需要 meta，会把 `meta_size` 设为 0（比如纯组合校正的模块）。

---

### 总结成一句话

- **生成时（预测阶段）**：每个预测器组件在 s2/s3 把“这次预测相关、将来更新时不容易/不划算重算”的内部状态打包成本地 meta（`FooMeta`），通过 `io.out.last_stage_meta` 输出；`Composer` 把所有组件的 meta 串成一个 `last_stage_meta`，经 FTQ 存入队列。
- **使用时（更新阶段）**：提交后，FTQ 把对应 entry 的 `meta` 放进 `BranchPredictionUpdate.meta`，`Composer` 再切片发回各组件，每个组件把自己那一段 reinterpret 成本地的 `FooMeta`，据此做权重更新、替换、target 修正等。

所以你可以把 meta 理解为：**“这条预测时，各个 predictor 的内部 decision trace 被打包成的一次性快照”，预测时算好、提交时直接用来训练，避免长路径重算和跨模块传大量信号。**