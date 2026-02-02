package superscalar.lsu

import chisel3._
import chisel3.util._
import org.chipsalliance.cde.config.Parameters
import superscalar.common._
import superscalar.backend.BackendParams
import superscalar.backend.exu.{MemoryRequest, WriteBackReq}



class LSU(implicit p: Parameters) extends SSModule {
  private val backendParams = BackendParams()
  
  val io = IO(new LSUIO)
  
  
  val loadQueue = Module(new LoadQueue(backendParams.loadQueueSize))
  
  val storeQueue = Module(new StoreQueue(backendParams.storeQueueSize))
  
  // SBuffer
  val sbuffer = Module(new SBuffer(backendParams.sbufferSize, 64))

  val dcache = Module(new superscalar.lsu.dcache.NonBlockingDCache())

  dcache.io.flush <> io.flush
  // 将 MissQueue 状态一路暴露到 LSU 顶层
  io.fromMissQueue <> dcache.io.fromMissQueue

  // TODO : 先不管这个
  sbuffer.io.forward <> DontCare

  // TODO :先不管这个
  // 先认为是一直能够接收结果的
  io.memReq.map(_.ready).foreach(_ := true.B)
  
  // LoadUnit
  val loadUnits = Seq.fill(backendParams.numLoadPipe)(Module(new LoadUnit()))

  // TODO : 先不管这个
  loadUnits.foreach(_.io.lq <> DontCare)

  
  // StoreUnit
  val storeUnits = Seq.fill(backendParams.numStorePipe)(Module(new StoreUnit))
  
  // agu 发起请求
  for (i <- 0 until backendParams.numLsuExu) {
    val memReq = io.memReq(i)
    val loadUnit = loadUnits(i)
    val storeUnit = storeUnits(i)

    loadUnit.io.memReq.bits := memReq.bits
    loadUnit.io.memReq.valid := memReq.valid && memReq.bits.uop.uses_ldq

    storeUnit.io.memReq.bits := memReq.bits
    storeUnit.io.memReq.valid := memReq.valid && memReq.bits.uop.uses_stq
      
  }
  
  
  // 聚合LoadUnit和StoreUnit的writeBack
  for (i <- 0 until backendParams.numLsuExu) {
    val loadWb = loadUnits(i).io.writeBack
    val storeWb = storeUnits(i).io.writeBack
    
    // 优先级：LoadUnit > StoreUnit（通常load有数据需要写回）
    io.writeBack(i).bits := loadWb.bits
    io.writeBack(i).valid := loadWb.valid || storeWb.valid

    loadWb.ready := io.writeBack(i).ready
    storeWb.ready := io.writeBack(i).ready && !loadWb.valid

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

  
  // ========== LoadQueue 连接 ==========
  
  // LoadQueue更新接口（来自LoadUnit）
  for (i <- 0 until backendParams.numLsuExu) {
    loadQueue.io.update(i) <> loadUnits(i).io.lq.update
  }
  
  // LoadQueue RAW检查接口（来自StoreUnit）
  for (i <- 0 until backendParams.numLsuExu) {
    loadQueue.io.raw_check(i) <> storeUnits(i).io.lq_raw
  }
  
  // LoadQueue重发接口
  // 简化：只连接第一个LoadUnit的replay接口
  loadUnits(0).io.replay <> loadQueue.io.replay
  for (i <- 1 until backendParams.numLsuExu) {
    loadUnits(i).io.replay.ready := false.B
  }
  
  // LoadQueue flush信号
  loadQueue.io.flush := io.flush
  // LoadQueue 使用 MissQueue 的 MSHR ready 信息来控制 replay
  loadQueue.io.mshr_ready := io.fromMissQueue.mshr_ready
  
  // ========== StoreQueue 连接 ==========
  
  // StoreQueue地址更新接口（来自StoreUnit）
  for (i <- 0 until backendParams.numLsuExu) {
    storeQueue.io.update_addr(i) <> storeUnits(i).io.sq.update_addr
  }
  
  // StoreQueue数据更新接口
  // 注意：这里简化处理，实际可能需要从DataPath获取
  for (i <- 0 until backendParams.numLsuExu) {
    storeQueue.io.update_data(i).valid := false.B
    storeQueue.io.update_data(i).bits := DontCare
  }
  
  // StoreQueue到SBuffer的连接
  sbuffer.io.enq <> storeQueue.io.sbuffer
  
  // StoreQueue flush信号
  storeQueue.io.flush := io.flush
  
  // ========== SBuffer 连接 ==========
  
  // SBuffer到DCache的连接
  dcache.io.store <> sbuffer.io.dcache


  
  // SBuffer flush信号
  sbuffer.io.flush := io.flush
  
  // ========== LoadUnit 连接 ==========
  
  for (i <- 0 until backendParams.numLsuExu) {
    val loadUnit = loadUnits(i)
    
    // TLB接口
    io.tlb(i) <> loadUnit.io.tlb
    
    // DCache接口
    dcache.io.load(i) <> loadUnit.io.dcache
    
    // Store前递接口
    loadUnit.io.storeForward <> storeQueue.io.forward(i)
    
    // 控制信号
    loadUnit.io.flush := io.flush
    loadUnit.io.redirect := io.redirect.valid
  }

  dcache.io.mem <> io.dmem

  dontTouch(dcache.io.mem)
  dontTouch(io.dmem)
  
  // ========== StoreUnit 连接 ==========
  
  // 聚合所有StoreUnit的重定向请求
  val redirectReqs = Wire(Vec(backendParams.numLsuExu, Valid(new RedirectReq)))
  
  for (i <- 0 until backendParams.numLsuExu) {
    val storeUnit = storeUnits(i)
    
    // TLB接口
    io.tlb(backendParams.numLsuExu + i) <> storeUnit.io.tlb
    
    // 收集重定向请求
    redirectReqs(i) := storeUnit.io.sq.redirect
    
    // 控制信号
    storeUnit.io.flush := io.flush
    storeUnit.io.redirect := io.redirect.valid
  }
  
  // ========== 重定向信号仲裁 ==========
  val hasRedirect = redirectReqs.map(_.valid).reduce(_ || _)
  val redirectIdx = PriorityEncoder(redirectReqs.map(_.valid))
  
  io.redirect.valid := hasRedirect
  io.redirect.bits := Mux1H(redirectReqs.map(_.valid), redirectReqs.map(_.bits))
  
  // ========== 调试输出 ==========
  
  when (io.redirect.valid) {
    printf(p"[LSURefactored] Redirect: robIdx=${io.redirect.bits.robIdx}\n")
  }
  
  when (io.flush) {
    printf(p"[LSURefactored] Flush: clearing all uncommitted operations\n")
  }
  
  // 统计分配情况
  val numLdqAlloc = PopCount(io.allocate.map(a => a.valid && a.bits.uses_ldq))
  val numStqAlloc = PopCount(io.allocate.map(a => a.valid && a.bits.uses_stq))
  
  when (numLdqAlloc > 0.U) {
    printf(p"[LSURefactored] Allocated ${numLdqAlloc} LDQ entries\n")
  }
  
  when (numStqAlloc > 0.U) {
    printf(p"[LSURefactored] Allocated ${numStqAlloc} STQ entries\n")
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
  
  when (perfCycleCounter === 10000.U) {
    printf(p"[LSURefactored Performance] Loads: ${perfLoadCount}, Stores: ${perfStoreCount}, " +
           p"RAW Violations: ${perfRawViolationCount}\n")
    perfCycleCounter := 0.U
  }
}

object LSU {
  def apply()(implicit p: Parameters): LSU = {
    Module(new LSU)
  }
}
