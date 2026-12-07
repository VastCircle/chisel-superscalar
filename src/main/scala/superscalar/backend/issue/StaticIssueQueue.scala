package superscalar.backend.issue

import chisel3._
import chisel3.util._
import org.chipsalliance.cde.config.Parameters
import superscalar.common._
import superscalar.backend.rob.RobPtr

class StaticIssueQueueIO(params: IssueParams)(implicit p: Parameters) extends IssueQueueIO(params) {
  private val robPtrWidth = log2Ceil(ssParams.robSize) + 1
  private val pregWidth = log2Ceil(ssParams.numPregs)
  val debug = Output(new IssueQueueDebugSignals(
    params.numEntries,
    params.issueWidth,
    robPtrWidth,
    pregWidth
  ))
}

/** Fixed payload slots with age-ordered issue. No resident uop is relocated.
  *
  * Dispatch uses only slots that were invalid at the start of the cycle, as
  * does the collapsing queue's capacity interface. Issue selection does not
  * depend on downstream ready. The IssueQueue -> DataPath latency is unchanged.
  */
class StaticIssueQueue(params: IssueParams)(implicit p: Parameters) extends SSModule {
  val io = IO(new StaticIssueQueueIO(params))

  require(params.numEntries > 0, "issue queue must have at least one entry")
  require(params.dispatchWidth > 0, "dispatch width must be positive")
  require(params.issueWidth > 0, "issue width must be positive")

  private val depth = params.numEntries
  val Entries = RegInit(VecInit(Seq.fill(depth)(0.U.asTypeOf(new IssueSlot))))
  val validMask = VecInit(Entries.map(_.valid)).asUInt
  val freeMask = ~validMask
  val validCount = PopCount(validMask)
  io.empty := !validMask.orR
  io.full := validMask.andR
  io.toDispatch := depth.U - validCount

  // Match each valid dispatch lane's rank to a free physical slot's rank.
  // Independent PopCounts avoid a depth-entry serial allocation chain. Slots
  // allocated in one cycle have the same age order as their physical indices.
  val dispatchValids = io.FromDispatch.map(_.valid)
  val dispatchRanks = (0 until params.dispatchWidth).map { lane =>
    if (lane == 0) 0.U else PopCount(dispatchValids.take(lane))
  }
  val enqSelect = VecInit((0 until depth).map { slot =>
    val freeRank = if (slot == 0) 0.U else PopCount(freeMask(slot - 1, 0))
    VecInit((0 until params.dispatchWidth).map { lane =>
      freeMask(slot) && dispatchValids(lane) && freeRank === dispatchRanks(lane)
    })
  })
  val slotEnq = VecInit(enqSelect.map(_.asUInt.orR))
  assert(PopCount(dispatchValids) <= io.toDispatch, "dispatch exceeds issue queue capacity")

  // Store only the upper triangle: older(i,j) means i entered before j.
  // Invalid slots are excluded by the request mask, so issue/flush need not
  // update the matrix. Reusing a slot updates all of its age relationships.
  val age = (for (i <- 0 until depth; j <- i + 1 until depth) yield {
    val bit = RegInit(false.B).suggestName(s"age_${i}_${j}")
    when(slotEnq(j)) {
      // Includes two new entries: lower-index allocations use older lanes.
      bit := true.B
    }.elsewhen(slotEnq(i)) {
      bit := false.B
    }
    (i, j) -> bit
  }).toMap

  def older(i: Int, j: Int): Bool = {
    if (i == j) true.B
    else if (i < j) age((i, j))
    else !age((j, i))
  }

  def oldestReadyOH(request: UInt): UInt = {
    VecInit((0 until depth).map { i =>
      val noOlderRequest = VecInit((0 until depth).map { j =>
        !request(j) || older(i, j)
      }).asUInt.andR
      request(i) && noOlderRequest
    }).asUInt
  }

  val entryIssued = Wire(Vec(depth, Bool()))
  val issuedAgen = Wire(Vec(depth, Bool()))
  val issuedDgen = Wire(Vec(depth, Bool()))
  val issueReady = Wire(Vec(depth, Bool()))
  val agenReady = Wire(Vec(depth, Bool()))
  val dgenReady = Wire(Vec(depth, Bool()))
  val entryFlushed = VecInit(Entries.map(_.uop.rob_ptr.needFlush(io.redirect)))

  def wakeup(prs: UInt): Bool = io.FromWriteBack.map { wb =>
    wb.valid && wb.bits.pdest === prs
  }.reduce(_ || _)

  def fastWakeup(prs: UInt): (Bool, UInt, RobPtr) = {
    val hits = io.FromFastWakeup.map { wakeup =>
      wakeup.valid && wakeup.bits.pdest === prs && prs =/= 0.U &&
        !wakeup.bits.robPtr.needFlush(io.redirect)
    }
    val hit = hits.reduce(_ || _)
    val producerId = Mux(hit,
      PriorityMux(hits, io.FromFastWakeup.map(_.bits.producerId)), 0.U)
    val producerRobPtr = Wire(new RobPtr)
    producerRobPtr := Mux1H(hits, io.FromFastWakeup.map(_.bits.robPtr))
    (hit, producerId, producerRobPtr)
  }

  def resolveWakeups(uop: MicroOp, includeWriteBack: Boolean): MicroOp = {
    val resolved = WireInit(uop)
    val wb1 = if (includeWriteBack) wakeup(uop.prs1) else false.B
    val wb2 = if (includeWriteBack) wakeup(uop.prs2) else false.B
    val wb3 = if (includeWriteBack) wakeup(uop.prs3) else false.B
    val (fast1, id1, rob1) = fastWakeup(uop.prs1)
    val (fast2, id2, rob2) = fastWakeup(uop.prs2)
    val (fast3, id3, rob3) = fastWakeup(uop.prs3)

    resolved.prs1_ready := uop.prs1_ready || wb1 || fast1
    resolved.prs2_ready := uop.prs2_ready || wb2 || fast2
    resolved.prs3_ready := uop.prs3_ready || wb3 || fast3

    when (wb1) {
      resolved.prs1_bypass_level := 0.U
      resolved.prs1_producer_id := 0.U
      resolved.prs1_producer_rob_ptr := 0.U.asTypeOf(new RobPtr)
    }.elsewhen (fast1 && !uop.prs1_ready) {
      resolved.prs1_bypass_level := 1.U
      resolved.prs1_producer_id := id1
      resolved.prs1_producer_rob_ptr := rob1
    }.elsewhen (uop.prs1_bypass_level === 1.U) {
      // If the dependent did not win issue in the first fast-wakeup cycle,
      // it now aligns with the retained second result stage.
      resolved.prs1_bypass_level := 2.U
    }

    when (wb2) {
      resolved.prs2_bypass_level := 0.U
      resolved.prs2_producer_id := 0.U
      resolved.prs2_producer_rob_ptr := 0.U.asTypeOf(new RobPtr)
    }.elsewhen (fast2 && !uop.prs2_ready) {
      resolved.prs2_bypass_level := 1.U
      resolved.prs2_producer_id := id2
      resolved.prs2_producer_rob_ptr := rob2
    }.elsewhen (uop.prs2_bypass_level === 1.U) {
      resolved.prs2_bypass_level := 2.U
    }

    when (wb3) {
      resolved.prs3_bypass_level := 0.U
      resolved.prs3_producer_id := 0.U
      resolved.prs3_producer_rob_ptr := 0.U.asTypeOf(new RobPtr)
    }.elsewhen (fast3 && !uop.prs3_ready) {
      resolved.prs3_bypass_level := 1.U
      resolved.prs3_producer_id := id3
      resolved.prs3_producer_rob_ptr := rob3
    }.elsewhen (uop.prs3_bypass_level === 1.U) {
      resolved.prs3_bypass_level := 2.U
    }
    resolved
  }

  // Resolve enqueue-cycle wakeups before the dispatch payload mux. A new
  // resident entry must not miss a writeback that occurs on its enqueue edge.
  val dispatchUops = VecInit(io.FromDispatch.map(in => resolveWakeups(in.bits, includeWriteBack = true)))
  // Fast wakeup may participate in this cycle's selection. Actual WB wakeup
  // only updates the resident ready state for the next cycle, preserving the
  // existing issue timing.
  val issueUops = VecInit(Entries.map(entry => resolveWakeups(entry.uop, includeWriteBack = false)))
  val updatedEntryUops = VecInit(Entries.map(entry => resolveWakeups(entry.uop, includeWriteBack = true)))

  for ((entry, idx) <- Entries.zipWithIndex) {
    val uop = entry.uop
    val issueUop = issueUops(idx)
    val updatedUop = updatedEntryUops(idx)
    agenReady(idx) := entry.valid && uop.uses_stq && uop.fu_code(FC_AGEN) &&
      !entry.iw_issued_partial_agen && issueUop.prs1_ready
    dgenReady(idx) := entry.valid && uop.uses_stq && uop.fu_code(FC_DGEN) &&
      !entry.iw_issued_partial_dgen && issueUop.prs2_ready
    val allReady = issueUop.prs1_ready && issueUop.prs2_ready &&
      (issueUop.prs3_ready || !params.isFp.B)
    issueReady(idx) := entry.valid && (allReady || agenReady(idx) || dgenReady(idx))

    val cancelAgen = io.FromDataPathFlush.map { f =>
      f.valid && f.bits.rob_ptr === uop.rob_ptr && f.bits.iw_issued_partial_agen
    }.reduce(_ || _)
    val cancelDgen = io.FromDataPathFlush.map { f =>
      f.valid && f.bits.rob_ptr === uop.rob_ptr && f.bits.iw_issued_partial_dgen
    }.reduce(_ || _)

    when(slotEnq(idx)) {
      val incoming = Mux1H(enqSelect(idx), dispatchUops)
      entry.valid := !incoming.rob_ptr.needFlush(io.redirect)
      entry.uop := incoming
      entry.iw_issued_partial_agen := false.B
      entry.iw_issued_partial_dgen := false.B
    }.otherwise {
      when(entryFlushed(idx) || entryIssued(idx)) {
        entry.valid := false.B
        entry.iw_issued_partial_agen := false.B
        entry.iw_issued_partial_dgen := false.B
      }.otherwise {
        entry.iw_issued_partial_agen :=
          (entry.iw_issued_partial_agen || issuedAgen(idx)) && !cancelAgen
        entry.iw_issued_partial_dgen :=
          (entry.iw_issued_partial_dgen || issuedDgen(idx)) && !cancelDgen
      }
      // All other payload fields hold their physical register until enqueue.
      entry.uop.prs1_ready := updatedUop.prs1_ready
      entry.uop.prs2_ready := updatedUop.prs2_ready
      entry.uop.prs3_ready := updatedUop.prs3_ready
      entry.uop.prs1_bypass_level := updatedUop.prs1_bypass_level
      entry.uop.prs2_bypass_level := updatedUop.prs2_bypass_level
      entry.uop.prs3_bypass_level := updatedUop.prs3_bypass_level
      entry.uop.prs1_producer_id := updatedUop.prs1_producer_id
      entry.uop.prs2_producer_id := updatedUop.prs2_producer_id
      entry.uop.prs3_producer_id := updatedUop.prs3_producer_id
      entry.uop.prs1_producer_rob_ptr := updatedUop.prs1_producer_rob_ptr
      entry.uop.prs2_producer_rob_ptr := updatedUop.prs2_producer_rob_ptr
      entry.uop.prs3_producer_rob_ptr := updatedUop.prs3_producer_rob_ptr
    }
  }

  def fuMatch(entry: IssueSlot, portMask: Vec[Bool]): Bool =
    (entry.uop.fu_code zip portMask).map { case (a, b) => a && b }.reduce(_ || _)

  val portMasks = VecInit((0 until params.issueWidth).map { port =>
    VecInit((0 until depth).map { idx =>
      issueReady(idx) && fuMatch(Entries(idx), io.FromDataPath(port))
    }).asUInt
  })
  val grantSeqRev = (0 until params.issueWidth).foldLeft(List.empty[(Int, UInt)]) {
    case (priorGrants, port) =>
      val conflictingGrants = priorGrants.map { case (priorPort, grant) =>
        if (params.iqType == IQ_INT) {
          val commonFu = (0 until FC_SZ).map { fu =>
            io.FromDataPath(port)(fu) && io.FromDataPath(priorPort)(fu)
          }.reduce(_ || _)
          grant & Fill(depth, commonFu)
        } else {
          // A store can name both AGEN and DGEN despite disjoint port masks.
          grant
        }
      }
      val claimed = if (conflictingGrants.isEmpty) 0.U(depth.W)
        else conflictingGrants.reduce(_ | _)
      (port, oldestReadyOH(portMasks(port) & ~claimed)) :: priorGrants
  }
  val grantsOH = VecInit(grantSeqRev.reverse.map(_._2))

  if (p(superscalar.perf.PerformanceAnalysisEnabledKey)) {
    import superscalar.perf._
    val scope = if (params.iqType == IQ_INT) "iq_int_detail" else if (params.iqType == IQ_MEM) "iq_mem_detail" else "iq_other_detail"
    val live = Entries.indices.map(i => Entries(i).valid && !entryFlushed(i))
    val selected = Entries.indices.map(i => grantsOH.map(_(i)).reduce(_ || _))
    val eligible = Entries.indices.map(i => portMasks.map(_(i)).reduce(_ || _))
    val accepted = Entries.indices.map(i => live(i) && (0 until params.issueWidth).map(port =>
      grantsOH(port)(i) && io.toDataPath(port).fire).reduce(_ || _))
    val stateNames = Seq("flush", "waiting_operands", "no_port", "not_selected", "downstream", "accepted")
    val states = Entries.indices.map { i => MuxCase(5.U(3.W), Seq(
      entryFlushed(i) -> 0.U, !issueReady(i) -> 1.U, !eligible(i) -> 2.U,
      !selected(i) -> 3.U, !accepted(i) -> 4.U)) }
    val readyEvents = Wire(Vec(depth, Valid(new PipelineObservation)))
    for (i <- Entries.indices) {
      readyEvents(i).valid := live(i) && issueReady(i)
      readyEvents(i).bits.robPtr := Entries(i).uop.rob_ptr
    }
    chisel3.util.experimental.BoringUtils.addSource(readyEvents, PipelinePerformance.readyName + params.iqType,
      disableDedup = true)
    val events = scala.collection.mutable.ArrayBuffer[(String, UInt)](
      "cycles" -> 1.U, "resident_entry_cycles" -> validCount)
    for ((name, id) <- stateNames.zipWithIndex) {
      events += s"${name}_entry_cycles" -> PopCount(Entries.indices.map(i => Entries(i).valid && states(i) === id.U))
    }
    for ((name, mask) <- Seq("resident" -> Entries.map(_.valid).toSeq,
      "ready" -> Entries.indices.map(i => live(i) && issueReady(i)), "accepted" -> accepted)) {
      val sample = Wire(Valid(UInt(log2Ceil(depth + 1).W)))
      sample.valid := true.B
      sample.bits := PopCount(mask)
      PerformanceAnalysis.histogram(s"hist_${scope}_$name", Seq(sample), 0 to depth)
    }
    for (cls <- Seq(0, 1, 2, 4)) {
      val matching = Entries.map(e => PipelinePerformance.fuClass(e.uop) === cls.U)
      val prefix = PipelinePerformance.classes(cls)
      events += s"${prefix}_resident_entry_cycles" -> PopCount(Entries.indices.map(i => live(i) && matching(i)))
      events += s"${prefix}_waiting_entry_cycles" -> PopCount(Entries.indices.map(i => live(i) && matching(i) && !issueReady(i)))
      events += s"${prefix}_ready_entry_cycles" -> PopCount(Entries.indices.map(i => live(i) && matching(i) && issueReady(i)))
      events += s"${prefix}_accepted" -> PopCount(Entries.indices.map(i => accepted(i) && matching(i)))
    }
    for ((name, readies, fires) <- Seq(("store_address", agenReady, issuedAgen), ("store_data", dgenReady, issuedDgen))) {
      events += s"${name}_ready_entry_cycles" -> PopCount(Entries.indices.map(i => live(i) && readies(i)))
      events += s"${name}_accepted" -> PopCount(fires)
    }
    for (src <- 0 until (if (params.isFp) 3 else 2)) {
      val ready = Entries.map(e => Seq(e.uop.prs1_ready, e.uop.prs2_ready, e.uop.prs3_ready)(src))
      val regs = Entries.map(e => Seq(e.uop.prs1, e.uop.prs2, e.uop.prs3)(src))
      val wb = regs.map(wakeup)
      val fast = regs.map(r => fastWakeup(r)._1)
      for ((kind, transitions) <- Seq(
        "wb" -> Entries.indices.map(i => live(i) && !ready(i) && wb(i)),
        "fast" -> Entries.indices.map(i => live(i) && !ready(i) && !wb(i) && fast(i)),
        "overlap" -> Entries.indices.map(i => live(i) && !ready(i) && wb(i) && fast(i)))) {
        events += s"src${src}_${kind}_wakeups" -> PopCount(transitions)
      }
    }
    PerformanceAnalysis.observe(scope, events.toSeq)
  }

  // Passive issue-port attribution. These counters intentionally observe the
  // existing candidate/grant/fire signals without changing arbitration. A
  // candidate may match multiple compatible ports; port candidate counts are
  // therefore demand counts, while grant/fire counts represent actual
  // selection and acceptance.
  val issuePerfScope = params.iqType match {
    case IQ_MEM => "issueq_mem"
    case IQ_INT => "issueq_int"
    case IQ_FP  => "issueq_fp"
    case _      => "issueq_other"
  }
  val issuePerfEvents = scala.collection.mutable.ArrayBuffer.empty[(String, UInt)]
  issuePerfEvents += "ready_entries_cycles" -> PopCount(issueReady).asUInt
  for (port <- 0 until params.issueWidth) {
    val candidate = portMasks(port).orR
    val grant = grantsOH(port).orR
    val fire = io.toDataPath(port).fire
    issuePerfEvents += s"p${port}_candidate_cycles" -> candidate.asUInt
    issuePerfEvents += s"p${port}_grant_cycles" -> grant.asUInt
    issuePerfEvents += s"p${port}_fire_cycles" -> fire.asUInt
    issuePerfEvents += s"p${port}_arbitration_blocked_cycles" -> (candidate && !grant).asUInt
    issuePerfEvents += s"p${port}_downstream_blocked_cycles" -> (grant && !io.toDataPath(port).ready).asUInt
  }
  val perfFuCodes = Seq(
    "alu" -> FC_ALU,
    "bru" -> FC_BRU,
    "csr" -> FC_CSR,
    "mgu" -> FC_MUL,
    "div" -> FC_DIV,
    "agen" -> FC_AGEN,
    "dgen" -> FC_DGEN
  )
  for ((name, fu) <- perfFuCodes) {
    val fuPortCandidates = VecInit((0 until params.issueWidth).map { port =>
      (0 until depth).map(idx => portMasks(port)(idx) && Entries(idx).uop.fu_code(fu)).reduce(_ || _)
    })
    val fuGrants = VecInit((0 until params.issueWidth).map { port =>
      (grantsOH(port) & VecInit(Entries.map(_.uop.fu_code(fu))).asUInt).orR
    })
    val fuFires = VecInit((0 until params.issueWidth).map { port =>
      io.toDataPath(port).fire &&
        io.toDataPath(port).bits.fu_code(fu)
    })
    issuePerfEvents += s"${name}_port_candidate_cycles" -> PopCount(fuPortCandidates).asUInt
    issuePerfEvents += s"${name}_grant_cycles" -> PopCount(fuGrants).asUInt
    issuePerfEvents += s"${name}_fire_cycles" -> PopCount(fuFires).asUInt
  }
  superscalar.perf.PerformanceAnalysis.observe(issuePerfScope, issuePerfEvents.toSeq)

  // Keep the DIV probe on the implementation used by the core. The oldest
  // resident DIV remains visible while its operands or divider port are
  // blocked, and the masks distinguish FU matching, eligibility, and grant.
  val divCandidates = VecInit(Entries.map(entry => entry.valid && entry.uop.fu_code(FC_DIV))).asUInt
  val divCandidateOH = oldestReadyOH(divCandidates)
  val divCandidateUop = Mux(divCandidateOH.orR,
    Mux1H(divCandidateOH, Entries.map(_.uop)), 0.U.asTypeOf(new MicroOp()))
  val divCandidateWakeup1 = Mux1H(divCandidateOH, Entries.map(entry => wakeup(entry.uop.prs1)))
  val divCandidateWakeup2 = Mux1H(divCandidateOH, Entries.map(entry => wakeup(entry.uop.prs2)))
  val divCandidatePortMatch = VecInit((0 until params.issueWidth).map { port =>
    (divCandidateOH & VecInit(Entries.map(entry => fuMatch(entry, io.FromDataPath(port)))).asUInt).orR
  }).asUInt
  val divCandidatePortEligible = VecInit((0 until params.issueWidth).map { port =>
    (divCandidateOH & portMasks(port)).orR
  }).asUInt

  io.debug.divCandidateValid := divCandidateOH.orR
  io.debug.divCandidateIndex := PriorityEncoder(divCandidateOH)
  io.debug.divCandidatePc := divCandidateUop.pc
  io.debug.divCandidateRobPtr := Cat(divCandidateUop.rob_ptr.flag, divCandidateUop.rob_ptr.value)
  io.debug.divCandidatePsrc1 := divCandidateUop.prs1
  io.debug.divCandidatePsrc2 := divCandidateUop.prs2
  io.debug.divCandidateFuMask := divCandidateUop.fu_code.asUInt
  io.debug.divCandidateSourceReady := Cat(divCandidateUop.prs2_ready, divCandidateUop.prs1_ready)
  io.debug.divCandidateWakeup := Cat(divCandidateWakeup2, divCandidateWakeup1)
  io.debug.divCandidateIssueReady := Mux1H(divCandidateOH, issueReady)
  io.debug.divCandidatePortMatch := divCandidatePortMatch
  io.debug.divCandidatePortEligible := divCandidatePortEligible
  io.debug.divCandidatePortMask := VecInit(grantsOH.map(grant => (grant & divCandidateOH).orR)).asUInt
  io.debug.portValid := VecInit(io.toDataPath.map(_.valid)).asUInt
  io.debug.portReady := VecInit(io.toDataPath.map(_.ready)).asUInt

  for (port <- 0 until params.issueWidth) {
    val grant = grantsOH(port)
    io.toDataPath(port).valid := grant.orR
    io.toDataPath(port).bits := Mux1H(grant, issueUops)
    io.toDataPath(port).bits.iw_issued_partial_agen := (grant & agenReady.asUInt).orR
    io.toDataPath(port).bits.iw_issued_partial_dgen := (grant & dgenReady.asUInt).orR
  }

  for (idx <- 0 until depth) {
    val accepted = (0 until params.issueWidth).map { port =>
      grantsOH(port)(idx) && io.toDataPath(port).fire
    }.reduce(_ || _) && !entryFlushed(idx)
    issuedAgen(idx) := accepted && agenReady(idx)
    issuedDgen(idx) := accepted && dgenReady(idx)
    val uop = Entries(idx).uop
    val agenDone = Entries(idx).iw_issued_partial_agen || issuedAgen(idx) || !uop.fu_code(FC_AGEN)
    val dgenDone = Entries(idx).iw_issued_partial_dgen || issuedDgen(idx) || !uop.fu_code(FC_DGEN)
    entryIssued(idx) := accepted && (!uop.uses_stq || (agenDone && dgenDone))
  }
}
