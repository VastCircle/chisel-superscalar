package superscalar.backend.issue

import chisel3._
import chisel3.util._
import org.chipsalliance.cde.config.Parameters
import superscalar.common._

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

  // Resolve enqueue-cycle wakeups before the dispatch payload mux. A new
  // resident entry must not miss a writeback that occurs on its enqueue edge.
  val dispatchUops = VecInit(io.FromDispatch.map { in =>
    val uop = WireInit(in.bits)
    uop.prs1_ready := in.bits.prs1_ready || wakeup(in.bits.prs1)
    uop.prs2_ready := in.bits.prs2_ready || wakeup(in.bits.prs2)
    uop.prs3_ready := in.bits.prs3_ready || wakeup(in.bits.prs3)
    uop
  })

  for ((entry, idx) <- Entries.zipWithIndex) {
    val uop = entry.uop
    agenReady(idx) := entry.valid && uop.uses_stq && uop.fu_code(FC_AGEN) &&
      !entry.iw_issued_partial_agen && uop.prs1_ready
    dgenReady(idx) := entry.valid && uop.uses_stq && uop.fu_code(FC_DGEN) &&
      !entry.iw_issued_partial_dgen && uop.prs2_ready
    val allReady = uop.prs1_ready && uop.prs2_ready && (uop.prs3_ready || !params.isFp.B)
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
      entry.uop.prs1_ready := uop.prs1_ready || wakeup(uop.prs1)
      entry.uop.prs2_ready := uop.prs2_ready || wakeup(uop.prs2)
      entry.uop.prs3_ready := uop.prs3_ready || wakeup(uop.prs3)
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
    io.toDataPath(port).bits := Mux1H(grant, Entries.map(_.uop))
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
