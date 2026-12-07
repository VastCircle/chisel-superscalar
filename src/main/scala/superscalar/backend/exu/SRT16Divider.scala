package superscalar.backend.exu

import chisel3._
import chisel3.util._

class SRT16Divider(val width: Int = 64) extends Module {
  require(width >= 2 && width % 2 == 0)

  val io = IO(new Bundle {
    val in = Flipped(Decoupled(new Bundle {
      val dividend = UInt(width.W)
      val divisor  = UInt(width.W)
      val is_signed = Bool()
    }))
    val out = Decoupled(new Bundle {
      val quotient  = UInt(width.W)
      val remainder = UInt(width.W)
    })
    val flush = Input(Bool())
  })

  val s_idle :: s_iter :: s_done :: Nil = Enum(3)
  val state = RegInit(s_idle)
  val iter_count = RegInit(0.U(log2Ceil(width / 2 + 1).W))

  val sign_q = RegInit(false.B)
  val sign_r = RegInit(false.B)
  val dividend_reg = RegInit(0.U(width.W))
  val divisor_reg = RegInit(0.U(width.W))
  val quotient_reg = RegInit(0.U(width.W))
  val remainder_reg = RegInit(0.U((width + 2).W))
  val final_quotient = RegInit(0.U(width.W))
  val final_remainder = RegInit(0.U(width.W))

  val in_dividend = io.in.bits.dividend
  val in_divisor = io.in.bits.divisor
  val in_is_signed = io.in.bits.is_signed
  val dividend_negative = in_is_signed && in_dividend(width - 1)
  val divisor_negative = in_is_signed && in_divisor(width - 1)
  val quotient_negative = dividend_negative ^ divisor_negative
  val abs_dividend = Wire(UInt(width.W))
  val abs_divisor = Wire(UInt(width.W))
  abs_dividend := Mux(dividend_negative, (~in_dividend) + 1.U, in_dividend)
  abs_divisor := Mux(divisor_negative, (~in_divisor) + 1.U, in_divisor)

  val is_divide_by_zero = in_divisor === 0.U
  val is_signed_overflow = in_is_signed &&
    in_dividend === (1.U << (width - 1)) && in_divisor.andR

  val divisor_ext = Wire(UInt((width + 2).W))
  divisor_ext := Cat(0.U(2.W), divisor_reg)

  val divisor2 = Wire(UInt((width + 2).W))
  val divisor3 = Wire(UInt((width + 2).W))
  divisor2 := divisor_ext << 1
  divisor3 := divisor_ext + (divisor_ext << 1)

  val brought_bits = dividend_reg(width - 1, width - 2)
  val remainder_shifted = Wire(UInt((width + 2).W))
  remainder_shifted := (remainder_reg << 2) | brought_bits

  val quotient_digit = WireDefault(0.U(2.W))
  when(remainder_shifted >= divisor3) {
    quotient_digit := 3.U
  }.elsewhen(remainder_shifted >= divisor2) {
    quotient_digit := 2.U
  }.elsewhen(remainder_shifted >= divisor_ext) {
    quotient_digit := 1.U
  }

  val selected_divisor = WireDefault(0.U((width + 2).W))
  when(quotient_digit === 3.U) {
    selected_divisor := divisor3
  }.elsewhen(quotient_digit === 2.U) {
    selected_divisor := divisor2
  }.elsewhen(quotient_digit === 1.U) {
    selected_divisor := divisor_ext
  }

  val remainder_next = remainder_shifted - selected_divisor
  val quotient_next = Wire(UInt(width.W))
  quotient_next := (quotient_reg << 2) | quotient_digit

  def applySign(value: UInt, negative: Bool): UInt = {
    Mux(negative, (~value) + 1.U, value)
  }

  io.in.ready := state === s_idle
  io.out.valid := state === s_done
  io.out.bits.quotient := final_quotient
  io.out.bits.remainder := final_remainder

  when(io.flush) {
    state := s_idle
  }.otherwise {
    switch(state) {
      is(s_idle) {
        when(io.in.fire) {
          sign_q := quotient_negative
          sign_r := dividend_negative

          when(is_divide_by_zero) {
            final_quotient := Fill(width, 1.U)
            final_remainder := in_dividend
            state := s_done
          }.elsewhen(is_signed_overflow) {
            final_quotient := 1.U << (width - 1)
            final_remainder := 0.U
            state := s_done
          }.otherwise {
            dividend_reg := abs_dividend
            divisor_reg := abs_divisor
            quotient_reg := 0.U
            remainder_reg := 0.U
            iter_count := (width / 2).U
            state := s_iter
          }
        }
      }

      is(s_iter) {
        dividend_reg := dividend_reg << 2
        quotient_reg := quotient_next
        remainder_reg := remainder_next

        when(iter_count === 1.U) {
          final_quotient := applySign(quotient_next, sign_q)
          final_remainder := applySign(remainder_next(width - 1, 0), sign_r)
          state := s_done
        }.otherwise {
          iter_count := iter_count - 1.U
        }
      }

      is(s_done) {
        when(io.out.fire) {
          state := s_idle
        }
      }
    }
  }
}
