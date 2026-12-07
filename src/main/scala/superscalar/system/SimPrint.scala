package superscalar.system

import chisel3._
import chisel3.util._
import freechips.rocketchip.diplomacy._
import freechips.rocketchip.prci.{ClockSinkDomain, ClockSinkParameters}
import freechips.rocketchip.regmapper.RegField
import freechips.rocketchip.resources.SimpleDevice
import freechips.rocketchip.subsystem.{BaseSubsystem, PBUS}
import freechips.rocketchip.tilelink.{TLFragmenter, TLRegisterNode}
import org.chipsalliance.cde.config.{Config, Field, Parameters}

case class SimPrintParams(
  address: BigInt = 0x10000000L
)

case object SimPrintKey extends Field[Option[SimPrintParams]](None)

class SimPrintIO extends Bundle {
  val valid = Output(Bool())
  val ch = Output(UInt(8.W))
}

class SimPrintTL(params: SimPrintParams, beatBytes: Int)(implicit p: Parameters) extends ClockSinkDomain(ClockSinkParameters())(p) {
  val device = new SimpleDevice("sim-print", Seq("superscalar,sim-print0"))
  val node = TLRegisterNode(
    address = Seq(AddressSet(params.address, 0xfff)),
    device = device,
    deviceKey = "reg/control",
    beatBytes = beatBytes
  )

  override lazy val module = new SimPrintTLModule
  class SimPrintTLModule extends Impl {
    val out_valid = IO(Output(Bool()))
    val out_ch = IO(Output(UInt(8.W)))

    withClockAndReset(clock, reset) {
      val out_valid_reg = RegInit(false.B)
      val out_ch_reg = RegInit(0.U(8.W))

      val tx_write = Wire(Decoupled(UInt(8.W)))
      tx_write.ready := true.B

      when (tx_write.fire) {
        out_valid_reg := true.B
        out_ch_reg := tx_write.bits
      }.otherwise {
        out_valid_reg := false.B
      }

      out_valid := out_valid_reg
      out_ch := out_ch_reg

      node.regmap(
        0x00 -> Seq(RegField.w(8, tx_write))
      )
    }
  }
}

trait CanHavePeripherySimPrint { this: BaseSubsystem =>
  private val portName = "sim_print"
  private val pbus = locateTLBusWrapper(PBUS)

  val simPrint = p(SimPrintKey).map { params =>
    val simPrint = LazyModule(new SimPrintTL(params, pbus.beatBytes)(p))
    simPrint.clockNode := pbus.fixedClockNode
    pbus.coupleTo(portName) {
      simPrint.node := TLFragmenter(pbus.beatBytes, pbus.blockBytes) := _
    }
    simPrint
  }

  val sim_print_uart = simPrint.map { simPrint =>
    InModuleBody {
      val uart = IO(Output(new SimPrintIO)).suggestName("sim_print_uart")
      uart.valid := simPrint.module.out_valid
      uart.ch := simPrint.module.out_ch
      uart
    }
  }
}

class WithSimPrint(address: BigInt = 0x10000000L) extends Config((site, here, up) => {
  case SimPrintKey => Some(SimPrintParams(address = address))
})
