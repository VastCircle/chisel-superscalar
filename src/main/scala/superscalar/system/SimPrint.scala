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
    val outValid = IO(Output(Bool()))
    val outCh = IO(Output(UInt(8.W)))

    withClockAndReset(clock, reset) {
      val outValidReg = RegInit(false.B)
      val outChReg = RegInit(0.U(8.W))

      val txWrite = Wire(Decoupled(UInt(8.W)))
      txWrite.ready := true.B

      when (txWrite.fire) {
        outValidReg := true.B
        outChReg := txWrite.bits
      }.otherwise {
        outValidReg := false.B
      }

      outValid := outValidReg
      outCh := outChReg

      node.regmap(
        0x00 -> Seq(RegField.w(8, txWrite))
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

  val simPrintUart = simPrint.map { simPrint =>
    InModuleBody {
      val uart = IO(Output(new SimPrintIO)).suggestName("sim_print_uart")
      uart.valid := simPrint.module.outValid
      uart.ch := simPrint.module.outCh
      uart
    }
  }
}

class WithSimPrint(address: BigInt = 0x10000000L) extends Config((site, here, up) => {
  case SimPrintKey => Some(SimPrintParams(address = address))
})
