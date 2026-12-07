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
  val pp_next = Wire(Vec(groups, UInt(ppW.W)))
  val carry_next = Wire(Vec(groups, Bool()))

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
    val a_sign_bits = Fill(2, Mux(io.a_signed, io.a(width - 1), false.B))
    val plus1_u = Cat(a_sign_bits, io.a)

    // 乘 2：65 位数据左移 1 位，截断溢出位
    val plus2_u = (plus1_u << 1.U)(ppW - 1, 0)

    // 纯按位取反（无加法器）
    val neg1_u = ~plus1_u
    val neg2_u = ~plus2_u

    // 提取 Booth Carry (+1)
    val is_neg = (code === "b100".U) || (code === "b101".U) || (code === "b110".U)
    carry_next(i) := is_neg

    pp_next(i) := MuxLookup(
      code,
      0.U(ppW.W)) (
      Seq(
        "b001".U -> plus1_u,
        "b010".U -> plus1_u,
        "b011".U -> plus2_u,
        "b100".U -> neg2_u,
        "b101".U -> neg1_u,
        "b110".U -> neg1_u
      )
    )
  }

  val pp_reg = WireInit(VecInit(Seq.fill(groups)(0.U(ppW.W))))
  val carry_reg = WireInit(VecInit(Seq.fill(groups)(false.B)))

  for (i <- 0 until groups) {
    pp_reg(i) := RegEnable(pp_next(i),io.fire(0))
    carry_reg(i) := RegEnable(carry_next(i),io.fire(0))
  }

  // =========================================================================
  // Stage 2: Dynamic Sign Extension & 4:2 Compressor Tree
  // =========================================================================
  val pp_expanded = Wire(Vec(groups, UInt(proW.W)))

  for (i <- 0 until groups) {
    val pp = pp_reg(i)
    val sign = pp(ppW - 1) // 提取符号位
    val shiftAmount = 2 * i
    val padLen = proW - (shiftAmount + ppW)

    // 纯导线拼接：符号位扩展与移位
    if (padLen > 0) {
      pp_expanded(i) := (Cat(Fill(padLen, sign), pp) << shiftAmount)(proW - 1, 0)
    } else {
      pp_expanded(i) := (pp << shiftAmount)(proW - 1, 0)
    }
  }

  // 将分散的 Booth Carry 拼装成一整条对齐的 128 位向量
  var carry_vector = 0.U(proW.W)
  for (i <- 0 until groups) {
    carry_vector = carry_vector | (carry_reg(i).asUInt << (2 * i))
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

  val (sum2_comb, carry2_comb) = {
    // 初始输入: 33个部分积 + 1个Carry向量 = 34个输入
    var cur: Seq[UInt] = (0 until groups).map(pp_expanded(_)) :+ carry_vector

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


  val sum2_reg = RegEnable(sum2_comb,io.fire(1))
  val carry2_reg = RegEnable(carry2_comb,io.fire(1))

  // =========================================================================
  // Stage 3: Final Addition (CPA)
  // =========================================================================
  val p = WireInit(0.U(proW.W))

  p := sum2_reg + carry2_reg

  val p_reg = RegEnable(p,io.fire(2))

  io.p := p_reg

}
