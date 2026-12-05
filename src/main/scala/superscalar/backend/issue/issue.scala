package superscalar.backend.issue

import chisel3._
import chisel3.util._
import org.chipsalliance.cde.config.Parameters
import superscalar.common._
import superscalar.backend.BackendParams
import superscalar.backend.BackendBundles._
import scala.math.max
import superscalar._

case class IssueParams(
  dispatchWidth: Int = 1,
  issueWidth: Int = 1,        // 发射宽度 = 执行单元数量（每个发射端口对应一个执行单元）
  numEntries: Int = 8,
  iqType: Int,
  isFp: Boolean = false,
  numReadPortsPerExu: Int = 2  // 每个执行单元需要的读端口数（ALU/MEM=2, FPU=3）
) {
  // 该发射队列总共需要的读端口数 = 执行单元数量 × 每个执行单元的读端口数
  def totalReadPorts: Int = issueWidth * numReadPortsPerExu
}


class IssueSlot(implicit p: Parameters) extends SSBundle {
  val valid = Bool() // 代表发射队列有效,这个是需要维护的
  val uop = new MicroOp() // 发射队列的微操作
  val iw_issued_partial_agen  = Bool() // 对于store 指令，是否已经发射过部分地址生成器
  val iw_issued_partial_dgen  = Bool() // 对于store 指令，
}

class IssueQueueIO(params: IssueParams)(implicit p: Parameters) extends SSBundle {
  private val backendParams = BackendParams()

  val FromDispatch = Vec(params.dispatchWidth, Flipped(Valid(new MicroOp)))
  val toDispatch = UInt((log2Ceil(params.numEntries) + 1).W)

  val toDataPath = Vec(params.issueWidth, Decoupled(new MicroOp))
  val FromDataPath = Input(Vec(params.issueWidth, Vec(FC_SZ, Bool()))) // 告知issue 队列Fu的类型
  // A uop accepted by an elastic IssueQueue->DataPath boundary can still be
  // killed before DataPath consumes it. Feed that resident uop back so a
  // store's partial AGEN/DGEN bookkeeping can be rolled back.
  val FromDataPathFlush = Flipped(Vec(params.issueWidth, Valid(new MicroOp)))

  val FromWriteBack = Flipped(Vec(ssParams.writebackWidth, Valid(new ExuOutBundle)))
  val FromFastWakeup = Flipped(Vec(backendParams.numAluExu, Valid(new FastWakeupMeta)))

  val redirect = Flipped(Valid(new RedirectBundle))

  // val flush = Input(Bool())
  // val flush_robIdx = Input(UInt(log2Ceil(ssParams.robSize).W))  // 导致 flush 的分支指令的 ROB 索引

  val empty = Output(Bool())
  val full = Output(Bool())

  // val occupancy = Output(UInt(log2Ceil(depth + 1).W))

}

// 目前先设计压缩式的发射队列
class IssueQueue(params: IssueParams)(implicit p: Parameters) extends SSModule {

  val io = IO(new IssueQueueIO(params))

  require(params.numEntries > 0, "issue queue must have at least one entry")
  require(params.dispatchWidth > 0, "dispatch width must be positive")
  require(params.issueWidth > 0, "issue width must be positive")

  private val depth = params.numEntries
  private val countWidth = log2Ceil(depth + 1)
  private val idxWidth = max(log2Ceil(depth), 1)
  private val enqCountWidth = log2Ceil(params.dispatchWidth + 1)


  // 每一个发射队列的表项
  val Entries = RegInit(VecInit(Seq.fill(depth)(0.U.asTypeOf(new IssueSlot()))))

  val entryIssued = Wire(Vec(depth, Bool()))

  val EntriesValid = PopCount(Entries.map(_.valid))

  // TODO : 这样valid 和 ready 的耦合度其实挺高的,对关键路径也是有影响的
  // io.FromDispatch.zipWithIndex.foreach {
  //   case (d,i) => d.ready :=  PopCount(io.FromDispatch.take(i+1).map(_.valid))  < depth.U - EntriesValid
  // }

  io.empty := EntriesValid === 0.U
  io.full := EntriesValid === depth.U

  io.toDispatch := depth.U -  EntriesValid

  // dontTouch(io.toDispatch)

  // 如果直接移到头的话只需要计算当前表项前面有多少个空位, 
  // 但是如果最多移动dispatch 的话 ，就要根据前面移动多少来判断，就是一条比较长的串行链

  // 计算当前表项需要往前移动多少
  // val move_distances = Wire(Vec(depth + ssParams.dispatchWidth, UInt(enqCountWidth.W)))

  // // 遍历每个发射队列表项，计算表项应该往前移动多少
  // (0 until (depth + ssParams.dispatchWidth)).foreach { i =>
  //   if (i == 0) {
  //     move_distances(i) := 0.U
  //   } else {
  //     when (!valid_maps(i - 1) && move_distances(i - 1) =/= ssParams.dispatchWidth.U) {
  //       move_distances(i) := move_distances(i - 1) + 1.U
  //     } .otherwise {
  //       move_distances(i) := move_distances(i - 1)
  //     }
  //   }
  // }

  // 计算出每一个发射队列表项需要移动的距离,这里移动的距离是没有考虑这个cycle 被issue 出去的指令的 ， 要是考虑的话路径会非常长

  // dontTouch(io.FromDispatch)

  // dontTouch(io.toDataPath) // 总的读取路径

  // 聚合 dispatch 入口与队列表项的 valid 位，方便统一处理
  val valid_maps = VecInit(Entries.map(_.valid) ++ io.FromDispatch.map(_.valid))
  val uop_maps = VecInit(Entries.map(_.uop) ++ io.FromDispatch.map(_.bits))


  // dontTouch(valid_maps)


  val move_distances = valid_maps.scanLeft(0.U.asTypeOf(UInt(enqCountWidth.W))) { (acc, v) =>
    Mux(!v && acc =/= params.dispatchWidth.U, acc + 1.U, acc)
  }


  // will_valids 需要计算本周期issue 出去的指令的


  // 外部压缩输入的valid
  val enq_valids = VecInit.fill(depth)(false.B)
  val enq_uops = VecInit.fill(depth)(0.U.asTypeOf(new MicroOp()))

  // 用来赋值移位之后的表项
  // val enq_entrys = VecInit(Seq.fill(depth)(0.U.asTypeOf(new IssueSlot())))

  // 这个是需要输入队列的valid 和 uops
  // val entry_next_enq_valids = VecInit.fill(depth)(false.B)
  // val entry_next_enq_uops = VecInit.fill(depth)(0.U.asTypeOf(new MicroOp()))

  // 没有经过移位的entry 在 writeback 之类后更新的结果
  val entry_next_enq = VecInit(Seq.fill(depth)(0.U.asTypeOf(new IssueSlot())))

  // 初始化为本来的表项
  val enq_entrys = WireInit(entry_next_enq)


  val fromDispatch = VecInit.fill(ssParams.dispatchWidth)(0.U.asTypeOf(new IssueSlot()))


  fromDispatch.zipWithIndex.foreach { case (entry, i) =>
    entry.valid := io.FromDispatch(i).valid
    entry.uop := io.FromDispatch(i).bits
    entry.iw_issued_partial_agen :=  false.B
    entry.iw_issued_partial_dgen :=  false.B
  }


  // val next_enq_valids = VecInit(entry_next_enq_valids ++ io.FromDispatch.map(_.valid))
  // val next_enq_uops = VecInit(entry_next_enq_uops ++ io.FromDispatch.map(_.bits))

  val next_enq_entrys = VecInit(entry_next_enq ++ fromDispatch)


  val clears = (0 until depth).map (move_distances(_) =/= 0.U)
  // 代表槽位i 需要进行移位置


  // 这里是不包含自己内部的处理的
  for (i <- 0 until depth) {
    for (j <- 1 to ssParams.dispatchWidth by 1) {
      when (move_distances(i + j) === j.U) {
        enq_entrys(i) := next_enq_entrys(i + j)
        // enq_valids(i) := next_enq_valids(i+j)
        // enq_uops(i) := next_enq_uops(i+j)
      }
    }
  }


  dontTouch(enq_valids)
  dontTouch(enq_uops)

  dontTouch(enq_entrys)

  val issuedAgen = VecInit(Seq.fill(depth)(false.B))
  val issuedDgen = VecInit(Seq.fill(depth)(false.B))

  val iss_readys  = Wire(Vec(depth, Bool()))
  val agen_readys = Wire(Vec(depth, Bool()))
  val dgen_readys = Wire(Vec(depth, Bool()))

  // 对于每个issue_entry , 需要维护是否是否发射的逻辑

  // 还少了一个逻辑，就是移位后原本槽位的valid应该是清空的
  // 哪些指令可以发射了
  Entries.zipWithIndex.foreach { case (entry, idx) => 


    val ps1_hit = io.FromWriteBack.map {i => i.bits.pdest === entry.uop.prs1 && i.valid}.reduce(_ || _).asBool
    val ps2_hit = io.FromWriteBack.map {i => i.bits.pdest === entry.uop.prs2 && i.valid}.reduce(_ || _).asBool
    val ps3_hit = io.FromWriteBack.map {i => i.bits.pdest === entry.uop.prs3 && i.valid}.reduce(_ || _).asBool

    val ps1_ready = entry.uop.prs1_ready 
    val ps2_ready = entry.uop.prs2_ready
    val ps3_ready = entry.uop.prs3_ready 
    // val iss_ready  = ps1_ready && ps2_ready && (ps3_ready && !params.isFp.B)

    val isStore = entry.uop.uses_stq
    val needAgen = entry.uop.fu_code(FC_AGEN) && !entry.iw_issued_partial_agen
    val needDgen = entry.uop.fu_code(FC_DGEN) && !entry.iw_issued_partial_dgen

    val agen_ready = isStore && needAgen && ps1_ready
    val dgen_ready = isStore && needDgen && ps2_ready
    val all_ready = ps1_ready && ps2_ready && (ps3_ready ||  !params.isFp.B)

     
    val iss_ready = all_ready || agen_ready || dgen_ready

    // when(io.flush) {
    //   entry.valid := false.B
    // }.elsewhen(enq_entrys(idx).valid) { // 移位过来的valid 信号
    //   entry := enq_entrys(idx)
    //   // entry.valid := true.B
    //   // entry.uop := enq_uops(idx)
    //   // 到这里有两种情况，一种是有移动过来的表项并且表项valid 为0 ,另一种就是原本的表项valid就是0
    // }.elsewhen(entryIssued(idx)) { // 被issue 出去了
    //   entry.valid := false.B
    //   entry.iw_issued_partial_agen := false.B
    //   entry.iw_issued_partial_dgen := false.B
    // }.elsewhen(clears(idx)) { // 表项要移位了 
    //   entry.valid := false.B
    //   entry.iw_issued_partial_agen := false.B 
    //   entry.iw_issued_partial_dgen := false.B

    // }.otherwise { // 这个表项没有移位的时候
    //   // entry.valid := next_enq_valids(idx) 
    //   // entry.uop := next_enq_uops(idx) 
    //   entry := entry_next_enq(idx)
    // }
    // Flush 逻辑：只清空比分支指令年轻的指令（rob_idx > flush_robIdx）

    entry := enq_entrys(idx)




    // next_enq_valid 在 转为 false 的时候会快一拍
    // 在拉高的时候并不会快一拍
    // 就是要保证不会被再一次issue 出去
    // 对于拉高，这一周期拉高的是dis过来的，或者本来就是高的，应该是没必要高的

    val entryRobIdx = entry.uop.rob_ptr
    dontTouch(entryRobIdx)
    val isYounger = entryRobIdx.needFlush(io.redirect) // rob_idx 更大表示更年轻
    when(io.redirect.valid && isYounger) {
      // 判断当前条目的 rob_idx 是否比分支指令年轻
        entry_next_enq(idx).valid := false.B
        entry_next_enq(idx).iw_issued_partial_agen := false.B
        entry_next_enq(idx).iw_issued_partial_dgen := false.B
    } .elsewhen(entry.valid && entryIssued(idx)) {
      // entry_next_enq_valids(idx) := false.B
      entry_next_enq(idx).valid := false.B
      entry_next_enq(idx).iw_issued_partial_agen := false.B
      entry_next_enq(idx).iw_issued_partial_dgen := false.B
    }.otherwise {
      // entry_next_enq_valids(idx) := entry.valid
      entry_next_enq(idx).valid := entry.valid
    }

    entry_next_enq(idx).uop := entry.uop
    entry_next_enq(idx).uop.prs1_ready := entry.uop.prs1_ready || ps1_hit
    entry_next_enq(idx).uop.prs2_ready := entry.uop.prs2_ready || ps2_hit
    entry_next_enq(idx).uop.prs3_ready := entry.uop.prs3_ready || ps3_hit

    val cancelAgen = io.FromDataPathFlush.map { f =>
      f.valid && f.bits.rob_ptr === entry.uop.rob_ptr && f.bits.iw_issued_partial_agen
    }.reduce(_ || _)
    val cancelDgen = io.FromDataPathFlush.map { f =>
      f.valid && f.bits.rob_ptr === entry.uop.rob_ptr && f.bits.iw_issued_partial_dgen
    }.reduce(_ || _)

    // entry_next_enq(idx).uop.iw_issued_partial_agen := issuedAgen(idx) 
    // entry_next_enq(idx).uop.iw_issued_partial_dgen := issuedDgen(idx)

    entry_next_enq(idx).iw_issued_partial_agen :=
      (entry.iw_issued_partial_agen || issuedAgen(idx)) && !cancelAgen
    entry_next_enq(idx).iw_issued_partial_dgen :=
      (entry.iw_issued_partial_dgen || issuedDgen(idx)) && !cancelDgen

  //   entry_next_enq_uops(idx) := entry.uop 

  //   // 更新prs_ready位
  //   entry_next_enq_uops(idx).prs1_ready := entry.uop.prs1_ready || ps1_hit
  //   entry_next_enq_uops(idx).prs2_ready := entry.uop.prs2_ready || ps2_hit
  //   entry_next_enq_uops(idx).prs3_ready := entry.uop.prs3_ready || ps3_hit
  // // Apply the updates into the resident uop (held in the IQ entry)

  //   entry_next_enq_uops(idx).iw_issued_partial_agen := issuedAgen(idx) 
  //   entry_next_enq_uops(idx).iw_issued_partial_dgen := issuedDgen(idx) 



    dontTouch(iss_ready)
    dontTouch(agen_ready)
    dontTouch(dgen_ready)

    iss_readys(idx) := iss_ready && entry.valid
    agen_readys(idx) := agen_ready && entry.valid
    dgen_readys(idx) := dgen_ready && entry.valid
  }







  // 功能单元匹配函数
  def fuMatch(entry: IssueSlot, portMask: Vec[Bool]): Bool =
    (entry.uop.fu_code zip portMask).map { case (a, b) => a && b }.foldLeft(false.B)(_ || _)

  // Use four-entry local encoders and a group encoder in parallel, then
  // gate each local result with its group grant. Keep low-index priority.
  def balancedPriorityEncoderOH(mask: UInt): UInt = {
    val width = mask.getWidth
    require(width > 0, "priority mask must have a positive width")
    val groupSize = 4
    val groupCount = (width + groupSize - 1) / groupSize
    val groupValid = (0 until groupCount).map { group =>
      val lo = group * groupSize
      val hi = math.min(lo + groupSize, width) - 1
      mask(hi, lo).orR
    }
    val groupOH = PriorityEncoderOH(VecInit(groupValid).asUInt)
    val localOH = (0 until groupCount).map { group =>
      val lo = group * groupSize
      val hi = math.min(lo + groupSize, width) - 1
      PriorityEncoderOH(mask(hi, lo))
    }
    VecInit((0 until width).map { bit =>
      val group = bit / groupSize
      val local = bit % groupSize
      groupOH(group) && localOH(group)(local)
    }).asUInt
  }

  // Reserve candidates independently of downstream ready. Integer uops
  // name one FU, so disjoint integer ports cannot select the same entry.
  // Other queues retain full exclusion: stores can name both AGEN and DGEN.
  val portMasks = VecInit((0 until params.issueWidth).map { w =>
    VecInit((0 until depth).map { idx =>
      iss_readys(idx) &&
        fuMatch(Entries(idx), io.FromDataPath(w)) &&
        Entries(idx).valid
    }).asUInt
  })
  val grantSeqRev = (0 until params.issueWidth).foldLeft(List.empty[(Int, UInt)]) {
    case (priorGrants, w) =>
      val conflictingPriorGrants = priorGrants.map { case (priorPort, priorGrant) =>
        if (params.iqType == IQ_INT) {
          val commonFu = (0 until FC_SZ).map { fu =>
            io.FromDataPath(w)(fu) && io.FromDataPath(priorPort)(fu)
          }.reduce(_ || _)
          priorGrant & Fill(depth, commonFu)
        } else {
          priorGrant
        }
      }
      val claimed = if (conflictingPriorGrants.isEmpty) 0.U(depth.W)
        else conflictingPriorGrants.reduce(_ | _)
      val selOH = balancedPriorityEncoderOH(portMasks(w) & ~claimed)
      (w, selOH) :: priorGrants
  }.map(_._2)


  dontTouch(io.FromDataPath)

  val grants_oh = VecInit(grantSeqRev.reverse) // 保存每一个端口选择的表项

  // dontTouch(grants_oh)

  for (w <- 0 until params.issueWidth) {
    val grant_oh = grants_oh(w) //
    // val payload = Mux(grant_oh.orR, Mux1H(grant_oh,entry_next_enq.map(_.uop)), 0.U.asTypeOf(new MicroOp))
    val payload = Mux(grant_oh.orR, Mux1H(grant_oh, Entries.map(_.uop)), 0.U.asTypeOf(new MicroOp))

    io.toDataPath(w).valid := grant_oh.orR
    io.toDataPath(w).bits := payload
    // Describe the selected operation even while stalled. Only the resident
    // entry's completion state is qualified by the actual handshake below.
    io.toDataPath(w).bits.iw_issued_partial_agen := Mux1H(grant_oh, agen_readys)
    io.toDataPath(w).bits.iw_issued_partial_dgen := Mux1H(grant_oh, dgen_readys)

  }

  // A redirect-killed candidate may still see ready on the registered
  // boundary, but it is not actually accepted by that boundary.  Exclude it
  // from the partial AGEN/DGEN bookkeeping so a killed store cannot consume
  // one of its issue opportunities without producing an LSU request.
  val portFires = VecInit((0 until params.issueWidth).map { w =>
    io.toDataPath(w).valid && io.toDataPath(w).ready &&
      !io.toDataPath(w).bits.rob_ptr.needFlush(io.redirect)
  })

  // 这个cycle 会被issue 出去的指令
  // 对于每一个entry , 遍历所有issue 端口，如果issue 端口握手了，并且选择的是这个entry , 就为1
  // val issuedVec = VecInit((0 until depth).map { idx =>
  //   (0 until params.issueWidth).foldLeft(false.B) { (acc, w) =>
  //     acc || (portFires(w) && grants_oh(w)(idx))
  //   }
  // })

  // 选择本周期issue出去的指令
  // entryIssued := grants_oh.foldLeft(0.U) ( (a, b) => a | b ).asBools

  entryIssued := VecInit((0 until depth).map { idx =>
    val u = Entries(idx).uop
    val isStore = u.uses_stq
    val anyIssued = (0 until params.issueWidth).map { w =>
      portFires(w) && grants_oh(w)(idx)
    }.reduce(_ || _)
    val agenDoneNext = Entries(idx).iw_issued_partial_agen || issuedAgen(idx) || !u.fu_code(FC_AGEN)
    val dgenDoneNext = Entries(idx).iw_issued_partial_dgen || issuedDgen(idx) || !u.fu_code(FC_DGEN)

    // 目前还是起码打一拍
    // val agenDoneNext = Entries(idx).iw_issued_partial_agen || !u.fu_code(FC_AGEN)
    // val dgenDoneNext = Entries(idx).iw_issued_partial_dgen || !u.fu_code(FC_DGEN)

    Mux(isStore, anyIssued && agenDoneNext && dgenDoneNext, anyIssued)
  })


  for (w <- 0 until params.issueWidth) {
    when (portFires(w)) {
      for (idx <- 0 until depth) {
        when (grants_oh(w)(idx)) {
          when (agen_readys(idx)) { issuedAgen(idx) := true.B }
          when (dgen_readys(idx)) { issuedDgen(idx) := true.B }
        }
      }
    }
  }

}
