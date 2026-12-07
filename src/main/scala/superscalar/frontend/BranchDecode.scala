package superscalar.frontend

import chisel3._
import chisel3.util._
import freechips.rocketchip.tile._
import freechips.rocketchip.util._
import freechips.rocketchip.rocket.Instructions._
import freechips.rocketchip.rocket.Instructions32
import org.chipsalliance.cde.config.Parameters
import superscalar._
import superscalar.common._

/**
 * Smaller Decode unit for the Frontend to decode different
 * branches.
 * Accepts EXPANDED RVC instructions
  */

class BranchDecodeSignals(implicit p: Parameters) extends SSBundle
{
  val is_ret   = Bool()
  val is_call  = Bool()
  val target   = UInt(ssParams.vaddrBitsExtended.W)
  val cfi_type = UInt(CFI_SZ.W) // 跳转的类型

}

class BranchDecode(implicit p: Parameters) extends SSModule
{
  val io = IO(new SSBundle {
    val inst    = Input(UInt(32.W))
    val pc      = Input(UInt(ssParams.vaddrBitsExtended.W))

    val out = Output(new BranchDecodeSignals)
  })

  val bpd_csignals =
    freechips.rocketchip.rocket.DecodeLogic(io.inst,
                  List[BitPat](N, N, N, X),
////                               is br?
////                               |  is jal?
////                               |  |  is jalr?
////                               |  |  |
////                               |  |  |   has_rs2
////                               |  |  |   |
            Seq[(BitPat, List[BitPat])](
               JAL         -> List(N, Y, N,  X),
               JALR        -> List(N, N, Y,  X),
               BEQ         -> List(Y, N, N,  X),
               BNE         -> List(Y, N, N,  X),
               BGE         -> List(Y, N, N,  X),
               BGEU        -> List(Y, N, N,  X),
               BLT         -> List(Y, N, N,  X),
               BLTU        -> List(Y, N, N,  X),
            ))

  val cs_is_br = bpd_csignals(0)(0)
  val cs_is_jal = bpd_csignals(1)(0)
  val cs_is_jalr = bpd_csignals(2)(0)
  val cs_has_rs2 = bpd_csignals(3)(0)

  io.out.is_call := (cs_is_jal || cs_is_jalr) && getRd(io.inst) === RA
  io.out.is_ret  := cs_is_jalr && getRs1(io.inst) === BitPat("b00?01") && getRd(io.inst) === X0

  io.out.target := Mux(cs_is_br, computeBranchTarget(io.pc, io.inst, ssParams.xlen),
                                 computeJALTarget(io.pc, io.inst, ssParams.xlen))
  io.out.cfi_type :=
    Mux(cs_is_jalr,
      CFI_JALR,
    Mux(cs_is_jal,
      CFI_JAL,
    Mux(cs_is_br,
      CFI_BR,
      CFI_X)))

  val br_offset = Cat(io.inst(7), io.inst(30,25), io.inst(11,8), 0.U(1.W))

}
