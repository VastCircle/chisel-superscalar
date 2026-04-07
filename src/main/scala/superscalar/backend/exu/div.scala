package superscalar.backend.exu

import chisel3._
import chisel3.util._

class SRT16Divider(val width: Int = 64) extends Module {
  val io = IO(new Bundle {
    val in = Flipped(Decoupled(new Bundle {
      val dividend = UInt(width.W)
      val divisor  = UInt(width.W)
      val isSigned = Bool()
    }))
    val out = Decoupled(new Bundle {
      val quotient  = UInt(width.W)
      val remainder = UInt(width.W)
    })
    val flush = Input(Bool()) // <--- 新增冲刷信号
  })

  // ==========================================
  // 1. 状态机与控制寄存器
  // ==========================================
  val sIdle :: sNorm :: sIter :: sPost :: sDone :: Nil = Enum(5)
  val state = RegInit(sIdle)
  val iterCount = RegInit(0.U(5.W)) // 16 次迭代




  val signQ = RegInit(false.B)
  val signR = RegInit(false.B)
  val divByZero = RegInit(false.B)
  val overflow  = RegInit(false.B)
  val normShift = RegInit(0.U(6.W))

  // ==========================================
  // 2. 数据通路寄存器 (核心 PR 窗口)
  // ==========================================
  // 高 67 位参与运算，低 64 位用于不断移入被除数
  val prSum   = RegInit(0.U(131.W))
  val prCarry = RegInit(0.U(131.W))
  
  // 除数倍数寄存器 (D, 2D, 3D)，对齐到 PR 的高 67 位
  val dReg  = RegInit(0.U(67.W))
  val d2Reg = RegInit(0.U(67.W))
  val d3Reg = RegInit(0.U(67.W))

  // OTFC 寄存器
  val qReg  = RegInit(0.U(width.W))
  val qmReg = RegInit(0.U(width.W))

  // ==========================================
  // 3. 核心数学函数库 (QDS, CSA, OTFC)
  // ==========================================

  // (1) Radix-4 截断查表 (QDS)
  // prTop: 7 bits (PR高位), divTop: 3 bits (规范化除数次高位)
  def qds(prSumTop: UInt, prCarryTop: UInt, divTop: UInt): SInt = {
    val prTop7 = (prSumTop + prCarryTop)(6, 0).asSInt
    val m1 = WireInit(0.U.asTypeOf(SInt(7.W)))
    val m2 = WireInit(0.U.asTypeOf(SInt(7.W)))

    switch(divTop) {
      is(0.U) { m1 := 4.S; m2 := 12.S } 
      is(1.U) { m1 := 4.S; m2 := 13.S } 
      is(2.U) { m1 := 4.S; m2 := 15.S } 
      is(3.U) { m1 := 4.S; m2 := 16.S } 
      is(4.U) { m1 := 6.S; m2 := 18.S } 
      is(5.U) { m1 := 6.S; m2 := 20.S } 
      is(6.U) { m1 := 6.S; m2 := 20.S } 
      is(7.U) { m1 := 8.S; m2 := 22.S } 
    }

    val q = WireDefault(0.S(3.W))
    when     (prTop7 >= m2)  { q := 2.S }
    .elsewhen(prTop7 >= m1)  { q := 1.S }
    .elsewhen(prTop7 >= -m1) { q := 0.S }
    .elsewhen(prTop7 >= -m2) { q := (-1).S }
    .otherwise               { q := (-2).S }
    q
  }

  // (2) 3:2 保留进位加法器 (CSA) - 仅在 67 位高半部运算
  def csa3(sumIn: UInt, carryIn: UInt, term: UInt): (UInt, UInt) = {
    val s = sumIn ^ carryIn ^ term
    val c = ((sumIn & carryIn) | (sumIn & term) | (carryIn & term)) << 1.U
    (s(66, 0), c(66, 0))
  }

  // (3) On-The-Fly Conversion (OTFC)
  def updateOTFC(q: UInt, qm: UInt, digit: SInt): (UInt, UInt) = {
    val qNext  = WireInit(0.U(width.W))
    val qmNext = WireInit(0.U(width.W))
    val qSh    = q << 2
    val qmSh   = qm << 2

    when(digit === 2.S) {
      qNext  := qSh | 2.U; qmNext := qSh | 1.U
    }.elsewhen(digit === 1.S) {
      qNext  := qSh | 1.U; qmNext := qSh | 0.U
    }.elsewhen(digit === 0.S) {
      qNext  := qSh | 0.U; qmNext := qmSh | 3.U
    }.elsewhen(digit === (-1).S) {
      qNext  := qmSh | 3.U; qmNext := qmSh | 2.U
    }.otherwise { // -2
      qNext  := qmSh | 2.U; qmNext := qmSh | 1.U
    }
    (qNext(width-1, 0), qmNext(width-1, 0))
  }

  // ==========================================
  // 4. 级联数据通路 (Combinational Logic)
  // ==========================================
  
  // ----- Stage 1 (Radix-4) -----
  // 提取高 67 位和低 64 位，执行 2 位左移
  val prShift1S = (prSum   << 2)(130, 0)
  val prShift1C = (prCarry << 2)(130, 0)
  
  val prTopS1 = prShift1S(129, 123) 
  val prTopC1 = prShift1C(129, 123)
  val divTop  = dReg(61, 59) // 除数已规范化，bit 62 是 1，取其后 3 bits

  val q1 = qds(prTopS1, prTopC1, divTop)

  // 根据 Q1 选择除数倍数，并转为补码参与加法
  val term1 = WireInit(0.U(67.W))
  when(q1 === 2.S)       { term1 := (~d2Reg) + 1.U }
  .elsewhen(q1 === 1.S)  { term1 := (~dReg) + 1.U }
  .elsewhen(q1 === 0.S)  { term1 := 0.U }
  .elsewhen(q1 === -1.S) { term1 := dReg }
  .otherwise             { term1 := d2Reg } // -2.S

  // CSA 压缩高 67 位
  val (s1High, c1High) = csa3(prShift1S(130, 64), prShift1C(130, 64), term1)
  val s1Full = Cat(s1High, prShift1S(63, 0))
  val c1Full = Cat(c1High, prShift1C(63, 0))

  val (qMid, qmMid) = updateOTFC(qReg, qmReg, q1)

  // ----- Stage 2 (Cascaded Radix-4) -----
  val prShift2S = (s1Full << 2)(130, 0)
  val prShift2C = (c1Full << 2)(130, 0)

  val prTopS2 = prShift2S(129, 123)
  val prTopC2 = prShift2C(129, 123)
  
  val q2 = qds(prTopS2, prTopC2, divTop)

  val term2 = WireInit(0.U(67.W))
  when(q2 === 2.S)       { term2 := (~d2Reg) + 1.U }
  .elsewhen(q2 === 1.S)  { term2 := (~dReg) + 1.U }
  .elsewhen(q2 === 0.S)  { term2 := 0.U }
  .elsewhen(q2 === -1.S) { term2 := dReg }
  .otherwise             { term2 := d2Reg }

  val (s2High, c2High) = csa3(prShift2S(130, 64), prShift2C(130, 64), term2)
  val s2Full = Cat(s2High, prShift2S(63, 0))
  val c2Full = Cat(c2High, prShift2C(63, 0))

  val (qNext, qmNext) = updateOTFC(qMid, qmMid, q2)

  // ==========================================
  // 5. 状态机与输出路由
  // ==========================================
  io.in.ready := (state === sIdle)
  io.out.valid := (state === sDone)

  val finalQuotient  = RegInit(0.U(width.W))
  val finalRemainder = RegInit(0.U(width.W))
  io.out.bits.quotient  := finalQuotient
  io.out.bits.remainder := finalRemainder

  val inDivisor = io.in.bits.divisor
  val inIsSigned = io.in.bits.isSigned
  val inSB = inIsSigned && inDivisor(width-1)
  // 利用补码计算绝对值
  val absB = Mux(inSB, (~inDivisor) + 1.U, inDivisor)
  val lzCount = PriorityEncoder(Reverse(absB))

  def applySign(value: UInt, negative: Bool): UInt = {
    Mux(negative, (~value) + 1.U, value)
  }

  when(io.flush) {
    state := sIdle
  }.otherwise {
    switch(state) {
      is(sIdle) {
        when(io.in.fire) {
          val dividend = io.in.bits.dividend
          val isZero = (inDivisor === 0.U)
          val isOvf  = inIsSigned && (dividend === (1.U << (width-1))) && (inDivisor.andR)

          val sA = inIsSigned && dividend(width-1)
          val qNeg = sA ^ inSB
          
          signQ := qNeg
          signR := sA
          divByZero := isZero
          overflow  := isOvf

          val aAbs = Mux(sA, (~dividend) + 1.U, dividend)
          val largeDivisor = absB(width-1)
          val largeQuotient = aAbs >= absB
          val largeQuotientMag = Mux(largeQuotient, 1.U(width.W), 0.U(width.W))
          val largeRemainderMag = Mux(largeQuotient, aAbs - absB, aAbs)

          when(isZero || isOvf) {
            // 将原被除数绝对值暂存，供异常时恢复原符号使用
            prSum := aAbs
            state := sDone 
          }.elsewhen(largeDivisor) {
            finalQuotient  := applySign(largeQuotientMag, qNeg)
            finalRemainder := applySign(largeRemainderMag, sA)
            state := sDone
          }.otherwise {
            // 保存操作数并进入规范化阶段
            prSum := aAbs
            dReg  := absB
            // 规范化要求“除数最高位落在 bit 62”
            normShift := Mux(lzCount === 0.U, 0.U, lzCount - 1.U)
            state := sNorm
          }
        }
      }

      is(sNorm) {
        val shiftAmt = normShift(5, 0)
        
        val dNorm = (dReg << shiftAmt)(62, 0) 
        dReg  := dNorm
        d2Reg := dNorm << 1
        d3Reg := dNorm + (dNorm << 1)

        // 被除数同样移位，放入 PR 寄存器的低 64 位
        prSum   := prSum << shiftAmt
        prCarry := 0.U
        qReg    := 0.U
        qmReg   := 0.U
        iterCount := (width / 4).U // 16 次
        
        state := sIter
      }

      is(sIter) {
        when(iterCount > 0.U) {
          prSum   := s2Full
          prCarry := c2Full
          qReg    := qNext
          qmReg   := qmNext
          iterCount := iterCount - 1.U
        }.otherwise {
          state := sPost
        }
      }

      is(sPost) {
        val rawRem = prSum(130, 64) + prCarry(130, 64)
        val isRemNeg = rawRem(66) // 符号位

        val cq = Mux(isRemNeg, qmReg, qReg)
        val crNorm = Mux(isRemNeg, rawRem + dReg, rawRem)(width-1, 0)

        val cr = crNorm >> normShift

        finalQuotient  := Mux(signQ, (~cq) + 1.U, cq)
        finalRemainder := Mux(signR, (~cr) + 1.U, cr)
        
        state := sDone
      }

      is(sDone) {
        when(divByZero) {
          finalQuotient  := Fill(width, 1.U)
          val rawDivSum = prSum(width-1, 0)
          finalRemainder := Mux(signR, (~rawDivSum) + 1.U, rawDivSum)
        }.elsewhen(overflow) {
          finalQuotient  := 1.U << (width-1)
          finalRemainder := 0.U
        }
        when(io.out.fire) {
          state := sIdle
        }
      }
    }
  }
}
