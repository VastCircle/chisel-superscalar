package superscalar.tile

import org.chipsalliance.cde.config.Parameters

import freechips.rocketchip.prci.ClockSinkParameters
import freechips.rocketchip.rocket.{BTBParams, DCacheParams, ICacheParams, MulDivParams}
import freechips.rocketchip.subsystem.HierarchicalElementCrossingParamsLike
import freechips.rocketchip.tile.{CoreParams, FPUParams, InstantiableTileParams, LookupByHartIdImpl}

import superscalar.common.SSCoreParams

case class SuperscalarCoreParams(
  ss: SSCoreParams = SSCoreParams(),
  bootFreqHz: BigInt = BigInt(100000000),
  useUser: Boolean = true,
  useCompressed: Boolean = true,
  mulDiv: Option[MulDivParams] = Some(MulDivParams()),
  fpu: Option[FPUParams] = None
) extends CoreParams {
  // Privilege modes and instruction-set capabilities.
  val useVM = true
  val useHypervisor = false
  val useSupervisor = true
  val useDebug = false
  val useAtomics = true
  val useAtomicsOnlyForIO = false
  val useRVE = false
  val useConditionalZero = false
  val useZba = false
  val useZbb = false
  val useZbs = false

  // Frontend and retirement widths exposed to the Rocket Chip integration.
  val fetchWidth = ss.fetchWidth
  val decodeWidth = ss.decodeWidth
  val retireWidth = ss.commitWidth
  val instBits = 32

  // Interrupts, protection and debug capabilities.
  val nLocalInterrupts = 0
  val useNMI = false
  val nPMPs = 8
  val pmpGranularity = 4
  val nBreakpoints = 0
  val useBPWatch = false
  val mcontextWidth = 0
  val scontextWidth = 0

  // Architectural counters and optional state.
  val nPerfCounters = 0
  val haveBasicCounters = true
  val haveFSDirty = false
  val misaWritable = false
  val haveCFlush = false

  // Address translation and trap-vector configuration.
  val nL2TLBEntries = 0
  val nL2TLBWays = 0
  val nPTECacheEntries = 0
  val mtvecInit = None
  val mtvecWritable = true
  val traceHasWdata = false
  val xLen = ss.xlen
  val pgLevels = 3

  def lrscCycles = 80

  def toSSCoreParams(tileId: Int): SSCoreParams = ss.copy(id = tileId)
}

case class SuperscalarTileParams(
  core: SuperscalarCoreParams = SuperscalarCoreParams(),
  icache: Option[ICacheParams] = None,
  dcache: Option[DCacheParams] = None,
  btb: Option[BTBParams] = None,
  tileId: Int = 0,
  blockerCtrlAddr: Option[BigInt] = None,
  clockSinkParams: ClockSinkParameters = ClockSinkParameters()
) extends InstantiableTileParams[SuperscalarTile] {
  val baseName = "superscalartile"
  val uniqueName = s"${baseName}_$tileId"

  def instantiate(
    crossing: HierarchicalElementCrossingParamsLike,
    lookup: LookupByHartIdImpl
  )(implicit p: Parameters): SuperscalarTile = {
    new SuperscalarTile(this, crossing, lookup)
  }
}
