// ========== 方案2：Redirect时清空ICache Pipeline的具体代码修改 ==========
// 
// 这是基于你现有icache.scala的修改示例
// 关键修改点已用注释标注

package superscalar.frontend

// ... 其他import保持不变 ...

class ICache(cacheConfig: ICacheConfig = ICacheConfig())(implicit p: Parameters) extends SSModule {
  val io = IO(new Bundle {
    // ... 其他IO保持不变 ...
    val ftqReq = Flipped(new ftqToIcacheIO)
    val toIfu = new toIfuIO()
    val icacheStop = Input(Bool())
    val perf = Output(new Bundle {
      val acquire = Bool()
    })
    val mem = new MemIO()
  })
  
  import cacheConfig._

  // ========== 【新增】Refill Epoch管理 ==========
  // 用于区分redirect前后的refill
  val refill_epoch = RegInit(0.U(2.W))  // 当前epoch（2位足够，可区分4个epoch）
  val refill_epoch_reg = RegInit(0.U(2.W))  // 当前refill所属的epoch
  
  // redirect时epoch递增
  when (io.ftqReq.redirect.valid) {
    refill_epoch := refill_epoch + 1.U
  }
  
  // 判断refill是否属于"旧世界"（stale）
  val refill_is_stale = refill_valid && (refill_epoch_reg =/= refill_epoch)
  val refill_active = refill_valid && !refill_is_stale  // 只有"新世界"的refill才算active

  // ========== 3阶段流水线信号（基本不变）==========
  val s0_valid = WireInit(false.B)
  val s1_ready, s2_ready = WireInit(false.B)
  val s0_fire,s1_fire, s2_fire = WireInit(false.B)
  val s0_flush,s1_flush,s2_flush = WireInit(false.B)

  // s0: 请求阶段
  s0_valid := io.ftqReq.req.valid
  s0_flush := io.ftqReq.redirect.valid  // redirect时flush pipeline
  val s0_vaddr = io.ftqReq.req.bits.startPC
  s0_fire := s0_valid && s1_ready && !s0_flush

  // s1: 标签比较阶段
  val s1_valid = cacheConfig.generatePipeControl(s0_fire,s1_fire, s1_flush, s0_flush)
  s1_flush := io.ftqReq.redirect.valid  // redirect时flush pipeline
  val s1_vaddr = RegEnable(s0_vaddr,0.U.asTypeOf(s0_vaddr),s0_fire)

  // s2: 数据输出阶段
  val s2_valid = cacheConfig.generatePipeControl(s1_fire, s2_fire, s2_flush, s1_flush)
  s2_flush := io.ftqReq.redirect.valid  // redirect时flush pipeline
  val s2_hit   = RegEnable(s1_hit,false.B,s1_fire)
  val s2_data  = RegEnable(s1_data,0.U.asTypeOf(s1_data),s1_fire)
  val s2_vaddr = RegEnable(s1_vaddr,0.U.asTypeOf(s1_vaddr),s1_fire)

  // ========== 重填逻辑（关键修改）==========
  val invalidated = Reg(Bool())
  val refill_valid = RegInit(false.B)
  val refill_fire = io.mem.req.fire
  val refill_cnt = RegInit(0.U(log2Ceil(refillCycles).W))

  // 【修改】s2_miss检测：只考虑active的refill
  val s2_miss = s2_valid && !s2_hit && !RegNext(refill_active)

  val refill_vaddr = s2_vaddr
  val refill_tag = refill_vaddr(tagBits + untagBits - 1, untagBits)
  val refill_idx = refill_vaddr(untagBits - 1, offsetBits)
  val refill_one_beat = io.mem.resp.valid
  val refill_done = io.mem.resp.valid && io.mem.resp.bits.last

  refill_cnt := Mux(refill_one_beat, refill_cnt + 1.U, refill_cnt)

  val replWay = if (isDM) 0.U else LFSR(16, refill_fire)(log2Ceil(numWays)-1, 0)

  // 【修改】refill状态控制：发起时记录epoch
  when (refill_fire) {
    refill_valid := true.B
    refill_epoch_reg := refill_epoch  // 【关键】记录这个refill属于哪个epoch
  }
  
  // refill完成时清空（即使stale也完成写入）
  when (refill_done) {
    refill_valid := false.B
    // 注意：即使refill_is_stale，数据也照样写入cache line（因为将来可能用到）
  }

  // ========== 标签比较逻辑（修改refill匹配）==========
  val s1_idx = s1_vaddr(untagBits-1, offsetBits)
  val s1_tag = s1_vaddr(ssParams.vaddrBitsExtended-1, untagBits)
  val s0_idx = s0_vaddr(untagBits-1, offsetBits)
  val s0_tag = s0_vaddr(ssParams.vaddrBitsExtended-1, untagBits)

  // 【修改】refill匹配：只匹配active的refill
  val refill_match_s1 = s2_valid && !s2_hit && 
                         (refill_idx === s1_idx) && 
                         (refill_tag === s1_tag) && 
                         refill_active &&  // 【关键】只匹配active的refill
                         s1_valid
                         
  val refill_match_s0 = s2_valid && !s2_hit && 
                         (refill_idx === s0_idx) && 
                         (refill_tag === s0_tag) && 
                         refill_active &&  // 【关键】只匹配active的refill
                         s0_valid

  val s1_refill_match_s0 = RegEnable(refill_match_s0, false.B, s0_fire)
  val s2_refill_match_s1 = RegEnable(refill_match_s1, false.B, s1_fire)
  val s2_refill_match_s0 = RegEnable(s1_refill_match_s0, false.B, s1_fire)

  // ========== s2_fire逻辑（关键修改）==========
  // 【修改】refill_ready：排除stale的refill
  val refill_ready = refill_done || s2_refill_match_s0 || s2_refill_match_s1
  val refill_ready_and_valid = refill_ready && !refill_is_stale  // 【关键】排除stale refill

  s2_fire := s2_valid && 
             (s2_hit || (!s2_hit && refill_ready_and_valid)) && 
             !s2_flush

  s2_ready := ((s2_hit || !s2_hit && refill_ready_and_valid) && !io.icacheStop) || !s2_valid

  // ========== 内存接口（关键修改）==========
  // 【修改】内存请求：只有非active的refill才允许新请求
  io.mem.req.valid := !(s2_refill_match_s0 || s2_refill_match_s1) && 
                       s2_miss && 
                       !refill_active  // 【关键】只有非active的refill才允许新请求
  
  io.mem.req.bits.addr := (refill_vaddr >> offsetBits) << offsetBits
  io.mem.req.bits.size := log2Ceil(blockSize).U
  io.mem.req.bits.cmd := SimpleBusCmd.readBurst
  io.mem.req.bits.id := 0.U
  io.mem.resp.ready := true.B

  // ========== 数据写入（保持不变）==========
  // 注意：即使refill_is_stale，数据也照样写入cache line
  // 因为将来可能访问到相同的地址
  when (refill_one_beat && !invalidated) {
    val expandedData = if (wordBits == 64) io.mem.resp.bits.data 
                      else Cat(io.mem.resp.bits.data, io.mem.resp.bits.data)
    dataArray.write(mem_idx, VecInit(Seq.fill(numWays) { expandedData }), wmask)
    refill_buffer(refill_cnt) := io.mem.resp.bits.data
  }

  // ========== 输出响应（基本不变）==========
  val s2_refill_row = row(s2_vaddr)
  io.toIfu.icacheResp.bits.data := Mux(s2_hit && !(s2_refill_match_s0 || s2_refill_match_s1), 
                                       s2_way_mux, 
                                       refill_buffer(s2_refill_row))
  io.toIfu.icacheResp.bits.ae := false.B
  io.toIfu.icacheResp.bits.replay := false.B
  io.toIfu.icacheResp.valid := s2_fire && !io.icacheStop

  // ... 其他代码保持不变 ...
}
