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
  val entries = RegInit(VecInit(Seq.fill(depth)(0.U.asTypeOf(new IssueSlot))))
  val valid_mask = VecInit(entries.map(_.valid)).asUInt
  val free_mask = ~valid_mask
  val valid_count = PopCount(valid_mask)

  io.empty := !valid_mask.orR
  io.full := valid_mask.andR
  io.free_entries := depth.U - valid_count

  // Match each valid dispatch lane's rank to a free physical slot's rank.
  // Independent PopCounts avoid a depth-entry serial allocation chain. Slots
  // allocated in one cycle have the same age order as their physical indices.
  val dispatch_valids = io.dis_uops.map(_.valid)
  val dispatch_ranks = (0 until params.dispatchWidth).map { lane =>
    if (lane == 0) 0.U else PopCount(dispatch_valids.take(lane))
  }

  val enq_select = VecInit((0 until depth).map { slot =>
    val free_rank = if (slot == 0) 0.U else PopCount(free_mask(slot - 1, 0))
    VecInit((0 until params.dispatchWidth).map { lane =>
      free_mask(slot) && dispatch_valids(lane) && free_rank === dispatch_ranks(lane)
    })
  })

  val slot_enq = VecInit(enq_select.map(_.asUInt.orR))
  assert(PopCount(dispatch_valids) <= io.free_entries, "dispatch exceeds issue queue capacity")

  // Store only the upper triangle: older(i,j) means i entered before j.
  // Invalid slots are excluded by the request mask, so issue/flush need not
  // update the matrix. Reusing a slot updates all of its age relationships.
  val age = (for (i <- 0 until depth; j <- i + 1 until depth) yield {
    val bit = RegInit(false.B).suggestName(s"age_${i}_${j}")
    when(slot_enq(j)) {
      // Includes two new entries: lower-index allocations use older lanes.
      bit := true.B
    }.elsewhen(slot_enq(i)) {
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
      val no_older_request = VecInit((0 until depth).map { j =>
        !request(j) || older(i, j)
      }).asUInt.andR
      request(i) && no_older_request
    }).asUInt
  }

  val entry_issued = Wire(Vec(depth, Bool()))
  val issued_agen = Wire(Vec(depth, Bool()))
  val issued_dgen = Wire(Vec(depth, Bool()))
  val issue_ready = Wire(Vec(depth, Bool()))
  val agen_ready = Wire(Vec(depth, Bool()))
  val dgen_ready = Wire(Vec(depth, Bool()))
  val entry_flushed = VecInit(entries.map(_.uop.rob_ptr.needFlush(io.redirect)))

  def wakeup(prs: UInt): Bool = io.wb_results.map { wb =>
    wb.valid && wb.bits.pdest === prs
  }.reduce(_ || _)

  def fastWakeup(prs: UInt): (Bool, UInt, RobPtr) = {
    val hits = io.fast_wakeup.map { wakeup =>
      wakeup.valid && wakeup.bits.pdest === prs && prs =/= 0.U &&
        !wakeup.bits.rob_ptr.needFlush(io.redirect)
    }

    val hit = hits.reduce(_ || _)
    val producer_id = Mux(hit,
      PriorityMux(hits, io.fast_wakeup.map(_.bits.producer_id)), 0.U)
    val producer_rob_ptr = Wire(new RobPtr)

    producer_rob_ptr := Mux1H(hits, io.fast_wakeup.map(_.bits.rob_ptr))
    (hit, producer_id, producer_rob_ptr)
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
  val dispatch_uops = VecInit(io.dis_uops.map(in => resolveWakeups(in.bits, includeWriteBack = true)))

  // Fast wakeup may participate in this cycle's selection. Actual WB wakeup
  // only updates the resident ready state for the next cycle, preserving the
  // existing issue timing.
  val issue_uops = VecInit(entries.map(entry => resolveWakeups(entry.uop, includeWriteBack = false)))
  val updated_entry_uops = VecInit(entries.map(entry => resolveWakeups(entry.uop, includeWriteBack = true)))

  for ((entry, idx) <- entries.zipWithIndex) {
    val uop = entry.uop
    val issue_uop = issue_uops(idx)
    val updated_uop = updated_entry_uops(idx)

    agen_ready(idx) := entry.valid && uop.uses_stq && uop.fu_code(FC_AGEN) &&
      !entry.iw_issued_partial_agen && issue_uop.prs1_ready
    dgen_ready(idx) := entry.valid && uop.uses_stq && uop.fu_code(FC_DGEN) &&
      !entry.iw_issued_partial_dgen && issue_uop.prs2_ready
    val all_ready = issue_uop.prs1_ready && issue_uop.prs2_ready &&
      (issue_uop.prs3_ready || !params.isFp.B)
    issue_ready(idx) := entry.valid && (all_ready || agen_ready(idx) || dgen_ready(idx))

    val cancel_agen = io.issue_kill.map { f =>
      f.valid && f.bits.rob_ptr === uop.rob_ptr && f.bits.iw_issued_partial_agen
    }.reduce(_ || _)
    val cancel_dgen = io.issue_kill.map { f =>
      f.valid && f.bits.rob_ptr === uop.rob_ptr && f.bits.iw_issued_partial_dgen
    }.reduce(_ || _)

    when(slot_enq(idx)) {
      val incoming = Mux1H(enq_select(idx), dispatch_uops)

      entry.valid := !incoming.rob_ptr.needFlush(io.redirect)
      entry.uop := incoming
      entry.iw_issued_partial_agen := false.B
      entry.iw_issued_partial_dgen := false.B
    }.otherwise {
      when(entry_flushed(idx) || entry_issued(idx)) {
        entry.valid := false.B
        entry.iw_issued_partial_agen := false.B
        entry.iw_issued_partial_dgen := false.B
      }.otherwise {
        entry.iw_issued_partial_agen :=
          (entry.iw_issued_partial_agen || issued_agen(idx)) && !cancel_agen
        entry.iw_issued_partial_dgen :=
          (entry.iw_issued_partial_dgen || issued_dgen(idx)) && !cancel_dgen
      }

      // All other payload fields hold their physical register until enqueue.
      entry.uop.prs1_ready := updated_uop.prs1_ready
      entry.uop.prs2_ready := updated_uop.prs2_ready
      entry.uop.prs3_ready := updated_uop.prs3_ready
      entry.uop.prs1_bypass_level := updated_uop.prs1_bypass_level
      entry.uop.prs2_bypass_level := updated_uop.prs2_bypass_level
      entry.uop.prs3_bypass_level := updated_uop.prs3_bypass_level
      entry.uop.prs1_producer_id := updated_uop.prs1_producer_id
      entry.uop.prs2_producer_id := updated_uop.prs2_producer_id
      entry.uop.prs3_producer_id := updated_uop.prs3_producer_id
      entry.uop.prs1_producer_rob_ptr := updated_uop.prs1_producer_rob_ptr
      entry.uop.prs2_producer_rob_ptr := updated_uop.prs2_producer_rob_ptr
      entry.uop.prs3_producer_rob_ptr := updated_uop.prs3_producer_rob_ptr
    }
  }

  def fuMatch(entry: IssueSlot, port_mask: Vec[Bool]): Bool =
    (entry.uop.fu_code zip port_mask).map { case (a, b) => a && b }.reduce(_ || _)

  val port_masks = VecInit((0 until params.issueWidth).map { port =>
    VecInit((0 until depth).map { idx =>
      issue_ready(idx) && fuMatch(entries(idx), io.fu_types(port))
    }).asUInt
  })

  val grant_seq_rev = (0 until params.issueWidth).foldLeft(List.empty[(Int, UInt)]) {
    case (prior_grants, port) =>
      val conflicting_grants = prior_grants.map { case (priorPort, grant) =>
        if (params.iqType == IQ_INT) {
          val common_fu = (0 until FC_SZ).map { fu =>
            io.fu_types(port)(fu) && io.fu_types(priorPort)(fu)
          }.reduce(_ || _)
          grant & Fill(depth, common_fu)
        } else {
          // A store can name both AGEN and DGEN despite disjoint port masks.
          grant
        }
      }

      val claimed = if (conflicting_grants.isEmpty) 0.U(depth.W)
        else conflicting_grants.reduce(_ | _)
      (port, oldestReadyOH(port_masks(port) & ~claimed)) :: prior_grants
  }

  val grants_oh = VecInit(grant_seq_rev.reverse.map(_._2))

  if (p(superscalar.perf.PerformanceAnalysisEnabledKey)) {
    import superscalar.perf._
    val scope =
      if (params.iqType == IQ_INT) "iq_int_detail"
      else if (params.iqType == IQ_MEM) "iq_mem_detail"
      else "iq_other_detail"
    val live = entries.indices.map(i => entries(i).valid && !entry_flushed(i))
    val selected = entries.indices.map(i => grants_oh.map(_(i)).reduce(_ || _))
    val eligible = entries.indices.map(i => port_masks.map(_(i)).reduce(_ || _))
    val accepted = entries.indices.map(i => live(i) && (0 until params.issueWidth).map(port =>
      grants_oh(port)(i) && io.iss_uops(port).fire).reduce(_ || _))

    // Classify resident entries by the first resource that blocks them.
    val stateNames = Seq("flush", "waiting_operands", "no_port", "not_selected", "downstream", "accepted")
    val states = entries.indices.map { i =>
      MuxCase(
        5.U(3.W),
        Seq(
          entry_flushed(i) -> 0.U,
          !issue_ready(i) -> 1.U,
          !eligible(i) -> 2.U,
          !selected(i) -> 3.U,
          !accepted(i) -> 4.U
        )
      )
    }

    val ready_events = Wire(Vec(depth, Valid(new PipelineObservation)))
    for (i <- entries.indices) {
      ready_events(i).valid := live(i) && issue_ready(i)
      ready_events(i).bits.rob_ptr := entries(i).uop.rob_ptr
    }
    chisel3.util.experimental.BoringUtils.addSource(ready_events, PipelinePerformance.readyName + params.iqType,
      disableDedup = true)

    val events = scala.collection.mutable.ArrayBuffer[(String, UInt)](
      "cycles" -> 1.U, "resident_entry_cycles" -> valid_count)
    for ((name, id) <- stateNames.zipWithIndex) {
      events += s"${name}_entry_cycles" -> PopCount(entries.indices.map(i => entries(i).valid && states(i) === id.U))
    }

    for ((name, mask) <- Seq("resident" -> entries.map(_.valid).toSeq,
      "ready" -> entries.indices.map(i => live(i) && issue_ready(i)), "accepted" -> accepted)) {
      val sample = Wire(Valid(UInt(log2Ceil(depth + 1).W)))

      sample.valid := true.B
      sample.bits := PopCount(mask)
      PerformanceAnalysis.histogram(s"hist_${scope}_$name", Seq(sample), 0 to depth)
    }

    for (cls <- Seq(0, 1, 2, 4)) {
      val matching = entries.map(e => PipelinePerformance.fuClass(e.uop) === cls.U)
      val prefix = PipelinePerformance.classes(cls)
      events += s"${prefix}_resident_entry_cycles" -> PopCount(entries.indices.map(i => live(i) && matching(i)))
      events += s"${prefix}_waiting_entry_cycles" -> PopCount(entries.indices.map(i => live(i) && matching(i) && !issue_ready(i)))
      events += s"${prefix}_ready_entry_cycles" -> PopCount(entries.indices.map(i => live(i) && matching(i) && issue_ready(i)))
      events += s"${prefix}_accepted" -> PopCount(entries.indices.map(i => accepted(i) && matching(i)))
    }

    for ((name, readies, fires) <- Seq(("store_address", agen_ready, issued_agen), ("store_data", dgen_ready, issued_dgen))) {
      events += s"${name}_ready_entry_cycles" -> PopCount(entries.indices.map(i => live(i) && readies(i)))
      events += s"${name}_accepted" -> PopCount(fires)
    }

    for (src <- 0 until (if (params.isFp) 3 else 2)) {
      val ready = entries.map(e => Seq(e.uop.prs1_ready, e.uop.prs2_ready, e.uop.prs3_ready)(src))
      val regs = entries.map(e => Seq(e.uop.prs1, e.uop.prs2, e.uop.prs3)(src))
      val wb = regs.map(wakeup)
      val fast = regs.map(r => fastWakeup(r)._1)
      for ((kind, transitions) <- Seq(
        "wb" -> entries.indices.map(i => live(i) && !ready(i) && wb(i)),
        "fast" -> entries.indices.map(i => live(i) && !ready(i) && !wb(i) && fast(i)),
        "overlap" -> entries.indices.map(i => live(i) && !ready(i) && wb(i) && fast(i)))) {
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

  val issue_perf_events = scala.collection.mutable.ArrayBuffer.empty[(String, UInt)]
  issue_perf_events += "ready_entries_cycles" -> PopCount(issue_ready).asUInt
  for (port <- 0 until params.issueWidth) {
    val candidate = port_masks(port).orR
    val grant = grants_oh(port).orR
    val fire = io.iss_uops(port).fire
    issue_perf_events += s"p${port}_candidate_cycles" -> candidate.asUInt
    issue_perf_events += s"p${port}_grant_cycles" -> grant.asUInt
    issue_perf_events += s"p${port}_fire_cycles" -> fire.asUInt
    issue_perf_events += s"p${port}_arbitration_blocked_cycles" -> (candidate && !grant).asUInt
    issue_perf_events += s"p${port}_downstream_blocked_cycles" -> (grant && !io.iss_uops(port).ready).asUInt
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
    val fu_port_candidates = VecInit((0 until params.issueWidth).map { port =>
      (0 until depth).map(idx => port_masks(port)(idx) && entries(idx).uop.fu_code(fu)).reduce(_ || _)
    })

    val fu_grants = VecInit((0 until params.issueWidth).map { port =>
      (grants_oh(port) & VecInit(entries.map(_.uop.fu_code(fu))).asUInt).orR
    })

    val fu_fires = VecInit((0 until params.issueWidth).map { port =>
      io.iss_uops(port).fire &&
        io.iss_uops(port).bits.fu_code(fu)
    })
    issue_perf_events += s"${name}_port_candidate_cycles" -> PopCount(fu_port_candidates).asUInt
    issue_perf_events += s"${name}_grant_cycles" -> PopCount(fu_grants).asUInt
    issue_perf_events += s"${name}_fire_cycles" -> PopCount(fu_fires).asUInt
  }
  superscalar.perf.PerformanceAnalysis.observe(issuePerfScope, issue_perf_events.toSeq)

  // Keep the DIV probe on the implementation used by the core. The oldest
  // resident DIV remains visible while its operands or divider port are
  // blocked, and the masks distinguish FU matching, eligibility, and grant.
  val div_candidates = VecInit(entries.map(entry => entry.valid && entry.uop.fu_code(FC_DIV))).asUInt
  val div_candidate_oh = oldestReadyOH(div_candidates)
  val div_candidate_uop = Mux(div_candidate_oh.orR,
    Mux1H(div_candidate_oh, entries.map(_.uop)), 0.U.asTypeOf(new MicroOp()))
  val div_candidate_wakeup1 = Mux1H(div_candidate_oh, entries.map(entry => wakeup(entry.uop.prs1)))
  val div_candidate_wakeup2 = Mux1H(div_candidate_oh, entries.map(entry => wakeup(entry.uop.prs2)))
  val div_candidate_port_match = VecInit((0 until params.issueWidth).map { port =>
    (div_candidate_oh & VecInit(entries.map(entry => fuMatch(entry, io.fu_types(port)))).asUInt).orR
  }).asUInt
  val div_candidate_port_eligible = VecInit((0 until params.issueWidth).map { port =>
    (div_candidate_oh & port_masks(port)).orR
  }).asUInt

  io.debug.div_candidate_valid := div_candidate_oh.orR
  io.debug.div_candidate_index := PriorityEncoder(div_candidate_oh)
  io.debug.div_candidate_pc := div_candidate_uop.pc
  io.debug.div_candidate_rob_ptr := Cat(div_candidate_uop.rob_ptr.flag, div_candidate_uop.rob_ptr.value)
  io.debug.div_candidate_psrc1 := div_candidate_uop.prs1
  io.debug.div_candidate_psrc2 := div_candidate_uop.prs2
  io.debug.div_candidate_fu_mask := div_candidate_uop.fu_code.asUInt
  io.debug.div_candidate_source_ready := Cat(div_candidate_uop.prs2_ready, div_candidate_uop.prs1_ready)
  io.debug.div_candidate_wakeup := Cat(div_candidate_wakeup2, div_candidate_wakeup1)
  io.debug.div_candidate_issue_ready := Mux1H(div_candidate_oh, issue_ready)
  io.debug.div_candidate_port_match := div_candidate_port_match
  io.debug.div_candidate_port_eligible := div_candidate_port_eligible
  io.debug.div_candidate_port_mask := VecInit(grants_oh.map(grant => (grant & div_candidate_oh).orR)).asUInt
  io.debug.port_valid := VecInit(io.iss_uops.map(_.valid)).asUInt
  io.debug.port_ready := VecInit(io.iss_uops.map(_.ready)).asUInt

  for (port <- 0 until params.issueWidth) {
    val grant = grants_oh(port)

    io.iss_uops(port).valid := grant.orR
    io.iss_uops(port).bits := Mux1H(grant, issue_uops)
    io.iss_uops(port).bits.iw_issued_partial_agen := (grant & agen_ready.asUInt).orR
    io.iss_uops(port).bits.iw_issued_partial_dgen := (grant & dgen_ready.asUInt).orR
  }

  for (idx <- 0 until depth) {
    val accepted = (0 until params.issueWidth).map { port =>
      grants_oh(port)(idx) && io.iss_uops(port).fire
    }.reduce(_ || _) && !entry_flushed(idx)
    issued_agen(idx) := accepted && agen_ready(idx)
    issued_dgen(idx) := accepted && dgen_ready(idx)
    val uop = entries(idx).uop
    val agen_done = entries(idx).iw_issued_partial_agen || issued_agen(idx) || !uop.fu_code(FC_AGEN)
    val dgen_done = entries(idx).iw_issued_partial_dgen || issued_dgen(idx) || !uop.fu_code(FC_DGEN)

    entry_issued(idx) := accepted && (!uop.uses_stq || (agen_done && dgen_done))
  }
}
