package superscalar.lsu

import chisel3._
import chisel3.util._
import org.chipsalliance.cde.config.Parameters
import superscalar.common._
import superscalar.backend.BackendParams
import superscalar.backend.exu.{MemoryRequest}
import superscalar.backend.BackendBundles.ExuOutBundle
import superscalar._
import freechips.rocketchip.regmapper.RRTest0Map.re
import superscalar.lsu.dcache.NonBlockingDCacheParams



class LSU(implicit p: Parameters) extends SSModule {
  private val backendParams = BackendParams()
  private val dcacheParams = NonBlockingDCacheParams(nLoadPipes = backendParams.numLoadPipe)
  require(backendParams.numLsuExu == 1, "Atomic routing currently assumes a single LSU execute pipe")
  
  val io = IO(new LSUIO)
  val debug = IO(Output(new LoadUnitDebugSignals))
  val storeDebug = IO(Output(new StorePathDebugSignals))
  
  val loadQueue = Module(new LoadQueue(backendParams.loadQueueSize))
  
  val storeQueue = Module(new StoreQueue(backendParams.storeQueueSize))
  
  // SBuffer
  val sbuffer = Module(new SBuffer(backendParams.sbufferSize, 64))

  val dcache = Module(new superscalar.lsu.dcache.NonBlockingDCache(dcacheParams))
  val uncache = Module(new Uncache(1))

  // 将 MissQueue 状态一路暴露到 LSU 顶层
  io.fromMissQueue <> dcache.io.fromMissQueue

  sbuffer.io.forward <> DontCare

  // TODO :先不管这个
  // 先认为是一直能够接收结果的
  // io.memReq.ready is driven per-port below based on routing (Load / Store AGEN / Store DGEN)
  
  // LoadUnit
  val loadUnits = Seq.fill(backendParams.numLoadPipe)(Module(new LoadUnit(dcacheParams)))
  debug := loadUnits.head.io.debug

  // TODO : 先不管这个
  loadUnits.foreach(_.io.lq <> DontCare)

  
  // StoreUnit
  val storeUnits = Seq.fill(backendParams.numStorePipe)(Module(new StoreUnit))
  storeDebug.unit.zip(storeUnits).foreach { case (debugUnit, storeUnit) =>
    debugUnit := storeUnit.io.debug
  }
  storeDebug.queue := storeQueue.io.debug
  storeDebug.sbuffer := sbuffer.io.debug
  val atomicsUnit = Module(new AtomicsUnit(dcacheParams))

  atomicsUnit.io.memReq.bits := io.memReq(0).bits
  atomicsUnit.io.memReq.valid := io.memReq(0).valid && io.memReq(0).bits.uop.isAtomic
  atomicsUnit.io.redirect := io.redirect
  atomicsUnit.io.tlbWakeup := io.tlbWakeup
  atomicsUnit.io.mshrReady := io.fromMissQueue.mshr_ready
  atomicsUnit.io.storeDrainEmpty := io.storeDrainEmpty
  dcache.io.lrscHold := atomicsUnit.io.lrscHold
  dcache.io.redirect := io.redirect

  dcache.io.flush := io.redirect.valid && !atomicsUnit.io.atomicInFlight
  
  // agu 发起请求
  for (i <- 0 until backendParams.numLsuExu) {
    val memReq = io.memReq(i)
    val loadUnit = loadUnits(i)
    val storeUnit = storeUnits(i)

    val isLoad  = memReq.bits.uop.uses_ldq
    val isStore = memReq.bits.uop.uses_stq
    val isAtomic = memReq.bits.uop.isAtomic
    val isAgen  = memReq.bits.uop.iw_issued_partial_agen
    val isDgen  = memReq.bits.uop.iw_issued_partial_dgen
    val normalMemAllowed = !atomicsUnit.io.atomicBusy

    // Route loads
    loadUnit.io.memReq.bits := memReq.bits
    loadUnit.io.memReq.valid := memReq.valid && isLoad && normalMemAllowed

    // Route store AGEN into StoreUnit
    storeUnit.io.memReq.bits := memReq.bits
    storeUnit.io.memReq.valid := memReq.valid && isStore && isAgen && normalMemAllowed

    // Route store DGEN directly into StoreQueue.update_data
    storeQueue.io.update_data(i).valid := memReq.valid && isStore && isDgen && normalMemAllowed
    storeQueue.io.update_data(i).bits.sqIdx := memReq.bits.uop.stq_ptr.value
    storeQueue.io.update_data(i).bits.data := memReq.bits.data

    // Backpressure / ready: accept when the selected sink is ready
    val sinkReady = Mux(isAtomic, atomicsUnit.io.memReq.ready,
                    Mux(!normalMemAllowed, false.B,
                    Mux(isLoad, loadUnit.io.memReq.ready,
                    Mux(isStore && isAgen, storeUnit.io.memReq.ready,
                      Mux(isStore && isDgen, storeQueue.io.update_data(i).ready,
                        true.B)))))
    memReq.ready := sinkReady

  }
  
  // 聚合LoadUnit和StoreUnit的writeBack
  for (i <- 0 until backendParams.numLsuExu) {
    val atomicWb = atomicsUnit.io.writeBack
    val loadWb = loadUnits(i).io.writeBack
    val loadUncacheWb = loadQueue.io.uncacheWriteBack(i)
    val storeWb = storeUnits(i).io.writeBack
    
    // 优先级：Atomics > LoadUnit(cacheable) > LoadQueueUncache > StoreUnit
    io.writeBack(i).bits := Mux(
      atomicWb.valid,
      atomicWb.bits,
      Mux(loadWb.valid, loadWb.bits, Mux(loadUncacheWb.valid, loadUncacheWb.bits, storeWb.bits))
    )
    io.writeBack(i).valid := atomicWb.valid || loadWb.valid || loadUncacheWb.valid || storeWb.valid

    atomicWb.ready := true.B
    loadWb.ready := !atomicWb.valid
    loadUncacheWb.ready := !atomicWb.valid && !loadWb.valid
    storeWb.ready := !atomicWb.valid && !loadWb.valid && !loadUncacheWb.valid

  }

  dontTouch(io.writeBack)

  // 根据uop.uses_ldq和uses_stq路由commit到LoadQueue或StoreQueue
  for (i <- 0 until ssParams.commitWidth) {
    val commitReq = io.commit(i)
    
    // 路由到LoadQueue
    loadQueue.io.commit(i).valid := commitReq.valid && commitReq.uses_ldq
    loadQueue.io.commit(i).bits.lqIdx := commitReq.lqIdx
    
    // 路由到StoreQueue
    storeQueue.io.commit(i).valid := commitReq.valid && commitReq.uses_stq
    storeQueue.io.commit(i).bits.sqIdx := commitReq.sqIdx

  }
  
    // 路由到LoadQueue
  loadQueue.io.allocate.zip(io.allocate).foreach { case (ldq, dis) =>
    ldq.valid := dis.valid && dis.bits.uses_ldq
    ldq.bits := dis.bits
  }

  storeQueue.io.allocate.zip(io.allocate).foreach { case (stq, dis) =>
    stq.valid := dis.valid && dis.bits.uses_stq
    stq.bits := dis.bits
  }


  io.todispatch.ldq_num := loadQueue.io.allocateResp.ldq_num
  io.todispatch.stq_num := storeQueue.io.allocateResp.stq_num

  io.todispatch.ldq_idx := loadQueue.io.allocateResp.ldq_idx
  io.todispatch.stq_idx := storeQueue.io.allocateResp.stq_idx
  io.storeDrainEmpty := storeQueue.io.empty && sbuffer.io.empty && !uncache.io.storeBusy

  
  // ========== LoadQueue 连接 ==========
  
  // LoadQueue更新接口（来自LoadUnit）
  for (i <- 0 until backendParams.numLsuExu) {
    loadQueue.io.update(i) <> loadUnits(i).io.lq.update
  }
  
  // LoadQueue RAW检查接口（来自StoreUnit）
  for (i <- 0 until backendParams.numLsuExu) {
    loadQueue.io.raw_check(i) <> storeUnits(i).io.lq_raw
  }
  for ((loadUnit, i) <- loadUnits.zipWithIndex) {
    loadUnit.io.storeConflict := VecInit(storeUnits.map(_.io.loadConflict))
    loadQueue.io.rawInFlight(i) := loadUnit.io.rawInFlight
  }
  
  // LoadQueue重发接口
  // 简化：只连接第一个LoadUnit的replay接口
  loadUnits(0).io.replay <> loadQueue.io.replay
  for (i <- 1 until backendParams.numLsuExu) {
    loadUnits(i).io.replay.ready := false.B
  }
  
  // LoadQueue flush信号
  // loadQueue.io.flush := io.flush
  // loadQueue.io.flush_robIdx := io.flush_robIdx

  // LoadQueue 使用 MissQueue 的 MSHR ready 信息来控制 replay
  loadQueue.io.mshr_ready := io.fromMissQueue.mshr_ready
  loadQueue.io.tlbWakeup := io.tlbWakeup
  loadQueue.io.robHead := io.robHead
  
  // ========== StoreQueue 连接 ==========
  
  // StoreQueue地址更新接口（来自StoreUnit）
  for (i <- 0 until backendParams.numLsuExu) {
    storeQueue.io.update_addr(i) <> storeUnits(i).io.sq.update_addr
  }

  storeUnits.head.io.replay <> storeQueue.io.replay
  for (i <- 1 until backendParams.numStorePipe) {
    storeUnits(i).io.replay.ready := false.B
  }
  storeQueue.io.tlbWakeup := io.tlbWakeup

  // StoreQueue到SBuffer的连接
  sbuffer.io.enq <> storeQueue.io.sbuffer
  uncache.io.storeReq <> storeQueue.io.uncache

  storeQueue.io.redirect := io.redirect
  loadQueue.io.redirect := io.redirect
  

  
  // ========== SBuffer 连接 ==========
  
  // SBuffer到DCache的连接
  dcache.io.store <> sbuffer.io.dcache
  sbuffer.io.dcacheResp := dcache.io.storeResp

  // SBuffer flush信号
  // sbuffer.io.flush := io.redirect.valid
  sbuffer.io.flush := io.flushSb || atomicsUnit.io.flushSbReq
  io.sbEmpty := sbuffer.io.empty
  
  // ========== LoadUnit 连接 ==========

  storeQueue.io.toLoadQueue <> loadQueue.io.fromStoreQueue

  
  for (i <- 0 until backendParams.numLsuExu) {
    val loadUnit = loadUnits(i)
    
    // TLB接口
    io.tlb(i) <> loadUnit.io.tlb
    
    // DCache接口
    dcache.io.load(i) <> loadUnit.io.dcache
    loadQueue.io.uncacheReq(i) <> loadUnit.io.uncache
    
    // Store前递接口：每个 LoadPipe 同时查询 StoreQueue 和 SBuffer（无仲裁）
    // 优先级：StoreQueue > SBuffer
    //
    // 广播同一个 req 给 SQ/SB 两侧
    storeQueue.io.forward(i).lookupStart := loadUnit.io.storeForward.lookupStart
    storeQueue.io.forward(i).probeValid := loadUnit.io.storeForward.probeValid
    sbuffer.io.forward(i).lookupStart := loadUnit.io.storeForward.lookupStart
    sbuffer.io.forward(i).probeValid := loadUnit.io.storeForward.probeValid
    storeQueue.io.forward(i).req.valid := loadUnit.io.storeForward.req.valid
    storeQueue.io.forward(i).req.bits  := loadUnit.io.storeForward.req.bits
    sbuffer.io.forward(i).req.valid := loadUnit.io.storeForward.req.valid
    sbuffer.io.forward(i).req.bits  := loadUnit.io.storeForward.req.bits
    // ready 汇总
    loadUnit.io.storeForward.req.ready := storeQueue.io.forward(i).req.ready && sbuffer.io.forward(i).req.ready

    // The DCache S1 attribution already tells us that the LoadUnit is held
    // by the joined store-forward ready.  Split that hold at the two
    // responders before looking inside SBuffer; this also guards against a
    // future StoreQueue backpressure change being silently misattributed.
    val forwardBlocked = loadUnit.io.dcache.toDcache.s1_block_store_forward
    val sqForwardBlocked = forwardBlocked && !storeQueue.io.forward(i).req.ready
    val sbForwardBlocked = forwardBlocked && !sbuffer.io.forward(i).req.ready
    val bothForwardBlocked = sqForwardBlocked && sbForwardBlocked
    val forwardHeadBlocked = loadUnit.io.dcache.toDcache.s1_block_store_forward_head
    superscalar.perf.PerformanceAnalysis.observe("lsu_forward", Seq(
      "store_forward_blocked" -> forwardBlocked.asUInt,
      "store_queue_blocked" -> sqForwardBlocked.asUInt,
      "sbuffer_blocked" -> sbForwardBlocked.asUInt,
      "both_blocked" -> bothForwardBlocked.asUInt,
      "store_forward_head" -> forwardHeadBlocked.asUInt
    ))

    val sq_valid = storeQueue.io.forward(i).resp.valid
    val sb_valid = sbuffer.io.forward(i).resp.valid
    val sq_hit   = storeQueue.io.forward(i).resp.bits.hit
    val sb_hit   = sbuffer.io.forward(i).resp.bits.hit

    val sq_data = storeQueue.io.forward(i).resp.bits.data
    val sb_data = sbuffer.io.forward(i).resp.bits.data
    // Invalid response payloads may retain a previous request's mask.
    // Once qualified here, each byte mask directly controls its data mux.
    val sq_mask = Mux(sq_valid, storeQueue.io.forward(i).resp.bits.mask, 0.U(8.W))
    val sb_mask = Mux(sb_valid, sbuffer.io.forward(i).resp.bits.mask, 0.U(8.W))
    val sq_data_ready = storeQueue.io.forward(i).resp.bits.data_ready
    val sb_data_ready = sbuffer.io.forward(i).resp.bits.data_ready

    val merged_hit = (sq_valid && sq_hit) || (sb_valid && sb_hit)
    val merged_mask = sq_mask | sb_mask
    val merged_data_ready = sq_data_ready 

    
    // 合并数据：优先 StoreQueue（更年轻），如果 StoreQueue 的 mask 为 0，则用 SBuffer 的数据
    // 注意：由于 mask 已经限制了范围，合并时只会在 load size 范围内有数据
    val merged_data = VecInit(Seq.fill(8)(0.U(8.W)))
    for (j <- 0 until (ssParams.xlen / 8)) {
      when (sq_mask(j)) {
        // StoreQueue 有该字节，优先使用（StoreQueue 中的 store 更年轻）
        merged_data(j) := sq_data(8*(j+1)-1, 8*j)
      } .elsewhen (sb_mask(j)) {
        // SBuffer 有该字节（StoreQueue 没有该字节）
        merged_data(j) := sb_data(8*(j+1)-1, 8*j)
      }
    }

    // resp.ready：只让被选中的一侧消耗 ready
    storeQueue.io.forward(i).resp.ready := loadUnit.io.storeForward.resp.ready 
    sbuffer.io.forward(i).resp.ready := loadUnit.io.storeForward.resp.ready 

    loadUnit.io.storeForward.resp.valid := sq_valid || sb_valid // 需要一起有效
    loadUnit.io.storeForward.resp.bits.hit := merged_hit
    loadUnit.io.storeForward.resp.bits.data_ready := merged_data_ready
    loadUnit.io.storeForward.resp.bits.data := merged_data.asTypeOf(loadUnit.io.storeForward.resp.bits.data)
    loadUnit.io.storeForward.resp.bits.mask := merged_mask
    loadUnit.io.storeForward.resp.bits.stq_idx := storeQueue.io.forward(i).resp.bits.stq_idx
    
    // 控制信号
    loadUnit.io.redirect := io.redirect
    loadUnit.io.robHead := io.robHead
  }

  dcache.io.atomicReq <> atomicsUnit.io.dcache.req
  atomicsUnit.io.dcache.resp := dcache.io.atomicResp

  io.maintenance.done := true.B

  loadQueue.io.uncache.req <> uncache.io.loadReq(0)
  loadQueue.io.uncache.resp <> uncache.io.loadResp(0)

  dcache.io.mem <> io.dmem
  uncache.io.mem <> io.uncacheMem

  dontTouch(dcache.io.mem)
  dontTouch(io.dmem)
  
  // ========== StoreUnit 连接 ==========
  
  // 聚合所有StoreUnit的重定向请求
  val redirectReqs = Wire(Vec(backendParams.numLsuExu, Valid(new RedirectBundle)))
  
  for (i <- 0 until backendParams.numLsuExu) {
    val storeUnit = storeUnits(i)
    
    // TLB接口
    io.tlb(backendParams.numLsuExu + i) <> storeUnit.io.tlb
    
    // 收集重定向请求
    redirectReqs(i) := storeUnit.io.sq.redirect
    
    // 控制信号
    storeUnit.io.redirect := io.redirect
  }

  io.tlb(backendParams.numLsuExu * 2) <> atomicsUnit.io.tlb
  
  // ========== 重定向信号仲裁 ==========

  io.lsu_redirect <> redirectReqs  

  
  // ========== 调试输出 ==========
  val anyCommit = io.commit.map(_.valid).reduce(_ || _)
  val hasPendingLSU = !io.storeDrainEmpty || io.sbEmpty === false.B || io.fromMissQueue.refill_valid ||
    loadQueue.io.replay.valid || storeQueue.io.replay.valid

  val stallSnapshotThreshold = 900.U(16.W)
  val stallCounter = RegInit(0.U(16.W))
  val stallSnapshotPrinted = RegInit(false.B)

  when (anyCommit || !hasPendingLSU) {
    stallCounter := 0.U
    stallSnapshotPrinted := false.B
  } .otherwise {
    when (stallCounter =/= stallSnapshotThreshold) {
      stallCounter := stallCounter + 1.U
    }
  }

  val stallSnapshotFire = !anyCommit && hasPendingLSU &&
    !stallSnapshotPrinted && (stallCounter === (stallSnapshotThreshold - 1.U))

  loadQueue.io.debugSnapshot := stallSnapshotFire
  storeQueue.io.debugSnapshot := stallSnapshotFire
  sbuffer.io.debugSnapshot := stallSnapshotFire
  dcache.io.debugSnapshot := stallSnapshotFire

  when (stallSnapshotFire) {
    stallSnapshotPrinted := true.B
    printf(p"\n[LSU Stall Snapshot] no commit for ${stallSnapshotThreshold} cycles\n")
    printf(
      p"  pending storeDrainEmpty=${io.storeDrainEmpty} sbEmpty=${io.sbEmpty} " +
      p"missRefill=${io.fromMissQueue.refill_valid} lqReplay=${loadQueue.io.replay.valid} sqReplay=${storeQueue.io.replay.valid}\n"
    )
  }
  
  // when (io.lsu_redirect.valid) {
  //   // printf(p"[LSURefactored] Redirect: robIdx=${io.lsu_redirect.bits.robIdx}\n")
  // }
  
  // 统计分配情况
  val numLdqAlloc = PopCount(io.allocate.map(a => a.valid && a.bits.uses_ldq))
  val numStqAlloc = PopCount(io.allocate.map(a => a.valid && a.bits.uses_stq))
  
  when (numLdqAlloc > 0.U) {
    // printf(p"[LSURefactored] Allocated ${numLdqAlloc} LDQ entries\n")
  }
  
  when (numStqAlloc > 0.U) {
    // printf(p"[LSURefactored] Allocated ${numStqAlloc} STQ entries\n")
  }
  
  // ========== 性能计数器 ==========
  
  val perfLoadCount = RegInit(0.U(32.W))
  val perfStoreCount = RegInit(0.U(32.W))
  val perfRawViolationCount = RegInit(0.U(32.W))
  
  // 统计Load数量
  val loadReqs = io.memReq.map(r => r.fire && r.bits.uop.uses_ldq)
  when (loadReqs.reduce(_ || _)) {
    perfLoadCount := perfLoadCount + PopCount(loadReqs)
  }
  
  // 统计Store数量
  val storeReqs = io.memReq.map(r => r.fire && r.bits.uop.uses_stq)
  when (storeReqs.reduce(_ || _)) {
    perfStoreCount := perfStoreCount + PopCount(storeReqs)
  }
  
  // 统计RAW违例次数
  when (io.redirect.valid) {
    perfRawViolationCount := perfRawViolationCount + 1.U
  }
  
  // 周期性输出性能统计
  val perfCycleCounter = RegInit(0.U(32.W))
  perfCycleCounter := perfCycleCounter + 1.U
  
  // when (perfCycleCounter === 10000.U) {
  //   printf(p"[LSURefactored Performance] Loads: ${perfLoadCount}, Stores: ${perfStoreCount}, " +
  //          p"RAW Violations: ${perfRawViolationCount}\n")
  //   perfCycleCounter := 0.U
  // }

}

object LSU {
  def apply()(implicit p: Parameters): LSU = {
    Module(new LSU)
  }
}
