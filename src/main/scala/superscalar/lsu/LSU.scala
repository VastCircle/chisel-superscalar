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
  val store_debug = IO(Output(new StorePathDebugSignals))

  val load_queue = Module(new LoadQueue(backendParams.loadQueueSize))

  val store_queue = Module(new StoreQueue(backendParams.storeQueueSize))

  // SBuffer
  val sbuffer = Module(new SBuffer(backendParams.sbufferSize, 64))

  val dcache = Module(new superscalar.lsu.dcache.NonBlockingDCache(dcacheParams))
  val uncache = Module(new Uncache(1))

  // 将 MissQueue 状态一路暴露到 LSU 顶层
  io.from_miss_queue <> dcache.io.from_miss_queue

  sbuffer.io.forward <> DontCare

  // TODO :先不管这个
  // 先认为是一直能够接收结果的
  // io.memReq.ready is driven per-port below based on routing (Load / Store AGEN / Store DGEN)

  // LoadUnit
  val load_units = Seq.fill(backendParams.numLoadPipe)(Module(new LoadUnit(dcacheParams)))
  debug := load_units.head.io.debug

  // TODO : 先不管这个
  load_units.foreach(_.io.lq <> DontCare)


  // StoreUnit
  val store_units = Seq.fill(backendParams.numStorePipe)(Module(new StoreUnit))
  store_debug.unit.zip(store_units).foreach { case (debug_unit, store_unit) =>
    debug_unit := store_unit.io.debug
  }
  store_debug.queue := store_queue.io.debug
  store_debug.sbuffer := sbuffer.io.debug
  val atomics_unit = Module(new AtomicsUnit(dcacheParams))

  atomics_unit.io.mem_req.bits := io.mem_req(0).bits
  atomics_unit.io.mem_req.valid := io.mem_req(0).valid && io.mem_req(0).bits.uop.is_atomic
  atomics_unit.io.redirect := io.redirect
  atomics_unit.io.tlb_wakeup := io.tlb_wakeup
  atomics_unit.io.mshr_ready := io.from_miss_queue.mshr_ready
  atomics_unit.io.store_drain_empty := io.store_drain_empty
  dcache.io.lrsc_hold := atomics_unit.io.lrsc_hold
  dcache.io.redirect := io.redirect

  dcache.io.flush := io.redirect.valid && !atomics_unit.io.atomic_in_flight

  // agu 发起请求
  for (i <- 0 until backendParams.numLsuExu) {
    val mem_req = io.mem_req(i)
    val load_unit = load_units(i)
    val store_unit = store_units(i)

    val is_load  = mem_req.bits.uop.uses_ldq
    val is_store = mem_req.bits.uop.uses_stq
    val is_atomic = mem_req.bits.uop.is_atomic
    val is_agen  = mem_req.bits.uop.iw_issued_partial_agen
    val is_dgen  = mem_req.bits.uop.iw_issued_partial_dgen
    val normal_mem_allowed = !atomics_unit.io.atomic_busy

    // Route loads
    load_unit.io.mem_req.bits := mem_req.bits
    load_unit.io.mem_req.valid := mem_req.valid && is_load && normal_mem_allowed

    // Route store AGEN into StoreUnit
    store_unit.io.mem_req.bits := mem_req.bits
    store_unit.io.mem_req.valid := mem_req.valid && is_store && is_agen && normal_mem_allowed

    // Route store DGEN directly into StoreQueue.update_data
    store_queue.io.update_data(i).valid := mem_req.valid && is_store && is_dgen && normal_mem_allowed
    store_queue.io.update_data(i).bits.stq_idx := mem_req.bits.uop.stq_ptr.value
    store_queue.io.update_data(i).bits.data := mem_req.bits.data

    // Backpressure / ready: accept when the selected sink is ready
    val sink_ready = Mux(is_atomic, atomics_unit.io.mem_req.ready,
                    Mux(!normal_mem_allowed, false.B,
                    Mux(is_load, load_unit.io.mem_req.ready,
                    Mux(is_store && is_agen, store_unit.io.mem_req.ready,
                      Mux(is_store && is_dgen, store_queue.io.update_data(i).ready,
                        true.B)))))
    mem_req.ready := sink_ready

  }

  // 聚合LoadUnit和StoreUnit的writeBack
  for (i <- 0 until backendParams.numLsuExu) {
    val atomic_wb = atomics_unit.io.write_back
    val load_wb = load_units(i).io.write_back
    val load_uncache_wb = load_queue.io.uncache_write_back(i)
    val store_wb = store_units(i).io.write_back

    // 优先级：Atomics > LoadUnit(cacheable) > LoadQueueUncache > StoreUnit
    io.write_back(i).bits := Mux(
      atomic_wb.valid,
      atomic_wb.bits,
      Mux(load_wb.valid, load_wb.bits, Mux(load_uncache_wb.valid, load_uncache_wb.bits, store_wb.bits))
    )
    io.write_back(i).valid := atomic_wb.valid || load_wb.valid || load_uncache_wb.valid || store_wb.valid

    atomic_wb.ready := true.B
    load_wb.ready := !atomic_wb.valid
    load_uncache_wb.ready := !atomic_wb.valid && !load_wb.valid
    store_wb.ready := !atomic_wb.valid && !load_wb.valid && !load_uncache_wb.valid

  }

  dontTouch(io.write_back)

  // 根据uop.uses_ldq和uses_stq路由commit到LoadQueue或StoreQueue
  for (i <- 0 until ssParams.commitWidth) {
    val commit_req = io.commit(i)

    // 路由到LoadQueue
    load_queue.io.commit(i).valid := commit_req.valid && commit_req.uses_ldq
    load_queue.io.commit(i).bits.lq_idx := commit_req.lq_idx

    // 路由到StoreQueue
    store_queue.io.commit(i).valid := commit_req.valid && commit_req.uses_stq
    store_queue.io.commit(i).bits.stq_idx := commit_req.stq_idx

  }

    // 路由到LoadQueue
  load_queue.io.allocate.zip(io.allocate).foreach { case (ldq, dis) =>
    ldq.valid := dis.valid && dis.bits.uses_ldq
    ldq.bits := dis.bits
  }

  store_queue.io.allocate.zip(io.allocate).foreach { case (stq, dis) =>
    stq.valid := dis.valid && dis.bits.uses_stq
    stq.bits := dis.bits
  }


  io.todispatch.ldq_num := load_queue.io.allocate_resp.ldq_num
  io.todispatch.stq_num := store_queue.io.allocate_resp.stq_num

  io.todispatch.ldq_ptr := load_queue.io.allocate_resp.ldq_ptr
  io.todispatch.stq_ptr := store_queue.io.allocate_resp.stq_ptr
  io.store_drain_empty := store_queue.io.empty && sbuffer.io.empty && !uncache.io.store_busy


  // ========== LoadQueue 连接 ==========

  // LoadQueue更新接口（来自LoadUnit）
  for (i <- 0 until backendParams.numLsuExu) {
    load_queue.io.update(i) <> load_units(i).io.lq.update
  }

  // LoadQueue RAW检查接口（来自StoreUnit）
  for (i <- 0 until backendParams.numLsuExu) {
    load_queue.io.raw_check(i) <> store_units(i).io.lq_raw
  }
  for ((load_unit, i) <- load_units.zipWithIndex) {
    load_unit.io.store_conflict := VecInit(store_units.map(_.io.load_conflict))
    load_queue.io.raw_in_flight(i) := load_unit.io.raw_in_flight
  }

  // LoadQueue重发接口
  // 简化：只连接第一个LoadUnit的replay接口
  load_units(0).io.replay <> load_queue.io.replay
  for (i <- 1 until backendParams.numLsuExu) {
    load_units(i).io.replay.ready := false.B
  }

  // LoadQueue flush信号
  // loadQueue.io.flush := io.flush
  // loadQueue.io.flush_robIdx := io.flush_robIdx

  // LoadQueue 使用 MissQueue 的 MSHR ready 信息来控制 replay
  load_queue.io.mshr_ready := io.from_miss_queue.mshr_ready
  load_queue.io.tlb_wakeup := io.tlb_wakeup
  load_queue.io.rob_head := io.rob_head

  // ========== StoreQueue 连接 ==========

  // StoreQueue地址更新接口（来自StoreUnit）
  for (i <- 0 until backendParams.numLsuExu) {
    store_queue.io.update_addr(i) <> store_units(i).io.sq.update_addr
  }

  store_units.head.io.replay <> store_queue.io.replay
  for (i <- 1 until backendParams.numStorePipe) {
    store_units(i).io.replay.ready := false.B
  }
  store_queue.io.tlb_wakeup := io.tlb_wakeup

  // StoreQueue到SBuffer的连接
  sbuffer.io.enq <> store_queue.io.sbuffer
  uncache.io.store_req <> store_queue.io.uncache

  store_queue.io.redirect := io.redirect
  load_queue.io.redirect := io.redirect



  // ========== SBuffer 连接 ==========

  // SBuffer到DCache的连接
  dcache.io.store <> sbuffer.io.dcache
  sbuffer.io.dcache_resp := dcache.io.store_resp

  // SBuffer flush信号
  // sbuffer.io.flush := io.redirect.valid
  sbuffer.io.flush := io.flush_sb || atomics_unit.io.flush_sb_req
  io.sb_empty := sbuffer.io.empty

  // ========== LoadUnit 连接 ==========

  store_queue.io.to_load_queue <> load_queue.io.from_store_queue


  for (i <- 0 until backendParams.numLsuExu) {
    val load_unit = load_units(i)

    // TLB接口
    io.tlb(i) <> load_unit.io.tlb

    // DCache接口
    dcache.io.load(i) <> load_unit.io.dcache
    load_queue.io.uncache_reqs(i) <> load_unit.io.uncache

    // Store前递接口：每个 LoadPipe 同时查询 StoreQueue 和 SBuffer（无仲裁）
    // 优先级：StoreQueue > SBuffer
    //
    // 广播同一个 req 给 SQ/SB 两侧
    store_queue.io.forward(i).lookup_start := load_unit.io.store_forward.lookup_start
    store_queue.io.forward(i).probe_valid := load_unit.io.store_forward.probe_valid
    sbuffer.io.forward(i).lookup_start := load_unit.io.store_forward.lookup_start
    sbuffer.io.forward(i).probe_valid := load_unit.io.store_forward.probe_valid
    store_queue.io.forward(i).req.valid := load_unit.io.store_forward.req.valid
    store_queue.io.forward(i).req.bits  := load_unit.io.store_forward.req.bits
    sbuffer.io.forward(i).req.valid := load_unit.io.store_forward.req.valid
    sbuffer.io.forward(i).req.bits  := load_unit.io.store_forward.req.bits
    // ready 汇总
    load_unit.io.store_forward.req.ready := store_queue.io.forward(i).req.ready && sbuffer.io.forward(i).req.ready

    // The DCache S1 attribution already tells us that the LoadUnit is held
    // by the joined store-forward ready.  Split that hold at the two
    // responders before looking inside SBuffer; this also guards against a
    // future StoreQueue backpressure change being silently misattributed.
    val forward_blocked = load_unit.io.dcache.to_dcache.s1_block_store_forward
    val sq_forward_blocked = forward_blocked && !store_queue.io.forward(i).req.ready
    val sb_forward_blocked = forward_blocked && !sbuffer.io.forward(i).req.ready
    val both_forward_blocked = sq_forward_blocked && sb_forward_blocked
    val forward_head_blocked = load_unit.io.dcache.to_dcache.s1_block_store_forward_head
    superscalar.perf.PerformanceAnalysis.observe("lsu_forward", Seq(
      "store_forward_blocked" -> forward_blocked.asUInt,
      "store_queue_blocked" -> sq_forward_blocked.asUInt,
      "sbuffer_blocked" -> sb_forward_blocked.asUInt,
      "both_blocked" -> both_forward_blocked.asUInt,
      "store_forward_head" -> forward_head_blocked.asUInt
    ))

    val sq_valid = store_queue.io.forward(i).resp.valid
    val sb_valid = sbuffer.io.forward(i).resp.valid
    val sq_hit   = store_queue.io.forward(i).resp.bits.hit
    val sb_hit   = sbuffer.io.forward(i).resp.bits.hit

    val sq_data = store_queue.io.forward(i).resp.bits.data
    val sb_data = sbuffer.io.forward(i).resp.bits.data
    // Invalid response payloads may retain a previous request's mask.
    // Once qualified here, each byte mask directly controls its data mux.
    val sq_mask = Mux(sq_valid, store_queue.io.forward(i).resp.bits.mask, 0.U(8.W))
    val sb_mask = Mux(sb_valid, sbuffer.io.forward(i).resp.bits.mask, 0.U(8.W))
    val sq_data_ready = store_queue.io.forward(i).resp.bits.data_ready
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
    store_queue.io.forward(i).resp.ready := load_unit.io.store_forward.resp.ready
    sbuffer.io.forward(i).resp.ready := load_unit.io.store_forward.resp.ready

    load_unit.io.store_forward.resp.valid := sq_valid || sb_valid // 需要一起有效
    load_unit.io.store_forward.resp.bits.hit := merged_hit
    load_unit.io.store_forward.resp.bits.data_ready := merged_data_ready
    load_unit.io.store_forward.resp.bits.data := merged_data.asTypeOf(load_unit.io.store_forward.resp.bits.data)
    load_unit.io.store_forward.resp.bits.mask := merged_mask
    load_unit.io.store_forward.resp.bits.stq_idx := store_queue.io.forward(i).resp.bits.stq_idx

    // 控制信号
    load_unit.io.redirect := io.redirect
    load_unit.io.rob_head := io.rob_head
  }

  dcache.io.atomic_req <> atomics_unit.io.dcache.req
  atomics_unit.io.dcache.resp := dcache.io.atomic_resp

  io.maintenance.done := true.B

  load_queue.io.uncache.req <> uncache.io.load_req(0)
  load_queue.io.uncache.resp <> uncache.io.load_resp(0)

  dcache.io.mem <> io.dmem
  uncache.io.mem <> io.uncache_mem

  dontTouch(dcache.io.mem)
  dontTouch(io.dmem)

  // ========== StoreUnit 连接 ==========

  // 聚合所有StoreUnit的重定向请求
  val redirect_reqs = Wire(Vec(backendParams.numLsuExu, Valid(new RedirectBundle)))

  for (i <- 0 until backendParams.numLsuExu) {
    val store_unit = store_units(i)

    // TLB接口
    io.tlb(backendParams.numLsuExu + i) <> store_unit.io.tlb

    // 收集重定向请求
    redirect_reqs(i) := store_unit.io.sq.redirect

    // 控制信号
    store_unit.io.redirect := io.redirect
  }

  io.tlb(backendParams.numLsuExu * 2) <> atomics_unit.io.tlb

  // ========== 重定向信号仲裁 ==========

  io.lsu_redirect <> redirect_reqs


  // ========== 调试输出 ==========
  val any_commit = io.commit.map(_.valid).reduce(_ || _)
  val has_pending_lsu = !io.store_drain_empty || io.sb_empty === false.B || io.from_miss_queue.refill_valid ||
    load_queue.io.replay.valid || store_queue.io.replay.valid

  val stall_snapshot_threshold = 900.U(16.W)
  val stall_counter = RegInit(0.U(16.W))
  val stall_snapshot_printed = RegInit(false.B)

  when (any_commit || !has_pending_lsu) {
    stall_counter := 0.U
    stall_snapshot_printed := false.B
  } .otherwise {
    when (stall_counter =/= stall_snapshot_threshold) {
      stall_counter := stall_counter + 1.U
    }
  }

  val stall_snapshot_fire = !any_commit && has_pending_lsu &&
    !stall_snapshot_printed && (stall_counter === (stall_snapshot_threshold - 1.U))

  load_queue.io.debug_snapshot := stall_snapshot_fire
  store_queue.io.debug_snapshot := stall_snapshot_fire
  sbuffer.io.debug_snapshot := stall_snapshot_fire
  dcache.io.debug_snapshot := stall_snapshot_fire

  when (stall_snapshot_fire) {
    stall_snapshot_printed := true.B
    printf(p"\n[LSU Stall Snapshot] no commit for ${stall_snapshot_threshold} cycles\n")
    printf(
      p"  pending storeDrainEmpty=${io.store_drain_empty} sbEmpty=${io.sb_empty} " +
      p"missRefill=${io.from_miss_queue.refill_valid} lqReplay=${load_queue.io.replay.valid} sqReplay=${store_queue.io.replay.valid}\n"
    )
  }

  // when (io.lsu_redirect.valid) {
  //   // printf(p"[LSURefactored] Redirect: robIdx=${io.lsu_redirect.bits.robIdx}\n")
  // }

  // 统计分配情况
  val num_ldq_alloc = PopCount(io.allocate.map(a => a.valid && a.bits.uses_ldq))
  val num_stq_alloc = PopCount(io.allocate.map(a => a.valid && a.bits.uses_stq))

  when (num_ldq_alloc > 0.U) {
    // printf(p"[LSURefactored] Allocated ${numLdqAlloc} LDQ entries\n")
  }

  when (num_stq_alloc > 0.U) {
    // printf(p"[LSURefactored] Allocated ${numStqAlloc} STQ entries\n")
  }

  // ========== 性能计数器 ==========

  val perf_load_count = RegInit(0.U(32.W))
  val perf_store_count = RegInit(0.U(32.W))
  val perf_raw_violation_count = RegInit(0.U(32.W))

  // 统计Load数量
  val load_reqs = io.mem_req.map(r => r.fire && r.bits.uop.uses_ldq)
  when (load_reqs.reduce(_ || _)) {
    perf_load_count := perf_load_count + PopCount(load_reqs)
  }

  // 统计Store数量
  val store_reqs = io.mem_req.map(r => r.fire && r.bits.uop.uses_stq)
  when (store_reqs.reduce(_ || _)) {
    perf_store_count := perf_store_count + PopCount(store_reqs)
  }

  // 统计RAW违例次数
  when (io.redirect.valid) {
    perf_raw_violation_count := perf_raw_violation_count + 1.U
  }

  // 周期性输出性能统计
  val perf_cycle_counter = RegInit(0.U(32.W))
  perf_cycle_counter := perf_cycle_counter + 1.U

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
