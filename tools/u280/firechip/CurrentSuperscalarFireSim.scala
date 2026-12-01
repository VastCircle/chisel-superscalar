package firechip.chip

import chisel3._
import chisel3.util.experimental.BoringUtils
import org.chipsalliance.cde.config.{Config, Parameters}
import sifive.blocks.devices.uart.PeripheryUARTKey
import superscalar.BranchPredictionPerfEvents
import superscalar.common.StorageType

/** Harness for the current root RTL, including its SoC simulation taps. */
class CurrentSuperscalarFireSim(implicit p: Parameters) extends FireSim {
  private val branchPerf = WireDefault(0.U.asTypeOf(new BranchPredictionPerfEvents))
  BoringUtils.addSink(branchPerf, "superscalar_branch_prediction_perf", disableDedup = true)
}

class CurrentSuperscalarFireSimConfig extends Config(
  new Config((site, here, up) => {
    // Match the current standalone SoC software UART address, retaining one UART.
    case PeripheryUARTKey => up(PeripheryUARTKey).map(_.copy(address = BigInt("10000000", 16)))
  }) ++
  new WithDefaultFireSimBridges ++
  new WithFireSimConfigTweaks ++
  new superscalar.system.WithSuperscalarStorage(StorageType.Sram) ++
  new chipyard.config.SuperscalarChipyardNoDifftestConfig
)
