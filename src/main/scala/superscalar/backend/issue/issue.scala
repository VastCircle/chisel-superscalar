package superscalar.backend.issue

import chisel3._
import chisel3.util._
import org.chipsalliance.cde.config.Parameters
import superscalar.common._
import superscalar.backend.BackendBundles._
import scala.math.max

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
}

class IssueQueueIO(params: IssueParams)(implicit p: Parameters) extends SSBundle {
  private val depth = params.numEntries

  val FromDispatch = Vec(params.dispatchWidth, Flipped(Decoupled(new MicroOp)))
  val toIssue = Vec(params.issueWidth, Decoupled(new MicroOp))
  val FromIssue = Input(Vec(params.issueWidth, Vec(FC_SZ, Bool()))) // 告知issue 队列Fu的类型

  val FromWriteBack = Flipped(Vec(ssParams.writebackWidth, Valid(new ExuOutputBundle)))

  val flush = Input(Bool())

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
  io.FromDispatch.zipWithIndex.foreach {
    case (d,i) => d.ready :=  PopCount(io.FromDispatch.take(i).map(_.valid))  <  EntriesValid
  }

  io.empty := EntriesValid === 0.U
  io.full := EntriesValid === depth.U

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

  // 聚合 dispatch 入口与队列表项的 valid 位，方便统一处理
  val valid_maps = VecInit(Entries.map(_.valid) ++ io.FromDispatch.map(_.valid))
  val uop_maps = VecInit(Entries.map(_.uop) ++ io.FromDispatch.map(_.bits))


  val move_distances = valid_maps.scanLeft(0.U.asTypeOf(UInt(enqCountWidth.W))) { (acc, v) =>
    Mux(!v && acc =/= params.dispatchWidth.U, acc + 1.U, acc)
  }.tail


  // will_valids 需要计算本周期issue 出去的指令的


  // 外部压缩输入的valid
  val enq_valids = VecInit.fill(depth)(false.B)
  val enq_uops = VecInit.fill(depth)(0.U.asTypeOf(new MicroOp()))

  // 这个是需要输入队列的valid 和 uops
  val next_enq_valids = VecInit.fill(depth)(false.B)
  val next_enq_uops = VecInit.fill(depth)(0.U.asTypeOf(new MicroOp()))


  // 更新发射队列的表项
  for (i <- 0 until depth) {

    val move_distance = move_distances(i)
    val can_move = move_distance =/= 0.U

    val src_idx = i.U + move_distance

   
    enq_valids(src_idx) :=  next_enq_valids(i)
    enq_uops(src_idx) := next_enq_uops(i)

  }

  // 对于每个issue_entry , 需要维护是否是否发射的逻辑

  // 哪些指令可以发射了
  val iss_readys = Entries.zipWithIndex.map { case (entry, idx) => 

    val ps1_ready = entry.uop.prs1_ready ||  io.FromWriteBack.map {i => i.bits.pdest === entry.uop.prs1 && i.valid}.reduce(_ || _).asBool
    val ps2_ready = entry.uop.prs2_ready ||  io.FromWriteBack.map {i => i.bits.pdest === entry.uop.prs2 && i.valid}.reduce(_ || _).asBool
    val ps3_ready = entry.uop.prs3_ready ||  io.FromWriteBack.map {i => i.bits.pdest === entry.uop.prs3 && i.valid}.reduce(_ || _).asBool
    val iss_ready  = ps1_ready && ps2_ready && (ps3_ready && params.isFp.B)

    when(io.flush) {
      entry.valid := false.B
    }.elsewhen(enq_valids(idx)) {
      entry.valid := true.B
      entry.uop := enq_uops(idx)
    }.elsewhen(entryIssued(idx)) { // 被issue 出去了
      entry.valid := false.B
    }

    // // 这样会有组合逻辑环
    // when(io.flush) {
    //   next_enq_valids(idx) := false.B
    // }.elsewhen((enq_valids(idx))) {
    //   next_enq_valids(idx) := true.B
    // }.elsewhen(entryIssued(idx)) {
    //   next_enq_valids(idx) := false.B
    // }

    // next_enq_valid 在 转为 false 的时候会快一拍
    // 在拉高的时候并不会快一拍
    // 就是要保证不会被再一次issue 出去
    // 对于拉高，这一周期拉高的是dis过来的，或者本来就是高的，应该是没必要高的
    when (entry.valid && entryIssued(idx)) {
      next_enq_valids(idx) := false.B
    }.otherwise {
      next_enq_valids(idx) := entry.valid
    }

    next_enq_uops(idx) := entry.uop 

    // 更新prs_ready位
    next_enq_uops(idx).prs1_ready := ps1_ready
    next_enq_uops(idx).prs2_ready := ps2_ready
    next_enq_uops(idx).prs3_ready := ps3_ready


    iss_ready && entry.valid

  }

  // 遍历每一个issue端口，依次挑选最早就绪且功能单元匹配的指令
  val readyMask = VecInit(iss_readys).asUInt

  // 功能单元匹配函数
  def fuMatch(entry: IssueSlot, portMask: Vec[Bool]): Bool =
    (entry.uop.fu_code zip portMask).map { case (a, b) => a && b }.foldLeft(false.B)(_ || _)

  // 使用foldLeft来传递 readyMask 的数据
  // 这样也说明这样的组合逻辑链条是很长的
  // 对于每一个issueWidth 进行遍历

  // 两个累计值 ，一个是ready , 还有一个是选择结果的列表
  val grantSeqRev = (0 until params.issueWidth).foldLeft((readyMask, List.empty[UInt])) {
    case ((avail, acc), w) => // avail , 当前未被选走的slot,acc 为为前面端口生成的选择结果列表
      val canUsePort = io.toIssue(w).ready && !io.flush // 还是需要确定当前端口可以使用的
      val portMask = VecInit((0 until depth).map { idx => 
        iss_readys(idx) && fuMatch(Entries(idx), io.FromIssue(w))
      }).asUInt  // portMask 标记该端口可以接受的槽位

      val selOH = Mux(canUsePort,PriorityEncoderOH(avail & portMask),0.U)  // 从可用的端口选择一个 ， 并且需要通过 avali 表示当前未被选择的槽位
      (avail & ~selOH, selOH :: acc) // 更新积累值
  }._2

  val grants_oh = VecInit(grantSeqRev.reverse) // 保存每一个端口选择的表项

  for (w <- 0 until params.issueWidth) {
    val grant_oh = grants_oh(w) //
    val payload = Mux(grant_oh.orR, Mux1H(grant_oh, Entries.map(_.uop)), 0.U.asTypeOf(new MicroOp))
    io.toIssue(w).valid := !io.flush && grant_oh.orR
    io.toIssue(w).bits := payload
  }

  val portFires = VecInit((0 until params.issueWidth).map { w => io.toIssue(w).valid && io.toIssue(w).ready })

  // 这个cycle 会被issue 出去的指令
  // 对于每一个entry , 遍历所有issue 端口，如果issue 端口握手了，并且选择的是这个entry , 就为1
  // val issuedVec = VecInit((0 until depth).map { idx =>
  //   (0 until params.issueWidth).foldLeft(false.B) { (acc, w) =>
  //     acc || (portFires(w) && grants_oh(w)(idx))
  //   }
  // })

  // 选择本周期issue出去的指令
  entryIssued := grants_oh.foldLeft(0.U) ( (a, b) => a | UIntToOH(b,depth) ).asBools










}