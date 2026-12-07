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
import superscalar.lsu.LdqPtr
import superscalar.lsu.StqPtr
import freechips.rocketchip.rocket.Instructions.SFENCE_VMA
import freechips.rocketchip.rocket.Instructions.{FENCE, FENCE_I}
import superscalar.mmu.SfenceReq


// TODO: 目前rob 用 reg来实现


class RobEntry(implicit p: Parameters) extends SSBundle {

  val valid = Bool()     // 有效信号

  val executed = Bool()  // 指令执行完成

  val interrupt_safe = Bool()

  val exception = Bool() // 异常信号

  val rf_wen = Bool() // 写寄存器信号

  val ldst = UInt(log2Ceil(ssParams.numLregs).W)     // 逻辑寄存器号
  val pdst = UInt(log2Ceil(ssParams.numPregs).W)     // 物理寄存器号
  val old_pdst = UInt(log2Ceil(ssParams.numPregs).W) // 旧的物理寄存器号,指令提交时需要释放

  val pc = UInt(ssParams.vaddrBitsExtended.W) // 先用pc 做存储吧,其它的后面再说

  // Difftest fields
  val instr = UInt(32.W)          // Original instruction opcode
  val is_rvc = Bool()              // Is compressed instruction (16-bit)
  val is_mmio = Bool()             // Is MMIO operation (skip difftest comparison)
  val exception_vec = UInt(32.W)  // Exception vector
  val exception_pc = UInt(64.W)   // PC for exception
  val trap_value = UInt(ssParams.xlen.W)

  // val lqIdx            = UInt(log2Ceil(ssParams.loadQueueSize).W)   // LoadQueue 索引
  // val sqIdx            = UInt(log2Ceil(ssParams.storeQueueSize).W)  // StoreQueue 索引
  val ldq_ptr = new LdqPtr
  val stq_ptr = new StqPtr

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
  val from_dispatch = Flipped(Decoupled(Vec(ssParams.dispatchWidth, new MicroOp)))

  // commit 相关
  val commit = Output(Vec(ssParams.commitWidth, new RobEntry))



}



// Rob 指针
class RobPtr(entries: Int) extends CircularQueuePtr[RobPtr](
      entries
    ) {
  def this()(implicit p: Parameters) = this(p(SSCoreParamsKey).robSize)


  def needFlush(redirect: Valid[RedirectBundle]): Bool = {
    redirect.valid && (redirect.bits.rob_ptr < this || (redirect.bits.flush_itself && redirect.bits.rob_ptr === this))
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

    val from_dispatch = Flipped(Vec(ssParams.dispatchWidth, Valid(new MicroOp)))

    val to_dispatch = new Bundle {
      val free_entry = Output(UInt((log2Ceil(ssParams.robEntries) + 1).W))
      val can_alloc = Output(Bool())
      val empty = Output(Bool())
    }

    // val rob_idxs     = Output(Vec(ssParams.dispatchWidth, UInt(ptrWidth.W)))
    val robptr = new RobPtr
    val head_ptr = Output(new RobPtr)
    val debug = Output(new RobHeadDebugSignals)

    // 提交信号输出
    val commit = Output(Vec(ssParams.commitWidth, new CommitSignal))

    val commit_reg_read = if (ssParams.enableDifftest) Some(Vec(ssParams.commitWidth, new Bundle {
      val addr = Output(UInt(log2Ceil(ssParams.numPregs).W))
      val data = Input(UInt(ssParams.xlen.W))
    })) else None


    // 调试和控制
    // val stall = Input(Bool())
    val flush = Output(Bool())

    val local_redirect = Output(Valid(new RedirectBundle))
    val trap = Output(Valid(new TrapIO))
    val trap_return = Output(Bool())
    val trap_return_mode = Output(UInt(2.W))
    val trap_target = Input(UInt(ssParams.vaddrBitsExtended.W))
    val trap_return_target = Input(UInt(ssParams.vaddrBitsExtended.W))
    val interrupt = Input(Valid(new CoreInterruptCause))
    val wfi_wake = Input(Bool())
    val fence_req = Output(Valid(new FenceReq))
    val fence_done = Input(Bool())

    val redirect = Flipped(Valid(new RedirectBundle))

    val snapshot_resp = Flipped(new superscalar.backend.rename.SnapshotResp)

    val wb_res = Flipped(Vec(ssParams.writebackWidth, Valid(new ExuOutBundle)))

    // Interface to read architectural register state through rename map
    val arch_reg_map = Input(Vec(32, UInt(log2Ceil(ssParams.numPregs).W)))

    // Interface to read physical register file
    val arch_reg_read = Vec(32, new Bundle {
      val addr = Output(UInt(log2Ceil(ssParams.numPregs).W))
      val data = Input(UInt(ssParams.xlen.W))
    })

  })

  // 提交的时候需要把物理寄存器的值写入到架构寄存器里面去
  val arch_reg_files = RegInit(VecInit(Seq.fill(32)(0.U(ssParams.xlen.W))))

  arch_reg_files(0) := 0.U

  io.flush := false.B
  io.local_redirect.valid := false.B
  io.local_redirect.bits := 0.U.asTypeOf(io.local_redirect.bits)
  io.trap.valid := false.B
  io.trap.bits := 0.U.asTypeOf(io.trap.bits)
  io.trap_return := false.B
  io.trap_return_mode := PrivMode.M
  io.fence_req.valid := false.B
  io.fence_req.bits := 0.U.asTypeOf(new FenceReq)




  // ROB 存储堆 (使用 Reg 实现，FPGA 上通常映射为分布式 RAM)
  val rob_mem = RegInit(VecInit(Seq.fill(robSize)(0.U.asTypeOf(new RobEntry))))
  dontTouch(rob_mem)

  // enqPtr: 分配指针 (对应 Tail，新指令由此进入)
  // deqPtr: 提交指针 (对应 Head，老指令由此离开)
  val enq_ptr = RegInit(RobPtr(false.B,0.U))
  val deq_ptr = RegInit(RobPtr(false.B,0.U))

  val s_idle :: s_wait_till_empty :: s_walk :: Nil = Enum(3)
  val state = RegInit(s_idle)

  // ========== Walk 状态机 ==========
  // Walk 指针：从 redirect.robPtr + 1 开始，逐步递增到 walkTarget
  val walk_ptr = RegInit(RobPtr(false.B, 0.U))
  // Walk 目标位置：保存 walk 开始时的 enqPtr，避免 walk 过程中 enqPtr 变化
  val walk_target = RegInit(RobPtr(false.B, 0.U))


  // ========== Cycle and Instruction Counters ==========
  // Cycle counter: counts every clock cycle
  val cycle_cnt = RegInit(0.U(64.W))
  cycle_cnt := cycle_cnt + 1.U

  // Instruction counter: counts committed instructions (will be updated later)
  val instr_cnt = RegInit(0.U(64.W))


  // 计算当前 ROB 中的条目数量
  val valid_entries = distanceBetween(enq_ptr , deq_ptr)
  val rob_empty = valid_entries === 0.U


  dontTouch(valid_entries)


  // 计算剩余空间
  val free_entries = robSize.U - valid_entries


  io.to_dispatch.free_entry := free_entries
  io.to_dispatch.can_alloc := state === s_idle && !RegNext(state === s_walk)
  io.to_dispatch.empty := rob_empty
  io.head_ptr := deq_ptr

  dontTouch(io.to_dispatch)



  // dispatch 阶段
  // val canDispatch = (0 until ssParams.dispatchWidth).map{ i => freeEntries >= PopCount(io.fromDispatch.take(i+1).map(_.valid))}

  // io.fromDispatch.zipWithIndex.foreach {case (fromDispatch,i) => fromDispatch.ready := canDispatch(i)}

  // 生成分配给当前指令的 ROB Index，供 Rename 阶段记录到 MapTable
  // 有两种可能性的valid 信号 ，1种是已经分配到rob 了 ， 还有一种就是没有分配的rob的，该怎么去处理是个问题,可以根据valid 信号来处理,dispatch 处理好就行了
  // 只要握手那边加入总的ready 信号，应该可以做到
  io.robptr := enq_ptr // 可以通过这个获取到 rob idx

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
      when (io.from_dispatch(i).valid) {
        val offset = PopCount(io.from_dispatch.take(i).map(_.valid))

        val idx = enq_ptr + offset

        val uop = io.from_dispatch(i).bits

        rob_mem(idx.value).valid     := true.B
        rob_mem(idx.value).executed  := false.B // 刚分配，未执行
        rob_mem(idx.value).interrupt_safe := !uop.uses_ldq && !uop.uses_stq && !uop.is_atomic
        rob_mem(idx.value).exception := uop.exception
        // robMem(idx).is_mispred := false.B
        rob_mem(idx.value).pc        := uop.pc
        rob_mem(idx.value).ldst      := uop.ldst
        rob_mem(idx.value).pdst      := uop.pdst
        rob_mem(idx.value).old_pdst := uop.old_pdst
        rob_mem(idx.value).rf_wen    := uop.dst_rtype =/= RT_X

        // Difftest fields
        rob_mem(idx.value).instr     := uop.inst
        rob_mem(idx.value).is_rvc     := uop.is_rvc
        rob_mem(idx.value).is_mmio    := false.B
        rob_mem(idx.value).exception_vec := uop.exception_vec
        rob_mem(idx.value).exception_pc  := sextVAddrTo64(uop.pc)
        rob_mem(idx.value).trap_value := sextVAddrTo64(uop.trap_value)
        rob_mem(idx.value).ftq_ptr := uop.ftq_ptr
        rob_mem(idx.value).cfi_idx := uop.cfi_idx
        rob_mem(idx.value).cfi_type := CFI_X
        rob_mem(idx.value).actual_taken := false.B
        rob_mem(idx.value).actual_target := uop.pc
        rob_mem(idx.value).resolved := false.B

        rob_mem(idx.value).ldq_ptr := uop.ldq_ptr
        rob_mem(idx.value).stq_ptr := uop.stq_ptr

        rob_mem(idx.value).uses_ldq := uop.uses_ldq
        rob_mem(idx.value).uses_stq := uop.uses_stq
        rob_mem(idx.value).fu_code := uop.fu_code
        rob_mem(idx.value).is_unique := uop.is_unique
        rob_mem(idx.value).flush_on_commit := uop.flush_on_commit
        rob_mem(idx.value).sfence.valid := false.B
        rob_mem(idx.value).sfence.bits := 0.U.asTypeOf(new SfenceReq)

        rob_mem(idx.value).is_br := uop.br_type =/= B_N
        rob_mem(idx.value).has_snapshot := uop.has_snapshot


      }
    }

    // 更新入队指针（会在分支预测错误时回退）
    val dispatch_count = PopCount(io.from_dispatch.map(_.valid))
    val next_enq_ptr = enq_ptr + dispatch_count

    // rob 写回逻辑
    for (w <- 0 until ssParams.writebackWidth) {
      val wb = io.wb_res(w)
      when (wb.valid) {

        val idx = wb.bits.rob_ptr.value // 假设 ExuOutput 包含 robIdx
        // 标记执行完成
        rob_mem(idx).executed := true.B

        // 如果发生异常，记录下来
        when (wb.bits.exception) {
          rob_mem(idx).exception := true.B
          // A fetch exception is allocated into the ROB before its CSR unit
          // observes it.  That CSR writeback has no memory address, so it
          // must not replace the faulting fetch vaddr saved at dispatch.
          // Conversely, an entry without a prior exception is reporting a
          // new execution-side fault and takes its address from memAddr.
          when (!rob_mem(idx).exception) {
            rob_mem(idx).exception_vec := wb.bits.exception_vec
            rob_mem(idx).trap_value := sextVAddrTo64(wb.bits.mem_addr)
          }
          // exceptionPC is already set during dispatch
        }
        when (wb.bits.sfence.valid) {
          rob_mem(idx).sfence := wb.bits.sfence
        }
        rob_mem(idx).is_mmio := wb.bits.is_mmio
        when (wb.bits.uop.br_type =/= B_N) {
          rob_mem(idx).resolved := true.B
          rob_mem(idx).actual_taken := wb.bits.redirect.bits.taken
          rob_mem(idx).actual_target := wb.bits.redirect.bits.target
          rob_mem(idx).cfi_type := wb.bits.redirect.bits.cfi_type
          rob_mem(idx).cfi_idx := wb.bits.redirect.bits.cfi_idx
        }
          // 如果是分支指令且预测失败 (假设 ExuOutput 有 redirect 标志)
          // robMem(idx).is_mispred := wb.bits.redirect
        }
      }

      def isSretInst(inst: UInt): Bool = inst === "h10200073".U
      def isMretInst(inst: UInt): Bool = inst === "h30200073".U
      def isTrapReturnInst(inst: UInt): Bool = isSretInst(inst) || isMretInst(inst)

      val head_entry = rob_mem(deq_ptr.value)
      val head_ready = state =/= s_walk && !io.redirect.valid && head_entry.valid && head_entry.executed && enq_ptr =/= deq_ptr  // 确保不是空 ROB 的情况
      val debug_head_flags = Wire(Vec(7, Bool()))
      debug_head_flags(0) := head_entry.uses_stq
      debug_head_flags(1) := head_entry.exception
      debug_head_flags(2) := head_entry.executed
      debug_head_flags(3) := head_entry.valid
      debug_head_flags(4) := io.redirect.valid
      debug_head_flags(5) := state === s_walk
      debug_head_flags(6) := rob_empty
      io.debug.ptr := Cat(deq_ptr.flag, deq_ptr.value)
      io.debug.pc := sextVAddrTo64(head_entry.pc)
      io.debug.inst := head_entry.instr
      io.debug.flags := debug_head_flags.asUInt
      io.debug.stq_ptr := Cat(head_entry.stq_ptr.flag, head_entry.stq_ptr.value)
      val head_exception = head_ready && head_entry.exception
      val head_trap_return = head_ready && !head_entry.exception && isTrapReturnInst(head_entry.instr)
      val head_wfi = head_ready && head_entry.instr === "h10500073".U
      val head_flush_on_commit = head_ready && !head_entry.exception && !head_trap_return && !head_wfi && head_entry.flush_on_commit
      val interrupt_take = head_ready && head_entry.interrupt_safe && !head_exception && !head_trap_return && !head_flush_on_commit && io.interrupt.valid
      val wfi_resume = head_wfi && !interrupt_take && io.wfi_wake
      val head_fence = head_flush_on_commit && head_entry.instr === FENCE
      val head_fence_i = head_flush_on_commit && head_entry.instr === FENCE_I
      val head_sfence = head_flush_on_commit && head_entry.instr === SFENCE_VMA
      val head_fence_req = head_fence || head_fence_i || head_sfence
      val head_serial_commit = head_flush_on_commit && !head_fence_req
      val head_fence_done = head_fence_req && io.fence_done
      val head_next_pc = head_entry.pc + Mux(head_entry.is_rvc, 2.U(ssParams.vaddrBitsExtended.W), 4.U(ssParams.vaddrBitsExtended.W))
      val local_redirect_valid = head_exception || interrupt_take || head_trap_return || head_serial_commit || head_fence_done || wfi_resume

      io.trap.valid := head_exception || interrupt_take
      io.trap.bits.exception := head_exception
      io.trap.bits.interrupt := interrupt_take
      io.trap.bits.cause := Mux(interrupt_take, io.interrupt.bits.cause, head_entry.exception_vec)
      io.trap.bits.trap_pc := head_entry.pc
      io.trap.bits.trap_inst := head_entry.instr
      io.trap.bits.trap_value := Mux(interrupt_take, 0.U, head_entry.trap_value)
      io.trap_return := head_trap_return
      io.trap_return_mode := Mux(isSretInst(head_entry.instr), PrivMode.S, PrivMode.M)
      io.fence_req.valid := head_fence_req
      io.fence_req.bits.is_fence := head_fence
      io.fence_req.bits.is_fence_i := head_fence_i
      io.fence_req.bits.is_sfence := head_sfence
      io.fence_req.bits.sfence := head_entry.sfence.bits

      io.local_redirect.valid := local_redirect_valid
      io.local_redirect.bits.ftq_ptr := head_entry.ftq_ptr
      io.local_redirect.bits.mispredict := false.B
      io.local_redirect.bits.taken := true.B
      io.local_redirect.bits.cfi_type := CFI_X
      io.local_redirect.bits.uop := 0.U.asTypeOf(new MicroOp)
      io.local_redirect.bits.cfi_idx := head_entry.cfi_idx
      io.local_redirect.bits.target := Mux(head_exception || interrupt_take, io.trap_target, Mux(head_trap_return, io.trap_return_target, head_next_pc))
      io.local_redirect.bits.rob_ptr := deq_ptr
      io.local_redirect.bits.ldq_ptr := head_entry.ldq_ptr
      io.local_redirect.bits.stq_ptr := head_entry.stq_ptr
      io.local_redirect.bits.flush_itself := head_exception || interrupt_take

      // rob 提交逻辑
      // 3.1 扫描逻辑: 从 deqPtr 开始，找出连续 N 个 "executed=true" 的指令
      val can_commit_vec = Wire(Vec(ssParams.commitWidth, Bool()))
      // val commitMask   = Wire(Vec(ssParams.commitWidth, Bool()))

      // 异常阻断逻辑: 如果某条指令发生异常，它自己可以被标记为"处理中"，但它后面的指令不能提交
      // 这里简化为：一旦遇到异常，当周期只提交异常指令本身（或不提交，转入 Trap 状态机）

      for (i <- 0 until ssParams.commitWidth) {
        val idx = deq_ptr + i.U
        // 检查: 1. 指针范围内有有效指令 2. 该指令已执行完 3. 之前没有遇到阻断
        val entry_exists = i.U <  distanceBetween(enq_ptr,deq_ptr)
        val entry_exception = rob_mem(idx.value).exception
        val entry_trap_return = isTrapReturnInst(rob_mem(idx.value).instr)
        val entry_flush_on_commit = rob_mem(idx.value).flush_on_commit
        val special_head_commit = i.U === 0.U && (head_trap_return || head_serial_commit || head_fence_done || wfi_resume)
        val redirect = io.redirect.valid || state === s_walk || (io.local_redirect.valid && !special_head_commit)

        dontTouch(entry_exists)
        dontTouch(can_commit_vec)

        // 基本提交条件: 这一项是 Valid 的 且 已执行完毕 (Executed)
        can_commit_vec(i) := Mux(special_head_commit,
          true.B,
          entry_exists &&
            rob_mem(idx.value).valid &&
            rob_mem(idx.value).executed &&
            !entry_exception &&
            !entry_trap_return &&
            !entry_flush_on_commit &&
            !(i.U === 0.U && head_wfi) &&
            !redirect
        )
      }


      // 生成掩码: 必须连续提交，比如 (1, 1, 0, 1) -> (1, 1, 0, 0)
      // 只要前面有一个不能提交，后面的都不能提交
  val commit_mask = VecInit(can_commit_vec.toSeq.scanLeft(true.B)(_ && _).tail)

  dontTouch(commit_mask)
  dontTouch(io.commit)


  io.commit <> DontCare

  // 3.2 异常检测与 Flush
  // 检查当前提交窗口内是否有异常。如果有，通常只提交到异常指令的前一条，
  // 或者提交异常指令并触发 Flush。
  val exception_detected = WireInit(false.B)
  val flush_target_pc     = WireInit(0.U)

  // 3.3 输出 Commit 信号 & 更新 ROB 状态
  val commit_count = PopCount(commit_mask)

  // Passive ROB-head attribution. A head that is present, valid and not
  // executed is classified by its decoded FU; the classes are mutually
  // exclusive through the final other bucket. head_executed separates
  // execution latency from commit/serialization latency.
  val head_present_for_perf = enq_ptr =/= deq_ptr
  val head_active_for_perf = head_present_for_perf && state === s_idle && !io.redirect.valid && head_entry.valid
  val head_wait_execute = head_active_for_perf && !head_entry.executed
  val head_wait_load = head_wait_execute && head_entry.uses_ldq
  val head_wait_store = head_wait_execute && !head_entry.uses_ldq && head_entry.uses_stq
  val head_wait_mgu = head_wait_execute && !head_entry.uses_ldq && !head_entry.uses_stq &&
    (head_entry.fu_code(FC_MUL) || head_entry.fu_code(FC_DIV))
  val head_wait_bru = head_wait_execute && !head_entry.uses_ldq && !head_entry.uses_stq &&
    !head_wait_mgu && head_entry.fu_code(FC_BRU)
  val head_wait_csr = head_wait_execute && !head_entry.uses_ldq && !head_entry.uses_stq &&
    !head_wait_mgu && !head_wait_bru && head_entry.fu_code(FC_CSR)
  val head_wait_alu = head_wait_execute && !head_entry.uses_ldq && !head_entry.uses_stq &&
    !head_wait_mgu && !head_wait_bru && !head_wait_csr && head_entry.fu_code(FC_ALU)
  val head_wait_other = head_wait_execute && !head_wait_load && !head_wait_store &&
    !head_wait_mgu && !head_wait_bru && !head_wait_csr && !head_wait_alu
  val head_invalid_for_perf = head_present_for_perf && state === s_idle && !io.redirect.valid && !head_entry.valid
  val head_executed_for_perf = head_active_for_perf && head_entry.executed
  val head_commit_for_perf = commit_mask(0)

  // Update instruction counter with number of committed instructions
  instr_cnt := instr_cnt + commit_count

  val commit_ptr = Mux(state === s_walk,walk_ptr,deq_ptr)

  for (i <- 0 until ssParams.commitWidth) {
    val idx = commit_ptr + i.U

    // 输出给 Arch State / RCU
    io.commit(i).valid     := Mux(state === s_walk,idx <= walk_target,commit_mask(i))
    io.commit(i).is_walk   := state === s_walk
    io.commit(i).rf_wen     := rob_mem(idx.value).rf_wen // 写 0 寄存器无效
    io.commit(i).old_pdest  := rob_mem(idx.value).old_pdst
    io.commit(i).pdest     := rob_mem(idx.value).pdst // 有些设计需要这个释放 PRF
    io.commit(i).exception := rob_mem(idx.value).exception

    // Additional commit fields
    io.commit(i).rob_ptr    := idx
    io.commit(i).pc        := rob_mem(idx.value).pc
    io.commit(i).inst      := rob_mem(idx.value).instr
    io.commit(i).ldest     := rob_mem(idx.value).ldst
    io.commit(i).exception_vec := rob_mem(idx.value).exception_vec

    // Difftest fields
    io.commit(i).is_rvc     := rob_mem(idx.value).is_rvc
    io.commit(i).is_mmio    := rob_mem(idx.value).is_mmio

    io.commit(i).ftq_ptr    := rob_mem(idx.value).ftq_ptr

    io.commit(i).lq_idx := rob_mem(idx.value).ldq_ptr.value
    io.commit(i).stq_idx := rob_mem(idx.value).stq_ptr.value

    io.commit(i).uses_ldq := rob_mem(idx.value).uses_ldq
    io.commit(i).uses_stq := rob_mem(idx.value).uses_stq

    io.commit(i).is_br := rob_mem(idx.value).is_br
    io.commit(i).has_snapshot := rob_mem(idx.value).has_snapshot
    io.commit(i).cfi_type := rob_mem(idx.value).cfi_type
    io.commit(i).actual_taken := rob_mem(idx.value).actual_taken
    io.commit(i).actual_target := rob_mem(idx.value).actual_target
    io.commit(i).cfi_idx := rob_mem(idx.value).cfi_idx
    io.commit(i).resolved := rob_mem(idx.value).resolved

    io.commit(i).is_walk := state === s_walk

    // 如果当前这条指令要提交，且它有异常
    when (state =/= s_walk && commit_mask(i) && rob_mem(idx.value).exception) {
      exception_detected := true.B
      flush_target_pc     := rob_mem(idx.value).pc // 或者是异常处理入口
    }

    // 提交后清除 ROB (可选，或者直接移动指针覆盖)
    when (state =/= s_walk && commit_mask(i)) {
      rob_mem(idx.value).valid := false.B
    }
  }


  // Walk 完成条件：walkPtr 已经到达 walkTarget
  val walk_done = walk_ptr >= walk_target
  val redirect_has_snapshot = io.redirect.valid && io.snapshot_resp.valid &&
    io.snapshot_resp.rob_ptr === io.redirect.bits.rob_ptr
  val redirect_uses_exact_snapshot = redirect_has_snapshot && io.snapshot_resp.exact_match
  val redirect_uses_older_snapshot = redirect_has_snapshot && !io.snapshot_resp.exact_match
  val redirect_falls_back_to_walk = io.redirect.valid && !redirect_uses_exact_snapshot
  val redirect_walk_start = Mux(
    redirect_has_snapshot,
    io.snapshot_resp.checkpoint_ptr + 1.U,
    deq_ptr
  )
  superscalar.perf.PerformanceAnalysis.observe("rob_recovery", Seq(
    "exact_snapshot_redirects" -> redirect_uses_exact_snapshot.asUInt,
    "older_snapshot_redirects" -> redirect_uses_older_snapshot.asUInt,
    "no_snapshot_redirects" -> (io.redirect.valid && !redirect_has_snapshot).asUInt,
    "walk_redirects" -> redirect_falls_back_to_walk.asUInt,
    "walk_starts" -> (state === s_idle && redirect_falls_back_to_walk && !local_redirect_valid).asUInt,
    "walk_restarts" -> (state === s_walk && redirect_falls_back_to_walk).asUInt,
    "walk_stopped_by_exact_snapshot" -> (state === s_walk && redirect_uses_exact_snapshot).asUInt,
    "walk_cycles" -> (state === s_walk).asUInt,
    "walk_instructions" -> PopCount(io.commit.map(c => c.valid && c.is_walk)),
    "walk_completes" -> (state === s_walk && walk_done).asUInt,
    "head_wait_execute_cycles" -> head_wait_execute.asUInt,
    "head_wait_load_cycles" -> head_wait_load.asUInt,
    "head_wait_store_cycles" -> head_wait_store.asUInt,
    "head_wait_mgu_cycles" -> head_wait_mgu.asUInt,
    "head_wait_bru_cycles" -> head_wait_bru.asUInt,
    "head_wait_csr_cycles" -> head_wait_csr.asUInt,
    "head_wait_alu_cycles" -> head_wait_alu.asUInt,
    "head_wait_other_cycles" -> head_wait_other.asUInt,
    "head_invalid_cycles" -> head_invalid_for_perf.asUInt,
    "head_executed_cycles" -> head_executed_for_perf.asUInt,
    "head_commit_cycles" -> head_commit_for_perf.asUInt,
    "head_redirect_blocked_cycles" -> (head_present_for_perf && io.redirect.valid).asUInt,
    "head_walk_cycles" -> (state === s_walk).asUInt
  ))
  val dispatched_unique = io.from_dispatch.map(x => x.valid && x.bits.is_unique).reduce(_ || _)
  val dispatched_block_younger = io.from_dispatch.map(x => x.valid && x.bits.block_younger).reduce(_ || _)


  // Walk 状态机转换
  switch (state) {
    is (s_idle) {
      when (local_redirect_valid) {
        state := s_idle
      } .elsewhen (io.redirect.valid) {
        when (redirect_uses_exact_snapshot) {
          state := s_idle
        } .otherwise {
          state := s_walk
          walk_ptr := redirect_walk_start
          walk_target := Mux(io.redirect.bits.flush_itself,io.redirect.bits.rob_ptr - 1.U ,io.redirect.bits.rob_ptr )  // 保存 walk 开始时的 enqPtr 作为目标
        }
      } .elsewhen (dispatched_block_younger) {
        state := s_wait_till_empty
      }
    }
    is (s_wait_till_empty) {
      when (local_redirect_valid || rob_empty) {
        state := s_idle
      }
    }
    is (s_walk) {
      // 如果 walk 过程中又有新的 redirect，重新开始 walk
      when (io.redirect.valid) {
        when (redirect_uses_exact_snapshot) {
          state := s_idle
        }.otherwise {
          walk_ptr := redirect_walk_start
          walk_target := Mux(io.redirect.bits.flush_itself,io.redirect.bits.rob_ptr - 1.U ,io.redirect.bits.rob_ptr )  // 保存 walk 开始时的 enqPtr 作为目标
        }
      } .elsewhen (walk_done) {
        state := s_idle
      } .otherwise {
        walk_ptr := walk_ptr + ssParams.commitWidth.U
      }
    }
  }

  // ========== 分支预测错误检测和处理 ==========
  // 回退 ROB 指针：在 walk 完成时更新 enqPtr
  when (local_redirect_valid) {
    enq_ptr := deq_ptr + commit_count
    when (io.local_redirect.bits.flush_itself) {
      rob_mem(deq_ptr.value).valid := false.B
    }
  } .elsewhen (io.redirect.valid) {
    val target = Mux(io.redirect.bits.flush_itself,
                    io.redirect.bits.rob_ptr - 1.U,
                    io.redirect.bits.rob_ptr)
    enq_ptr := target + 1.U
  } .otherwise {
    // 正常更新入队指针（只有在 idle 状态且没有 redirect 时）
    when (state =/= s_walk && !io.redirect.valid) {
      enq_ptr := next_enq_ptr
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
  when (!head_exception) {
    deq_ptr := deq_ptr + commit_count
  }

  // }

  // ========== Difftest Integration ==========
  // Create DiffInstrCommit probes for each commit port
  for (i <- 0 until ssParams.commitWidth) {
    val diff_instr_commit = DifftestModule(new DiffInstrCommit(ssParams.numPregs),delay = 2)
    diff_instr_commit.valid := io.commit(i).valid && io.commit(i).is_walk === false.B
    diff_instr_commit.pc := sextVAddrTo64(io.commit(i).pc)
    diff_instr_commit.instr := io.commit(i).inst
    diff_instr_commit.skip := io.commit(i).is_mmio
    diff_instr_commit.isRVC := io.commit(i).is_rvc
    diff_instr_commit.rfwen := io.commit(i).rf_wen
    diff_instr_commit.wdest := io.commit(i).ldest
    diff_instr_commit.wpdest := io.commit(i).pdest
    diff_instr_commit.robIdx := io.commit(i).rob_ptr.value

    // Core ID and index for multi-core systems
    diff_instr_commit.coreid := 0.U  // Single core system
    diff_instr_commit.index := i.U   // Commit port index

    // Fields not currently used but required by interface
    diff_instr_commit.fpwen := false.B
    diff_instr_commit.vecwen := false.B
    diff_instr_commit.v0wen := false.B
    diff_instr_commit.otherwpdest := DontCare
    diff_instr_commit.otherV0Wen := DontCare
    diff_instr_commit.lqIdx := io.commit(i).lq_idx
    diff_instr_commit.sqIdx := io.commit(i).stq_idx
    diff_instr_commit.isLoad := io.commit(i).uses_ldq  // TODO: Set based on instruction type
    diff_instr_commit.isStore := io.commit(i).uses_stq  // TODO: Set based on instruction type
    diff_instr_commit.nFused := 0.U
    diff_instr_commit.special := 0.U

    if (ssParams.enableDifftest) {
      io.commit_reg_read.get(i).addr := io.commit(i).pdest
      // RF read takes one cycle; the probe adds one more to match the
      // two-cycle DiffInstrCommit delay. Capture data per lane before batching.
      val diff_commit_data = DifftestModule(new DiffCommitData, delay = 1)
      diff_commit_data.coreid := 0.U
      diff_commit_data.index := i.U
      diff_commit_data.valid := RegNext(
        io.commit(i).valid && !io.commit(i).is_walk && io.commit(i).rf_wen, false.B)
      diff_commit_data.data := io.commit_reg_read.get(i).data
    }
  }

  // ========== Architectural Register State Export ==========
  // Export architectural register state when any instruction commits
  val any_commit = io.commit.map(_.valid).reduce(_ || _)

  // Read all 32 architectural registers through rename map
  for (i <- 0 until 32) {
    io.arch_reg_read(i).addr := io.arch_reg_map(i)
  }

  val diff_arch_int_reg_state = DifftestModule(new DiffArchIntRegState)
  diff_arch_int_reg_state.coreid := 0.U  // Single core system


  diff_arch_int_reg_state.value(0) := 0.U
  for (i <- 1 until 32) {
    diff_arch_int_reg_state.value(i) := io.arch_reg_read(i).data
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

  val diff_arch_event = DifftestModule(new DiffArchEvent, delay = 2, dontCare = false)
  diff_arch_event.coreid := 0.U  // Single core system


  diff_arch_event.valid := head_exception || interrupt_take

  when (head_exception || interrupt_take) {
    diff_arch_event.exception := head_entry.exception_vec
    diff_arch_event.exceptionPC := head_entry.exception_pc
    diff_arch_event.exceptionInst := head_entry.instr
  } .otherwise {
    diff_arch_event.exception := 0.U
    diff_arch_event.exceptionPC := 0.U
    diff_arch_event.exceptionInst := 0.U
  }

  diff_arch_event.interrupt := Mux(interrupt_take, io.interrupt.bits.cause(31, 0), 0.U)
  when (interrupt_take) {
    diff_arch_event.exception := 0.U
  }

  // Additional fields for advanced interrupt handling (not yet used)
  diff_arch_event.hasNMI := false.B
  diff_arch_event.virtualInterruptIsHvictlInject := false.B
  diff_arch_event.irToHS := false.B
  diff_arch_event.irToVS := false.B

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
  val diff_trap_event = DifftestModule(new DiffTrapEvent, delay = 0, dontCare = false)
  diff_trap_event.coreid := 0.U  // Single core system

  // Detect if any committing instruction is a trap instruction (ecall/ebreak)
  val trap_commit = Wire(Bool())
  val trap_idx = Wire(UInt(log2Ceil(ssParams.commitWidth).W))
  val trap_pc = Wire(UInt(64.W))
  val trap_inst = Wire(UInt(32.W))

  // Collect trap flags
  val trap_flags = Wire(Vec(ssParams.commitWidth, Bool()))
  for (i <- 0 until ssParams.commitWidth) {
    val idx = deq_ptr + i.U
    trap_flags(i) := commit_mask(i) && isTrapInst(rob_mem(idx.value).instr)
  }

  // Use priority encoder to find the first trap instruction
  trap_commit := trap_flags.reduce(_ || _)
  trap_idx := PriorityEncoder(trap_flags)

  // Get the trap information for the first trap instruction
  val first_trap_ptr = deq_ptr + trap_idx
  trap_pc := sextVAddrTo64(rob_mem(first_trap_ptr.value).pc)
  trap_inst := rob_mem(first_trap_ptr.value).instr

  // Connect trap event to DiffTrapEvent probe
  diff_trap_event.hasTrap := trap_commit
  diff_trap_event.cycleCnt := cycle_cnt
  diff_trap_event.instrCnt := instr_cnt
  diff_trap_event.hasWFI := head_wfi
  diff_trap_event.pc := trap_pc

  // Extract exit code from register a0 (x10)
  // When a trap instruction commits, read the value of a0 from the architectural register file
  // a0 is logical register 10, so we need to read archRegRead(10).data
  diff_trap_event.code := Mux(trap_commit, io.arch_reg_read(10).data, 0.U)

}



