package superscalar.backend.exu

import chisel3._
import chisel3.util._

class BoothMul3Stage(val width: Int = 64) extends Module {
  val proW  = 2 * width
  val groups = (width + 2) / 2 // 64位 radix-4 需要 33 组
  val ppW = width + 2          // 保留独立符号位，避免无符号高位部分积被误判为负数

  val io = IO(new Bundle {
    val a         = Input(UInt(width.W))
    val b         = Input(UInt(width.W))
    val a_signed  = Input(Bool())
    val b_signed  = Input(Bool())
    val fire      = Input(Vec(3, Bool()))
    val p         = Output(UInt(proW.W))
  })

  // =========================================================================
  // Stage 1: Booth Encoding & Partial Product Generation (极简 65-bit)
  // =========================================================================
  val ppNext = Wire(Vec(groups, UInt(ppW.W)))
  val carryNext = Wire(Vec(groups, Bool())) 

  def yAt(idx: Int): Bool = {
    if (idx == -1) {
      false.B
    } else if (idx >= width) {
      Mux(io.b_signed, io.b(width - 1), false.B)
    } else {
      io.b(idx)
    }
  }

  for (i <- 0 until groups) {
    val y0 = yAt(2 * i - 1)
    val y1 = yAt(2 * i)
    val y2 = yAt(2 * i + 1)
    val code = Cat(y2, y1, y0)

    // 扩展 2 位符号位，保证 +2A 在无符号场景下仍有独立的符号位
    val aSignBits = Fill(2, Mux(io.a_signed, io.a(width - 1), false.B))
    val plus1U = Cat(aSignBits, io.a) 
    
    // 乘 2：65 位数据左移 1 位，截断溢出位
    val plus2U = (plus1U << 1.U)(ppW - 1, 0)

    // 纯按位取反（无加法器）
    val neg1U = ~plus1U
    val neg2U = ~plus2U

    // 提取 Booth Carry (+1)
    val isNeg = (code === "b100".U) || (code === "b101".U) || (code === "b110".U)
    carryNext(i) := isNeg

    ppNext(i) := MuxLookup(
      code,
      0.U(ppW.W)) (
      Seq(
        "b001".U -> plus1U,
        "b010".U -> plus1U,
        "b011".U -> plus2U,
        "b100".U -> neg2U,
        "b101".U -> neg1U,
        "b110".U -> neg1U
      )
    )
  }

  val ppReg = WireInit(VecInit(Seq.fill(groups)(0.U(ppW.W)))) 
  val carryReg = WireInit(VecInit(Seq.fill(groups)(false.B))) 

  for (i <- 0 until groups) {
    ppReg(i) := RegEnable(ppNext(i),io.fire(0))
    carryReg(i) := RegEnable(carryNext(i),io.fire(0))
  }

  // =========================================================================
  // Stage 2: Dynamic Sign Extension & 4:2 Compressor Tree
  // =========================================================================
  val ppExpanded = Wire(Vec(groups, UInt(proW.W)))
  
  for (i <- 0 until groups) {
    val pp = ppReg(i)
    val sign = pp(ppW - 1) // 提取符号位
    val shiftAmount = 2 * i
    val padLen = proW - (shiftAmount + ppW)

    // 纯导线拼接：符号位扩展与移位
    if (padLen > 0) {
      ppExpanded(i) := (Cat(Fill(padLen, sign), pp) << shiftAmount)(proW - 1, 0)
    } else {
      ppExpanded(i) := (pp << shiftAmount)(proW - 1, 0)
    }
  }

  // 将分散的 Booth Carry 拼装成一整条对齐的 128 位向量
  var carryVector = 0.U(proW.W)
  for (i <- 0 until groups) {
    carryVector = carryVector | (carryReg(i).asUInt << (2 * i))
  }

  // 3-2 压缩器 (备用/收尾用)
  def csa3(x: UInt, y: UInt, z: UInt): (UInt, UInt) = {
    val s = x ^ y ^ z
    val c = (((x & y) | (x & z) | (y & z)) << 1.U)(proW - 1, 0)
    (s(proW - 1, 0), c)
  }

  // 高效字级 4-2 压缩器 (无内部波纹进位)
  def comp42(w: UInt, x: UInt, y: UInt, z: UInt): (UInt, UInt) = {
    val s1 = w ^ x ^ y
    val cin = (((w & x) | (w & y) | (x & y)) << 1.U)(proW - 1, 0)
    val sum = s1 ^ z ^ cin
    val carry = (((s1 & z) | (s1 & cin) | (z & cin)) << 1.U)(proW - 1, 0)
    (sum(proW - 1, 0), carry(proW - 1, 0))
  }

  val (sum2Comb, carry2Comb) = {
    // 初始输入: 33个部分积 + 1个Carry向量 = 34个输入
    var cur: Seq[UInt] = (0 until groups).map(ppExpanded(_)) :+ carryVector

    while (cur.length > 2) {
      val next = scala.collection.mutable.ArrayBuffer[UInt]()
      var idx = 0
      
      while (idx < cur.length) {
        if (idx + 3 < cur.length) {
          // 优先使用 4-2 压缩
          val (s, c) = comp42(cur(idx), cur(idx + 1), cur(idx + 2), cur(idx + 3))
          next += s
          next += c
          idx += 4
        } else if (idx + 2 < cur.length) {
          // 降级使用 3-2 压缩
          val (s, c) = csa3(cur(idx), cur(idx + 1), cur(idx + 2))
          next += s
          next += c
          idx += 3
        } else if (idx + 1 < cur.length) {
          // 剩下2个透传
          next += cur(idx)
          next += cur(idx + 1)
          idx += 2
        } else {
          // 剩下1个透传
          next += cur(idx)
          idx += 1
        }
      }
      cur = next.toSeq
    }

    cur.length match {
      case 1 => (cur.head, 0.U(proW.W))
      case 2 => (cur(0), cur(1))
      case _ => (0.U(proW.W), 0.U(proW.W)) 
    }
  }


  val sum2Reg = RegEnable(sum2Comb,io.fire(1))
  val carry2Reg = RegEnable(carry2Comb,io.fire(1))

  // =========================================================================
  // Stage 3: Final Addition (CPA)
  // =========================================================================
  val p = WireInit(0.U(proW.W))

  p := sum2Reg + carry2Reg 

  val pReg = RegEnable(p,io.fire(2))

  io.p := pReg

}
