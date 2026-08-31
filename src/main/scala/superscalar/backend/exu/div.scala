package superscalar.backend.exu

import chisel3._
import chisel3.util._

class SRT16Divider(val width: Int = 64) extends Module {
  require(width >= 2 && width % 2 == 0)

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
    val flush = Input(Bool())
  })

  val sIdle :: sIter :: sDone :: Nil = Enum(3)
  val state = RegInit(sIdle)
  val iterCount = RegInit(0.U(log2Ceil(width / 2 + 1).W))

  val signQ = RegInit(false.B)
  val signR = RegInit(false.B)
  val dividendReg = RegInit(0.U(width.W))
  val divisorReg = RegInit(0.U(width.W))
  val quotientReg = RegInit(0.U(width.W))
  val remainderReg = RegInit(0.U((width + 2).W))
  val finalQuotient = RegInit(0.U(width.W))
  val finalRemainder = RegInit(0.U(width.W))

  val inDividend = io.in.bits.dividend
  val inDivisor = io.in.bits.divisor
  val inIsSigned = io.in.bits.isSigned
  val dividendNegative = inIsSigned && inDividend(width - 1)
  val divisorNegative = inIsSigned && inDivisor(width - 1)
  val quotientNegative = dividendNegative ^ divisorNegative
  val absDividend = Wire(UInt(width.W))
  val absDivisor = Wire(UInt(width.W))
  absDividend := Mux(dividendNegative, (~inDividend) + 1.U, inDividend)
  absDivisor := Mux(divisorNegative, (~inDivisor) + 1.U, inDivisor)

  val isDivideByZero = inDivisor === 0.U
  val isSignedOverflow = inIsSigned &&
    inDividend === (1.U << (width - 1)) && inDivisor.andR

  val divisorExt = Wire(UInt((width + 2).W))
  divisorExt := Cat(0.U(2.W), divisorReg)

  val divisor2 = Wire(UInt((width + 2).W))
  val divisor3 = Wire(UInt((width + 2).W))
  divisor2 := divisorExt << 1
  divisor3 := divisorExt + (divisorExt << 1)

  val broughtBits = dividendReg(width - 1, width - 2)
  val remainderShifted = Wire(UInt((width + 2).W))
  remainderShifted := (remainderReg << 2) | broughtBits

  val quotientDigit = WireDefault(0.U(2.W))
  when(remainderShifted >= divisor3) {
    quotientDigit := 3.U
  }.elsewhen(remainderShifted >= divisor2) {
    quotientDigit := 2.U
  }.elsewhen(remainderShifted >= divisorExt) {
    quotientDigit := 1.U
  }

  val selectedDivisor = WireDefault(0.U((width + 2).W))
  when(quotientDigit === 3.U) {
    selectedDivisor := divisor3
  }.elsewhen(quotientDigit === 2.U) {
    selectedDivisor := divisor2
  }.elsewhen(quotientDigit === 1.U) {
    selectedDivisor := divisorExt
  }

  val remainderNext = remainderShifted - selectedDivisor
  val quotientNext = Wire(UInt(width.W))
  quotientNext := (quotientReg << 2) | quotientDigit

  def applySign(value: UInt, negative: Bool): UInt = {
    Mux(negative, (~value) + 1.U, value)
  }

  io.in.ready := state === sIdle
  io.out.valid := state === sDone
  io.out.bits.quotient := finalQuotient
  io.out.bits.remainder := finalRemainder

  when(io.flush) {
    state := sIdle
  }.otherwise {
    switch(state) {
      is(sIdle) {
        when(io.in.fire) {
          signQ := quotientNegative
          signR := dividendNegative

          when(isDivideByZero) {
            finalQuotient := Fill(width, 1.U)
            finalRemainder := inDividend
            state := sDone
          }.elsewhen(isSignedOverflow) {
            finalQuotient := 1.U << (width - 1)
            finalRemainder := 0.U
            state := sDone
          }.otherwise {
            dividendReg := absDividend
            divisorReg := absDivisor
            quotientReg := 0.U
            remainderReg := 0.U
            iterCount := (width / 2).U
            state := sIter
          }
        }
      }

      is(sIter) {
        dividendReg := dividendReg << 2
        quotientReg := quotientNext
        remainderReg := remainderNext

        when(iterCount === 1.U) {
          finalQuotient := applySign(quotientNext, signQ)
          finalRemainder := applySign(remainderNext(width - 1, 0), signR)
          state := sDone
        }.otherwise {
          iterCount := iterCount - 1.U
        }
      }

      is(sDone) {
        when(io.out.fire) {
          state := sIdle
        }
      }
    }
  }
}
