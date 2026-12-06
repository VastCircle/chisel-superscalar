package superscalar.backend.rob


import chisel3._
import chisel3.util._
import org.chipsalliance.cde.config.Parameters
import superscalar.common._

import superscalar.backend.BackendBundles._

import utility._
import freechips.rocketchip.regmapper.RRTestCombinational.delay
import difftest._




import superscalar.frontend._
import _root_.superscalar.RedirectBundle
import _root_.superscalar.FenceReq
import superscalar.backend.csr.{PrivMode, TrapIO}
import superscalar.lsu.lqPtr
import superscalar.lsu.stqPtr
import freechips.rocketchip.rocket.Instructions.SFENCE_VMA
import freechips.rocketchip.rocket.Instructions.{FENCE, FENCE_I}
import superscalar.mmu.SfenceReq


// TODO: 目前rob 用 reg来实现


class RobEntry(implicit p: Parameters) extends SSBundle {

  val valid = Bool()     // 有效信号

  val executed = Bool()  // 指令执行完成

  val interrupt_safe = Bool()

  val exception = Bool() // 异常信号

  val rfWen = Bool() // 写寄存器信号

  val ldst = UInt(log2Ceil(ssParams.numLregs).W)     // 逻辑寄存器号
  val pdst = UInt(log2Ceil(ssParams.numPregs).W)     // 物理寄存器号
  val old_pdst = UInt(log2Ceil(ssParams.numPregs).W) // 旧的物理寄存器号,指令提交时需要释放

  val pc = UInt(ssParams.vaddrBitsExtended.W) // 先用pc 做存储吧,其它的后面再说

  // Difftest fields
  val instr = UInt(32.W)          // Original instruction opcode
  val isRVC = Bool()              // Is compressed instruction (16-bit)
  val isMMIO = Bool()             // Is MMIO operation (skip difftest comparison)
  val exceptionVec = UInt(32.W)  // Exception vector
  val exceptionPC = UInt(64.W)   // PC for exception
  val trapValue = UInt(ssParams.xlen.W)

  // val lqIdx            = UInt(log2Ceil(ssParams.loadQueueSize).W)   // LoadQueue 索引
  // val sqIdx            = UInt(log2Ceil(ssParams.storeQueueSize).W)  // StoreQueue 索引
  val ldq_ptr = new lqPtr
  val stq_ptr = new stqPtr

  val uses_ldq         = Bool()
  val uses_stq         = Bool()
  // Retained only for passive head-stall attribution. The ROB control
  // continues to use executed; these bits do not affect commit behavior.
  val fu_code           = Vec(FC_SZ, Bool())
  val is_unique = Bool()
  val flush_on_commit = Bool()
  val sfence = Valid(new SfenceReq)


  val ftq_ptr = new FtqPtr  // 通过ftq表项和 offset 就可以直接寻址pc

  val cfi_idx = UInt(log2Ceil(ssParams.fetchWidth).W)  // 控制流指令在取指块中的索引

  val is_br = Bool() // 是否是分支指令
  val has_snapshot = Bool()
  val cfi_type = UInt(CFI_SZ.W)
  val actual_taken = Bool()
  val actual_target = UInt(ssParams.vaddrBitsExtended.W)
  val resolved = Bool()

  // val ftq_ptr = new FTQPtr()  // 通过ftq表项和 offset 就可以直接寻址pc
  // val ftq_offset = UInt(ssParams.fetchWidth.W)
}

// 1. 在 dispatch 时 塞入指令
// 2. 在 commit 时释放指令
// 3. 在分支预测错误时需要回滚
class RobIO(implicit p: Parameters) extends SSBundle {

  // dispatch 相关
  val Fromdispatch = Flipped(Decoupled(Vec(ssParams.dispatchWidth, new MicroOp)))

  // commit 相关
  val commit = Output(Vec(ssParams.commitWidth, new RobEntry))



}



// Rob 指针
class RobPtr(entries: Int) extends CircularQueuePtr[RobPtr](
      entries
    ) {
  def this()(implicit p: Parameters) = this(p(SSCoreParamsKey).robSize)


  def needFlush(redirect: Valid[RedirectBundle]): Bool = {
    redirect.valid && (redirect.bits.robPtr < this || (redirect.bits.flushItself && redirect.bits.robPtr === this))
  }
}

object RobPtr {
  def apply(f: Bool, v: UInt)(implicit p: Parameters): RobPtr = {
    val ptr = Wire(new RobPtr)
    ptr.flag  := f
    ptr.value := v
    ptr
  }
  def inverse(ptr: RobPtr)(implicit p: Parameters): RobPtr =
    apply(!ptr.flag, ptr.value)
}


// TODO:目前先把rob的表项用寄存器来表示
/**
 * 重排序缓冲 (Rob)
 * 管理指令的顺序提交和异常处理
 */
class Rob(implicit p: Parameters) extends SSModule with HasCircularQueuePtrHelper {

  val robSize = ssParams.robSize

  val io = IO(new Bundle {

    val fromDispatch = Flipped(Vec(ssParams.dispatchWidth, Valid(new MicroOp))) 
    
    val toDispatch = new Bundle {
      val freeEntry = Output(UInt((log2Ceil(ssParams.robEntries) + 1).W))
      val can_alloc = Output(Bool())
      val empty = Output(Bool())
    }

    // val rob_idxs     = Output(Vec(ssParams.dispatchWidth, UInt(ptrWidth.W))) 
    val robptr = new RobPtr
    val headPtr = Output(new RobPtr)
    val debug = Output(new RobHeadDebugSignals)

    // 提交信号输出
    val commit = Output(Vec(ssParams.commitWidth, new CommitSignal))

    val commitRegRead = if (ssParams.enableDifftest) Some(Vec(ssParams.commitWidth, new Bundle {
      val addr = Output(UInt(log2Ceil(ssParams.numPregs).W))
      val data = Input(UInt(ssParams.xlen.W))
    })) else None


    // 调试和控制
    // val stall = Input(Bool())
    val flush = Output(Bool())

    val localRedirect = Output(Valid(new RedirectBundle))
    val trap = Output(Valid(new TrapIO))
    val trapReturn = Output(Bool())
    val trapReturnMode = Output(UInt(2.W))
    val trapTarget = Input(UInt(ssParams.vaddrBitsExtended.W))
    val trapReturnTarget = Input(UInt(ssParams.vaddrBitsExtended.W))
    val interrupt = Input(Valid(new CoreInterruptCause))
    val wfiWake = Input(Bool())
    val fenceReq = Output(Valid(new FenceReq))
    val fenceDone = Input(Bool())

    val redirect = Flipped(Valid(new RedirectBundle))

    val snapshot_resp = Flipped(new superscalar.backend.rename.SnapshotResp)

    val wb_res = Flipped(Vec(ssParams.writebackWidth, Valid(new ExuOutBundle)))

    // Interface to read architectural register state through rename map
    val archRegMap = Input(Vec(32, UInt(log2Ceil(ssParams.numPregs).W)))
    
    // Interface to read physical register file
    val archRegRead = Vec(32, new Bundle {
      val addr = Output(UInt(log2Ceil(ssParams.numPregs).W))
      val data = Input(UInt(ssParams.xlen.W))
    })

  })

  // 提交的时候需要把物理寄存器的值写入到架构寄存器里面去
  val archRegFiles = RegInit(VecInit(Seq.fill(32)(0.U(ssParams.xlen.W))))

  archRegFiles(0) := 0.U

  io.flush := false.B
  io.localRedirect.valid := false.B
  io.localRedirect.bits := 0.U.asTypeOf(io.localRedirect.bits)
  io.trap.valid := false.B
  io.trap.bits := 0.U.asTypeOf(io.trap.bits)
  io.trapReturn := false.B
  io.trapReturnMode := PrivMode.M
  io.fenceReq.valid := false.B
  io.fenceReq.bits := 0.U.asTypeOf(new FenceReq)




  // ROB 存储堆 (使用 Reg 实现，FPGA 上通常映射为分布式 RAM)
  val robMem = RegInit(VecInit(Seq.fill(robSize)(0.U.asTypeOf(new RobEntry))))
  dontTouch(robMem)

  // enqPtr: 分配指针 (对应 Tail，新指令由此进入)
  // deqPtr: 提交指针 (对应 Head，老指令由此离开)
  val enqPtr = RegInit(RobPtr(false.B,0.U))
  val deqPtr = RegInit(RobPtr(false.B,0.U))

  val s_idle :: s_wait_till_empty :: s_walk :: Nil = Enum(3)
  val State = RegInit(s_idle)

  // ========== Walk 状态机 ==========
  // Walk 指针：从 redirect.robPtr + 1 开始，逐步递增到 walkTarget
  val walkPtr = RegInit(RobPtr(false.B, 0.U))
  // Walk 目标位置：保存 walk 开始时的 enqPtr，避免 walk 过程中 enqPtr 变化
  val walkTarget = RegInit(RobPtr(false.B, 0.U))


  // ========== Cycle and Instruction Counters ==========
  // Cycle counter: counts every clock cycle
  val cycleCnt = RegInit(0.U(64.W))
  cycleCnt := cycleCnt + 1.U
  
  // Instruction counter: counts committed instructions (will be updated later)
  val instrCnt = RegInit(0.U(64.W))


  // 计算当前 ROB 中的条目数量
  val validEntries = distanceBetween(enqPtr , deqPtr)
  val robEmpty = validEntries === 0.U


  dontTouch(validEntries)


  // 计算剩余空间
  val freeEntries = robSize.U - validEntries


  io.toDispatch.freeEntry := freeEntries
  io.toDispatch.can_alloc := State === s_idle && !RegNext(State === s_walk)
  io.toDispatch.empty := robEmpty
  io.headPtr := deqPtr

  dontTouch(io.toDispatch)
  


  // dispatch 阶段
  // val canDispatch = (0 until ssParams.dispatchWidth).map{ i => freeEntries >= PopCount(io.fromDispatch.take(i+1).map(_.valid))}

  // io.fromDispatch.zipWithIndex.foreach {case (fromDispatch,i) => fromDispatch.ready := canDispatch(i)}

  // 生成分配给当前指令的 ROB Index，供 Rename 阶段记录到 MapTable
  // 有两种可能性的valid 信号 ，1种是已经分配到rob 了 ， 还有一种就是没有分配的rob的，该怎么去处理是个问题,可以根据valid 信号来处理,dispatch 处理好就行了
  // 只要握手那边加入总的ready 信号，应该可以做到
  io.robptr := enqPtr // 可以通过这个获取到 rob idx

  // 延时判断
  val commit_cnt = RegInit(0.U(32.W))

  private def sextVAddrTo64(vaddr: UInt): UInt = {
    require(ssParams.vaddrBitsExtended <= 64)
    Cat(Fill(64 - ssParams.vaddrBitsExtended, vaddr(ssParams.vaddrBitsExtended - 1)), vaddr)
  }

  when (PopCount(io.commit.map(_.valid)) > 0.U) {
    commit_cnt := 0.U
  } .otherwise  {
    commit_cnt := commit_cnt + 1.U
  }

  // assert(commit_cnt < 1000.U)



  // 这个valid 信号已经做好处理了,包括需要顺序的处理之类的

  // ready 信号是依赖于valid信号的,
    for (i <- 0 until ssParams.dispatchWidth) {
      when (io.fromDispatch(i).valid) {
        val offset = PopCount(io.fromDispatch.take(i).map(_.valid))

        val idx = enqPtr + offset

        val uop = io.fromDispatch(i).bits

        robMem(idx.value).valid     := true.B
        robMem(idx.value).executed  := false.B // 刚分配，未执行
        robMem(idx.value).interrupt_safe := !uop.uses_ldq && !uop.uses_stq && !uop.isAtomic
        robMem(idx.value).exception := uop.exception
        // robMem(idx).is_mispred := false.B
        robMem(idx.value).pc        := uop.pc
        robMem(idx.value).ldst      := uop.ldst
        robMem(idx.value).pdst      := uop.pdst
        robMem(idx.value).old_pdst := uop.old_pdst
        robMem(idx.value).rfWen    := uop.dst_rtype =/= RT_X
        
        // Difftest fields
        robMem(idx.value).instr     := uop.inst
        robMem(idx.value).isRVC     := uop.isRVC
        robMem(idx.value).isMMIO    := false.B
        robMem(idx.value).exceptionVec := uop.exceptionVec
        robMem(idx.value).exceptionPC  := sextVAddrTo64(uop.pc)
        robMem(idx.value).trapValue := sextVAddrTo64(uop.trapValue)
        robMem(idx.value).ftq_ptr := uop.ftqPtr
        robMem(idx.value).cfi_idx := uop.cfi_idx
        robMem(idx.value).cfi_type := CFI_X
        robMem(idx.value).actual_taken := false.B
        robMem(idx.value).actual_target := uop.pc
        robMem(idx.value).resolved := false.B

        robMem(idx.value).ldq_ptr := uop.ldq_ptr
        robMem(idx.value).stq_ptr := uop.stq_ptr

        robMem(idx.value).uses_ldq := uop.uses_ldq
        robMem(idx.value).uses_stq := uop.uses_stq
        robMem(idx.value).fu_code := uop.fu_code
        robMem(idx.value).is_unique := uop.is_unique
        robMem(idx.value).flush_on_commit := uop.flush_on_commit
        robMem(idx.value).sfence.valid := false.B
        robMem(idx.value).sfence.bits := 0.U.asTypeOf(new SfenceReq)

        robMem(idx.value).is_br := uop.br_type =/= B_N
        robMem(idx.value).has_snapshot := uop.has_snapshot


      }
    }

    // 更新入队指针（会在分支预测错误时回退）
    val dispatchCount = PopCount(io.fromDispatch.map(_.valid))
    val nextEnqPtr = enqPtr + dispatchCount

    // rob 写回逻辑
    for (w <- 0 until ssParams.writebackWidth) {
      val wb = io.wb_res(w)
      when (wb.valid) {

        val idx = wb.bits.robPtr.value // 假设 ExuOutput 包含 robIdx
        // 标记执行完成
        robMem(idx).executed := true.B
        
        // 如果发生异常，记录下来
        when (wb.bits.exception) {
          robMem(idx).exception := true.B
          // A fetch exception is allocated into the ROB before its CSR unit
          // observes it.  That CSR writeback has no memory address, so it
          // must not replace the faulting fetch vaddr saved at dispatch.
          // Conversely, an entry without a prior exception is reporting a
          // new execution-side fault and takes its address from memAddr.
          when (!robMem(idx).exception) {
            robMem(idx).exceptionVec := wb.bits.exceptionVec
            robMem(idx).trapValue := sextVAddrTo64(wb.bits.memAddr)
          }
          // exceptionPC is already set during dispatch
        }
        when (wb.bits.sfence.valid) {
          robMem(idx).sfence := wb.bits.sfence
        }
        robMem(idx).isMMIO := wb.bits.isMMIO
        when (wb.bits.uop.br_type =/= B_N) {
          robMem(idx).resolved := true.B
          robMem(idx).actual_taken := wb.bits.redirect.bits.taken
          robMem(idx).actual_target := wb.bits.redirect.bits.target
          robMem(idx).cfi_type := wb.bits.redirect.bits.cfi_type
          robMem(idx).cfi_idx := wb.bits.redirect.bits.cfi_idx
        }
          // 如果是分支指令且预测失败 (假设 ExuOutput 有 redirect 标志)
          // robMem(idx).is_mispred := wb.bits.redirect 
        }
      }

      def isSretInst(inst: UInt): Bool = inst === "h10200073".U
      def isMretInst(inst: UInt): Bool = inst === "h30200073".U
      def isTrapReturnInst(inst: UInt): Bool = isSretInst(inst) || isMretInst(inst)

      val headEntry = robMem(deqPtr.value)
      val headReady = State =/= s_walk && !io.redirect.valid && headEntry.valid && headEntry.executed && enqPtr =/= deqPtr  // 确保不是空 ROB 的情况
      val debugHeadFlags = Wire(Vec(7, Bool()))
      debugHeadFlags(0) := headEntry.uses_stq
      debugHeadFlags(1) := headEntry.exception
      debugHeadFlags(2) := headEntry.executed
      debugHeadFlags(3) := headEntry.valid
      debugHeadFlags(4) := io.redirect.valid
      debugHeadFlags(5) := State === s_walk
      debugHeadFlags(6) := robEmpty
      io.debug.ptr := Cat(deqPtr.flag, deqPtr.value)
      io.debug.pc := sextVAddrTo64(headEntry.pc)
      io.debug.inst := headEntry.instr
      io.debug.flags := debugHeadFlags.asUInt
      io.debug.stqPtr := Cat(headEntry.stq_ptr.flag, headEntry.stq_ptr.value)
      val headException = headReady && headEntry.exception
      val headTrapReturn = headReady && !headEntry.exception && isTrapReturnInst(headEntry.instr)
      val headWfi = headReady && headEntry.instr === "h10500073".U
      val headFlushOnCommit = headReady && !headEntry.exception && !headTrapReturn && !headWfi && headEntry.flush_on_commit
      val interruptTake = headReady && headEntry.interrupt_safe && !headException && !headTrapReturn && !headFlushOnCommit && io.interrupt.valid
      val wfiResume = headWfi && !interruptTake && io.wfiWake
      val headFence = headFlushOnCommit && headEntry.instr === FENCE
      val headFenceI = headFlushOnCommit && headEntry.instr === FENCE_I
      val headSfence = headFlushOnCommit && headEntry.instr === SFENCE_VMA
      val headFenceReq = headFence || headFenceI || headSfence
      val headSerialCommit = headFlushOnCommit && !headFenceReq
      val headFenceDone = headFenceReq && io.fenceDone
      val headNextPc = headEntry.pc + Mux(headEntry.isRVC, 2.U(ssParams.vaddrBitsExtended.W), 4.U(ssParams.vaddrBitsExtended.W))
      val localRedirectValid = headException || interruptTake || headTrapReturn || headSerialCommit || headFenceDone || wfiResume

      io.trap.valid := headException || interruptTake
      io.trap.bits.exception := headException
      io.trap.bits.interrupt := interruptTake
      io.trap.bits.cause := Mux(interruptTake, io.interrupt.bits.cause, headEntry.exceptionVec)
      io.trap.bits.trapPC := headEntry.pc
      io.trap.bits.trapInst := headEntry.instr
      io.trap.bits.trapValue := Mux(interruptTake, 0.U, headEntry.trapValue)
      io.trapReturn := headTrapReturn
      io.trapReturnMode := Mux(isSretInst(headEntry.instr), PrivMode.S, PrivMode.M)
      io.fenceReq.valid := headFenceReq
      io.fenceReq.bits.isFence := headFence
      io.fenceReq.bits.isFenceI := headFenceI
      io.fenceReq.bits.isSfence := headSfence
      io.fenceReq.bits.sfence := headEntry.sfence.bits

      io.localRedirect.valid := localRedirectValid
      io.localRedirect.bits.ftqPtr := headEntry.ftq_ptr
      io.localRedirect.bits.mispredict := false.B
      io.localRedirect.bits.taken := true.B
      io.localRedirect.bits.cfi_type := CFI_X
      io.localRedirect.bits.uop := 0.U.asTypeOf(new MicroOp)
      io.localRedirect.bits.cfi_idx := headEntry.cfi_idx
      io.localRedirect.bits.target := Mux(headException || interruptTake, io.trapTarget, Mux(headTrapReturn, io.trapReturnTarget, headNextPc))
      io.localRedirect.bits.robPtr := deqPtr
      io.localRedirect.bits.ldqPtr := headEntry.ldq_ptr
      io.localRedirect.bits.stqPtr := headEntry.stq_ptr
      io.localRedirect.bits.flushItself := headException || interruptTake

      // rob 提交逻辑
      // 3.1 扫描逻辑: 从 deqPtr 开始，找出连续 N 个 "executed=true" 的指令
      val canCommitVec = Wire(Vec(ssParams.commitWidth, Bool()))
      // val commitMask   = Wire(Vec(ssParams.commitWidth, Bool()))

      // 异常阻断逻辑: 如果某条指令发生异常，它自己可以被标记为"处理中"，但它后面的指令不能提交
      // 这里简化为：一旦遇到异常，当周期只提交异常指令本身（或不提交，转入 Trap 状态机）
      
      for (i <- 0 until ssParams.commitWidth) {
        val idx = deqPtr + i.U
        // 检查: 1. 指针范围内有有效指令 2. 该指令已执行完 3. 之前没有遇到阻断
        val entryExists = i.U <  distanceBetween(enqPtr,deqPtr) 
        val entryException = robMem(idx.value).exception
        val entryTrapReturn = isTrapReturnInst(robMem(idx.value).instr)
        val entryFlushOnCommit = robMem(idx.value).flush_on_commit
        val specialHeadCommit = i.U === 0.U && (headTrapReturn || headSerialCommit || headFenceDone || wfiResume)
        val redirect = io.redirect.valid || State === s_walk || (io.localRedirect.valid && !specialHeadCommit)

        dontTouch(entryExists)
        dontTouch(canCommitVec)
        
        // 基本提交条件: 这一项是 Valid 的 且 已执行完毕 (Executed)
        canCommitVec(i) := Mux(specialHeadCommit,
          true.B,
          entryExists &&
            robMem(idx.value).valid &&
            robMem(idx.value).executed &&
            !entryException &&
            !entryTrapReturn &&
            !entryFlushOnCommit &&
            !(i.U === 0.U && headWfi) &&
            !redirect
        )
      }


      // 生成掩码: 必须连续提交，比如 (1, 1, 0, 1) -> (1, 1, 0, 0)
      // 只要前面有一个不能提交，后面的都不能提交
  val commitMask = VecInit(canCommitVec.toSeq.scanLeft(true.B)(_ && _).tail)

  dontTouch(commitMask)
  dontTouch(io.commit)


  io.commit <> DontCare

  // 3.2 异常检测与 Flush
  // 检查当前提交窗口内是否有异常。如果有，通常只提交到异常指令的前一条，
  // 或者提交异常指令并触发 Flush。
  val exceptionDetected = WireInit(false.B)
  val flushTargetPC     = WireInit(0.U)

  // 3.3 输出 Commit 信号 & 更新 ROB 状态
  val commitCount = PopCount(commitMask)

  // Passive ROB-head attribution. A head that is present, valid and not
  // executed is classified by its decoded FU; the classes are mutually
  // exclusive through the final other bucket. head_executed separates
  // execution latency from commit/serialization latency.
  val headPresentForPerf = enqPtr =/= deqPtr
  val headActiveForPerf = headPresentForPerf && State === s_idle && !io.redirect.valid && headEntry.valid
  val headWaitExecute = headActiveForPerf && !headEntry.executed
  val headWaitLoad = headWaitExecute && headEntry.uses_ldq
  val headWaitStore = headWaitExecute && !headEntry.uses_ldq && headEntry.uses_stq
  val headWaitMgu = headWaitExecute && !headEntry.uses_ldq && !headEntry.uses_stq &&
    (headEntry.fu_code(FC_MUL) || headEntry.fu_code(FC_DIV))
  val headWaitBru = headWaitExecute && !headEntry.uses_ldq && !headEntry.uses_stq &&
    !headWaitMgu && headEntry.fu_code(FC_BRU)
  val headWaitCsr = headWaitExecute && !headEntry.uses_ldq && !headEntry.uses_stq &&
    !headWaitMgu && !headWaitBru && headEntry.fu_code(FC_CSR)
  val headWaitAlu = headWaitExecute && !headEntry.uses_ldq && !headEntry.uses_stq &&
    !headWaitMgu && !headWaitBru && !headWaitCsr && headEntry.fu_code(FC_ALU)
  val headWaitOther = headWaitExecute && !headWaitLoad && !headWaitStore &&
    !headWaitMgu && !headWaitBru && !headWaitCsr && !headWaitAlu
  val headInvalidForPerf = headPresentForPerf && State === s_idle && !io.redirect.valid && !headEntry.valid
  val headExecutedForPerf = headActiveForPerf && headEntry.executed
  val headCommitForPerf = commitMask(0)
  
  // Update instruction counter with number of committed instructions
  instrCnt := instrCnt + commitCount

  val commitPtr = Mux(State === s_walk,walkPtr,deqPtr)

  for (i <- 0 until ssParams.commitWidth) {
    val idx = commitPtr + i.U
    
    // 输出给 Arch State / RCU
    io.commit(i).valid     := Mux(State === s_walk,idx <= walkTarget,commitMask(i))
    io.commit(i).is_walk   := State === s_walk
    io.commit(i).rfWen     := robMem(idx.value).rfWen // 写 0 寄存器无效
    io.commit(i).oldPdest  := robMem(idx.value).old_pdst
    io.commit(i).pdest     := robMem(idx.value).pdst // 有些设计需要这个释放 PRF
    io.commit(i).exception := robMem(idx.value).exception
    
    // Additional commit fields
    io.commit(i).robPtr    := idx
    io.commit(i).pc        := robMem(idx.value).pc
    io.commit(i).inst      := robMem(idx.value).instr
    io.commit(i).ldest     := robMem(idx.value).ldst
    io.commit(i).exceptionVec := robMem(idx.value).exceptionVec
    
    // Difftest fields
    io.commit(i).isRVC     := robMem(idx.value).isRVC
    io.commit(i).isMMIO    := robMem(idx.value).isMMIO

    io.commit(i).ftqPtr    := robMem(idx.value).ftq_ptr

    io.commit(i).lqIdx := robMem(idx.value).ldq_ptr.value
    io.commit(i).sqIdx := robMem(idx.value).stq_ptr.value

    io.commit(i).uses_ldq := robMem(idx.value).uses_ldq
    io.commit(i).uses_stq := robMem(idx.value).uses_stq

    io.commit(i).is_br := robMem(idx.value).is_br
    io.commit(i).has_snapshot := robMem(idx.value).has_snapshot
    io.commit(i).cfi_type := robMem(idx.value).cfi_type
    io.commit(i).actual_taken := robMem(idx.value).actual_taken
    io.commit(i).actual_target := robMem(idx.value).actual_target
    io.commit(i).cfi_idx := robMem(idx.value).cfi_idx
    io.commit(i).resolved := robMem(idx.value).resolved

    io.commit(i).is_walk := State === s_walk
    
    // 如果当前这条指令要提交，且它有异常
    when (State =/= s_walk && commitMask(i) && robMem(idx.value).exception) {
      exceptionDetected := true.B
      flushTargetPC     := robMem(idx.value).pc // 或者是异常处理入口
    }

    // 提交后清除 ROB (可选，或者直接移动指针覆盖)
    when (State =/= s_walk && commitMask(i)) {
      robMem(idx.value).valid := false.B
    }
  }


  // Walk 完成条件：walkPtr 已经到达 walkTarget
  val walkDone = walkPtr >= walkTarget
  val redirectHasSnapshot = io.redirect.valid && io.snapshot_resp.valid &&
    io.snapshot_resp.rob_ptr === io.redirect.bits.robPtr
  val redirectUsesExactSnapshot = redirectHasSnapshot && io.snapshot_resp.exact_match
  val redirectUsesOlderSnapshot = redirectHasSnapshot && !io.snapshot_resp.exact_match
  val redirectFallsBackToWalk = io.redirect.valid && !redirectUsesExactSnapshot
  val redirectWalkStart = Mux(
    redirectHasSnapshot,
    io.snapshot_resp.checkpoint_ptr + 1.U,
    deqPtr
  )
  superscalar.perf.PerformanceAnalysis.observe("rob_recovery", Seq(
    "exact_snapshot_redirects" -> redirectUsesExactSnapshot.asUInt,
    "older_snapshot_redirects" -> redirectUsesOlderSnapshot.asUInt,
    "no_snapshot_redirects" -> (io.redirect.valid && !redirectHasSnapshot).asUInt,
    "walk_redirects" -> redirectFallsBackToWalk.asUInt,
    "walk_starts" -> (State === s_idle && redirectFallsBackToWalk && !localRedirectValid).asUInt,
    "walk_restarts" -> (State === s_walk && redirectFallsBackToWalk).asUInt,
    "walk_stopped_by_exact_snapshot" -> (State === s_walk && redirectUsesExactSnapshot).asUInt,
    "walk_cycles" -> (State === s_walk).asUInt,
    "walk_instructions" -> PopCount(io.commit.map(c => c.valid && c.is_walk)),
    "walk_completes" -> (State === s_walk && walkDone).asUInt,
    "head_wait_execute_cycles" -> headWaitExecute.asUInt,
    "head_wait_load_cycles" -> headWaitLoad.asUInt,
    "head_wait_store_cycles" -> headWaitStore.asUInt,
    "head_wait_mgu_cycles" -> headWaitMgu.asUInt,
    "head_wait_bru_cycles" -> headWaitBru.asUInt,
    "head_wait_csr_cycles" -> headWaitCsr.asUInt,
    "head_wait_alu_cycles" -> headWaitAlu.asUInt,
    "head_wait_other_cycles" -> headWaitOther.asUInt,
    "head_invalid_cycles" -> headInvalidForPerf.asUInt,
    "head_executed_cycles" -> headExecutedForPerf.asUInt,
    "head_commit_cycles" -> headCommitForPerf.asUInt,
    "head_redirect_blocked_cycles" -> (headPresentForPerf && io.redirect.valid).asUInt,
    "head_walk_cycles" -> (State === s_walk).asUInt
  ))
  val dispatchedUnique = io.fromDispatch.map(x => x.valid && x.bits.is_unique).reduce(_ || _)
  val dispatchedBlockYounger = io.fromDispatch.map(x => x.valid && x.bits.block_younger).reduce(_ || _)

  
  // Walk 状态机转换
  switch (State) {
    is (s_idle) {
      when (localRedirectValid) {
        State := s_idle
      } .elsewhen (io.redirect.valid) {
        when (redirectUsesExactSnapshot) {
          State := s_idle
        } .otherwise {
          State := s_walk
          walkPtr := redirectWalkStart
          walkTarget := Mux(io.redirect.bits.flushItself,io.redirect.bits.robPtr - 1.U ,io.redirect.bits.robPtr )  // 保存 walk 开始时的 enqPtr 作为目标
        }
      } .elsewhen (dispatchedBlockYounger) {
        State := s_wait_till_empty
      }
    }
    is (s_wait_till_empty) {
      when (localRedirectValid || robEmpty) {
        State := s_idle
      }
    }
    is (s_walk) {
      // 如果 walk 过程中又有新的 redirect，重新开始 walk
      when (io.redirect.valid) {
        when (redirectUsesExactSnapshot) {
          State := s_idle
        }.otherwise {
          walkPtr := redirectWalkStart
          walkTarget := Mux(io.redirect.bits.flushItself,io.redirect.bits.robPtr - 1.U ,io.redirect.bits.robPtr )  // 保存 walk 开始时的 enqPtr 作为目标
        }
      } .elsewhen (walkDone) {
        State := s_idle
      } .otherwise {
        walkPtr := walkPtr + ssParams.commitWidth.U  
      }
    }
  }
  
  // ========== 分支预测错误检测和处理 ==========
  // 回退 ROB 指针：在 walk 完成时更新 enqPtr
  when (localRedirectValid) {
    enqPtr := deqPtr + commitCount
    when (io.localRedirect.bits.flushItself) {
      robMem(deqPtr.value).valid := false.B
    }
  } .elsewhen (io.redirect.valid) {
    val target = Mux(io.redirect.bits.flushItself,
                    io.redirect.bits.robPtr - 1.U,
                    io.redirect.bits.robPtr)
    enqPtr := target + 1.U
  } .otherwise {
    // 正常更新入队指针（只有在 idle 状态且没有 redirect 时）
    when (State =/= s_walk && !io.redirect.valid) {
      enqPtr := nextEnqPtr
    }
  }

  // 3.4 更新出队指针
  // 如果发生异常，指针怎么移动取决于处理器设计（是全清空，还是只走到异常指令）
  // 这里假设：正常提交，遇到异常则 Flush
  
  // when (exceptionDetected) {
  //   // 异常发生：通常会清空整个 ROB (Reset logic) 或者重定向
  //   // 这部分逻辑比较复杂，通常涉及全局复位信号
  //   io.flush := true.B
  //   io.redirect_target := flushTargetPC
  //   // 复位指针 (Rollback)
  //   enqPtr := 0.U
  //   deqPtr := 0.U

  // } .otherwise {

  // 正常推进（只有在没有分支预测错误时才更新）
  when (!headException) {
    deqPtr := deqPtr + commitCount
  }

  // }

  // ========== Difftest Integration ==========
  // Create DiffInstrCommit probes for each commit port
  for (i <- 0 until ssParams.commitWidth) {
    val diffInstrCommit = DifftestModule(new DiffInstrCommit(ssParams.numPregs),delay = 2)
    diffInstrCommit.valid := io.commit(i).valid && io.commit(i).is_walk === false.B
    diffInstrCommit.pc := sextVAddrTo64(io.commit(i).pc)
    diffInstrCommit.instr := io.commit(i).inst
    diffInstrCommit.skip := io.commit(i).isMMIO
    diffInstrCommit.isRVC := io.commit(i).isRVC
    diffInstrCommit.rfwen := io.commit(i).rfWen
    diffInstrCommit.wdest := io.commit(i).ldest
    diffInstrCommit.wpdest := io.commit(i).pdest
    diffInstrCommit.robIdx := io.commit(i).robPtr.value
    
    // Core ID and index for multi-core systems
    diffInstrCommit.coreid := 0.U  // Single core system
    diffInstrCommit.index := i.U   // Commit port index
    
    // Fields not currently used but required by interface
    diffInstrCommit.fpwen := false.B
    diffInstrCommit.vecwen := false.B
    diffInstrCommit.v0wen := false.B
    diffInstrCommit.otherwpdest := DontCare
    diffInstrCommit.otherV0Wen := DontCare
    diffInstrCommit.lqIdx := io.commit(i).lqIdx
    diffInstrCommit.sqIdx := io.commit(i).sqIdx
    diffInstrCommit.isLoad := io.commit(i).uses_ldq  // TODO: Set based on instruction type
    diffInstrCommit.isStore := io.commit(i).uses_stq  // TODO: Set based on instruction type
    diffInstrCommit.nFused := 0.U
    diffInstrCommit.special := 0.U

    if (ssParams.enableDifftest) {
      io.commitRegRead.get(i).addr := io.commit(i).pdest
      // RF read takes one cycle; the probe adds one more to match the
      // two-cycle DiffInstrCommit delay. Capture data per lane before batching.
      val diffCommitData = DifftestModule(new DiffCommitData, delay = 1)
      diffCommitData.coreid := 0.U
      diffCommitData.index := i.U
      diffCommitData.valid := RegNext(
        io.commit(i).valid && !io.commit(i).is_walk && io.commit(i).rfWen, false.B)
      diffCommitData.data := io.commitRegRead.get(i).data
    }
  }

  // ========== Architectural Register State Export ==========
  // Export architectural register state when any instruction commits
  val anyCommit = io.commit.map(_.valid).reduce(_ || _)
  
  // Read all 32 architectural registers through rename map
  for (i <- 0 until 32) {
    io.archRegRead(i).addr := io.archRegMap(i)
  }
  
  val diffArchIntRegState = DifftestModule(new DiffArchIntRegState)
  diffArchIntRegState.coreid := 0.U  // Single core system
  

  diffArchIntRegState.value(0) := 0.U
  for (i <- 1 until 32) {
    diffArchIntRegState.value(i) := io.archRegRead(i).data
  }

  // ========== Exception and Interrupt Reporting ==========
  
  /**
   * Exception priority helper function
   * Returns true if exception code 'a' has higher priority than 'b'
   * Based on RISC-V privileged spec exception priority order
   */
  def exceptionPriority(a: UInt, b: UInt): Bool = {
    // Exception priority (higher number = higher priority in this encoding):
    // Instruction address misaligned (0) - highest
    // Instruction access fault (1)
    // Illegal instruction (2)
    // Breakpoint (3)
    // Load address misaligned (4)
    // Load access fault (5)
    // Store address misaligned (6)
    // Store access fault (7)
    // Environment call (8-11)
    // Instruction page fault (12)
    // Load page fault (13)
    // Store page fault (15)
    
    // For simplicity, lower exception codes have higher priority
    // This matches the RISC-V spec for most common exceptions
    a < b
  }
  
  val diffArchEvent = DifftestModule(new DiffArchEvent, delay = 2, dontCare = false)
  diffArchEvent.coreid := 0.U  // Single core system
  

  diffArchEvent.valid := headException || interruptTake

  when (headException || interruptTake) {
    diffArchEvent.exception := headEntry.exceptionVec
    diffArchEvent.exceptionPC := headEntry.exceptionPC
    diffArchEvent.exceptionInst := headEntry.instr
  } .otherwise {
    diffArchEvent.exception := 0.U
    diffArchEvent.exceptionPC := 0.U
    diffArchEvent.exceptionInst := 0.U
  }
  
  diffArchEvent.interrupt := Mux(interruptTake, io.interrupt.bits.cause(31, 0), 0.U)
  when (interruptTake) {
    diffArchEvent.exception := 0.U
  }
  
  // Additional fields for advanced interrupt handling (not yet used)
  diffArchEvent.hasNMI := false.B
  diffArchEvent.virtualInterruptIsHvictlInject := false.B
  diffArchEvent.irToHS := false.B
  diffArchEvent.irToVS := false.B

  // ========== Simulation Control (Trap Event Reporting) ==========
  
  /**
   * Detect ecall/ebreak instructions with exit semantics
   * ECALL encoding: 0x00000073 (32-bit: 0000000 00000 00000 000 00000 1110011)
   * EBREAK encoding: 0x00100073 (32-bit: 0000000 00001 00000 000 00000 1110011)
   * Both have opcode 0x73 (SYSTEM) with different funct12 fields
   */
  def isEcall(inst: UInt): Bool = {
    inst === "h00000073".U
  }
  
  def isEbreak(inst: UInt): Bool = {
    inst === "h00100073".U
  }

  /** XiangShan-style TRAP encoding: opcode 0x6B, imm=0, rd=x0, funct3=0 (see DecodeTables.XS_TRAP). */
  def isXsTrap(inst: UInt): Bool = {
    inst(6, 0) === "b1101011".U &&
    inst(11, 7) === 0.U &&
    inst(14, 12) === 0.U &&
    inst(31, 20) === 0.U
  }
  
  def isTrapInst(inst: UInt): Bool = {
    isEcall(inst) || isEbreak(inst) || isXsTrap(inst)
  }
  
  // Create DiffTrapEvent probe
  val diffTrapEvent = DifftestModule(new DiffTrapEvent, delay = 0, dontCare = false)
  diffTrapEvent.coreid := 0.U  // Single core system
  
  // Detect if any committing instruction is a trap instruction (ecall/ebreak)
  val trapCommit = Wire(Bool())
  val trapIdx = Wire(UInt(log2Ceil(ssParams.commitWidth).W))
  val trapPC = Wire(UInt(64.W))
  val trapInst = Wire(UInt(32.W))
  
  // Collect trap flags
  val trapFlags = Wire(Vec(ssParams.commitWidth, Bool()))
  for (i <- 0 until ssParams.commitWidth) {
    val idx = deqPtr + i.U
    trapFlags(i) := commitMask(i) && isTrapInst(robMem(idx.value).instr)
  }
  
  // Use priority encoder to find the first trap instruction
  trapCommit := trapFlags.reduce(_ || _)
  trapIdx := PriorityEncoder(trapFlags)
  
  // Get the trap information for the first trap instruction
  val firstTrapIdx = deqPtr + trapIdx
  trapPC := sextVAddrTo64(robMem(firstTrapIdx.value).pc)
  trapInst := robMem(firstTrapIdx.value).instr
  
  // Connect trap event to DiffTrapEvent probe
  diffTrapEvent.hasTrap := trapCommit
  diffTrapEvent.cycleCnt := cycleCnt
  diffTrapEvent.instrCnt := instrCnt
  diffTrapEvent.hasWFI := headWfi
  diffTrapEvent.pc := trapPC
  
  // Extract exit code from register a0 (x10)
  // When a trap instruction commits, read the value of a0 from the architectural register file
  // a0 is logical register 10, so we need to read archRegRead(10).data
  diffTrapEvent.code := Mux(trapCommit, io.archRegRead(10).data, 0.U)

}


  
