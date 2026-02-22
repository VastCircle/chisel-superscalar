## boom 如何选择分支预测器的结果

**不是简单“谁优先级高就选谁”，而是按配置把多个预测器**串联/并联组合，具体“谁覆盖谁”写在各个 `BranchPredictorBank` 里。可以分两层看：

---

### 1. 顶层结构：`ComposedBranchPredictorBank` 只是“接线板”

`ComposedBranchPredictorBank` 本身不做选择逻辑，只是：

- 调 `getBPDComponents(io.resp_in(0), p)` 拿到：
  - `components: Seq[BranchPredictorBank]`
  - `resp: BranchPredictionBankResponse`
- 把全局输入 `f0_pc/f0_mask/f1_ghist` 广播给每个组件
- 把 `io.resp := resp` 作为**最终**预测结果  
  也就是说，**真正的组合和优先级，是在 `getBPDComponents` 里配好的 wiring 决定的**。

---

### 2. 不同 Config 下的组合与优先级

在 `common/config-mixins.scala` 里用 `branchPredictor = ((resp_in, p) => { ... })` 指定组合方式：

#### 2.1 默认：`WithTAGELBPD`（TAGE-L 组合）

```scala
val loop = Module(new LoopBranchPredictorBank)
val tage = Module(new TageBranchPredictorBank)
val btb  = Module(new BTBBranchPredictorBank)
val bim  = Module(new BIMBranchPredictorBank)
val ubtb = Module(new FAMicroBTBBranchPredictorBank)

ubtb.io.resp_in(0) := resp_in
bim.io.resp_in(0)  := ubtb.io.resp
btb.io.resp_in(0)  := bim.io.resp
tage.io.resp_in(0) := btb.io.resp
loop.io.resp_in(0) := tage.io.resp

(preds = Seq(loop, tage, btb, ubtb, bim), resp_out = loop.io.resp)
```

理解为一个“管道”：

1. **uBTB/FAMicroBTB**：  
   - 从 `resp_in` 开始（全 0 / 默认 not-taken）。
   - 如果命中，就为某些槽位填上 `predicted_pc`（目标地址），一般只改**目标**，不必强制设 taken。
2. **BIM**：  
   - 看到 uBTB 过来的 `resp`，基于 BIM 表更新/生成 `taken` bit。  
   - 默认：**方向 taken/not-taken 以 BIM 为底。**
3. **BTB**：  
   - 在 BIM 的方向基础上，如果 BTB 命中，就用自己的目标覆盖 `predicted_pc`。  
   - 方向（taken）仍主要来自 BIM。
4. **TAGE**：  
   - 看 `resp_in`（上一步 BTB+ Bim 的结果），基于 TAGE 的 ctr 决定是否**覆盖 `taken`**。  
   - 实现中通常是：  
     - 命中 TAGE 表时，如果 TAGE 的计数器足够“强”，就用 TAGE 的 taken；  
     - 否则保留之前的 `altpred`（也就是前面预测器给的 taken）。
5. **Loop predictor**：  
   - 以 `io.resp_in(0).f3(w).taken` 为输入（也就是 TAGE 之后的方向），再根据循环检测逻辑，**只在认为是稳定循环时覆盖 taken**。  
   - 最终 `io.resp.f3(w).taken := columns(w).io.f3_pred`。

**优先级直观顺序**（按谁最后能改动结果）：

> uBTB 目标 < BIM 方向 < BTB 目标 < TAGE 方向 < Loop 方向（最强，只改 F3 的 taken）

所以多个预测器都有结果时，**后面的组件在各自关心的字段上覆盖前面的结果**；没覆盖的字段就沿用前面的。

---

#### 2.2 `WithBoom2BPD`（简化：BIM + BTB + GShare）

```scala
val gshare = new TageBranchPredictorBank(单表 TAGE 配置)
val btb    = new BTBBranchPredictorBank
val bim    = new BIMBranchPredictorBank

bim.io.resp_in(0)    := resp_in
btb.io.resp_in(0)    := bim.io.resp
gshare.io.resp_in(0) := btb.io.resp

resp_out = gshare.io.resp
```

- 底层逻辑类似：**BIM 打基础方向 → BTB 决定目标 → GShare(TAGE 单表) 再修正方向**。

---

#### 2.3 `WithAlpha21264BPD`（GBIM+LBIM 并联 + Tourney）

```scala
val btb    = new BTBBranchPredictorBank
val gbim   = new HBIMBranchPredictorBank()                 // 全局
val lbim   = new HBIMBranchPredictorBank(useLocal=true)    // 局部
val tourney= new TourneyBranchPredictorBank

gbim.io.resp_in(0)     := resp_in
lbim.io.resp_in(0)     := resp_in
tourney.io.resp_in(0)  := gbim.io.resp
tourney.io.resp_in(1)  := lbim.io.resp
btb.io.resp_in(0)      := tourney.io.resp

resp_out = btb.io.resp
```

这里是**并行 + 选择**：

- GBIM / LBIM 各自独立给出 taken；
- Tourney 里有选择器（按历史效果训练），在两者之间选一个为最终方向；
- BTB 再给目标地址。

**所以这个模式是真正意义上的“哪路预测更靠谱用哪路”，选择逻辑在 `TourneyBranchPredictorBank` 里。**

---

### 3. 前端最终用哪个预测？

无论内部怎么组合，前端只看到一个 `BranchPredictionBundle`：

- `bpd.io.resp.f1/f2/f3.preds(i)`：每个 fetch 槽位的最终 taken / is_br / is_jal / predicted_pc。
- 前端再做两件事：
  1. 在当前 fetch 包内，对所有槽位 `i` 看：  
     `predicted_pc.valid && (is_jal || (is_br && taken))`，决定**哪个指令触发 redirect**（优先编码最前面的）。
  2. 用这个 chosen 槽位的 `predicted_pc` 作为下一个 PC。

也就是说：**多预测器之间的“谁赢谁输”，已经在 BPD 内部通过 wiring 和各自的覆盖逻辑解决了，前端只对“最终结果 + 最前面的那个 taken 分支”做一次选择。**

---

### 简短总结

- 多个预测器的结果不是并排给前端选，而是在 `ComposedBranchPredictorBank` 里按 Config **串联/并联组合**；
- **串联模式（TAGE-L, Boom2）**：后面的组件按字段（主要是 taken / target）覆盖前面的结果，形成一个“层层 refine”的 pipeline；
- **并联 + Tourney 模式（Alpha21264）**：GBIM/LBIM 并行预测，由 Tourney 选择一个，然后再交给 BTB；
- 前端只用组合后的 `BranchPredictionBundle`，再在一个 fetch 包内选“最前面的 taken/JAL/JALR” 来 redirect。