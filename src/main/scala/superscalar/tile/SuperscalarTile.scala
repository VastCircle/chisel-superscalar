package superscalar.tile

import chisel3._
import chisel3.util.experimental.BoringUtils

import org.chipsalliance.cde.config.Parameters
import org.chipsalliance.diplomacy.DisableMonitors
import org.chipsalliance.diplomacy.lazymodule.LazyModule

import bus.tilelink.{SSTileLink, TLMasterBundleBridge}
import freechips.rocketchip.diplomacy.{IdRange, TransferSizes}
import freechips.rocketchip.interrupts.IntOutwardNode
import freechips.rocketchip.prci.ClockCrossingType
import freechips.rocketchip.resources.{Description, Resource, ResourceAddress, ResourceAnchors, ResourceBinding, ResourceBindings, SimpleDevice}
import freechips.rocketchip.subsystem.HierarchicalElementCrossingParamsLike
import freechips.rocketchip.tile.{BaseTile, BaseTileModuleImp, LookupByHartIdImpl, SinksExternalInterrupts, SourcesExternalNotifications}
import freechips.rocketchip.tilelink.{TLIdentityNode, TLMasterParameters, TLMasterPortParameters, TLMasterToSlaveTransferSizes}

import superscalar.common.SSCoreParamsKey

object SuperscalarTile {
  private def alteredParams(params: SuperscalarTileParams, p: Parameters): Parameters = {
    val ssCoreParams = params.core.toSSCoreParams(params.tileId)
    p.alterPartial { case SSCoreParamsKey => ssCoreParams }
  }
}

class SuperscalarTile private (
  val superscalarParams: SuperscalarTileParams,
  crossing: ClockCrossingType,
  lookup: LookupByHartIdImpl,
  q: Parameters)
    extends BaseTile(superscalarParams, crossing, lookup, q)
    with SinksExternalInterrupts
    with SourcesExternalNotifications {
  def this(params: SuperscalarTileParams, crossing: HierarchicalElementCrossingParamsLike, lookup: LookupByHartIdImpl)(implicit p: Parameters) =
    this(
      params,
      crossing.crossingType,
      lookup,
      SuperscalarTile.alteredParams(params, p)
    )

  val cpuDevice: SimpleDevice = new SimpleDevice("cpu", Seq("superscalar", "riscv")) {
    override def parent = Some(ResourceAnchors.cpus)
    override def describe(resources: ResourceBindings): Description = {
      val Description(name, mapping) = super.describe(resources)
      Description(name, mapping ++ cpuProperties ++ nextLevelCacheProperty ++ tileProperties)
    }
  }

  val intOutwardNode: Option[IntOutwardNode] = None
  val slaveNode = TLIdentityNode()
  val masterNode = visibilityNode

  val imemBridge = LazyModule(new TLMasterBundleBridge(TLMasterPortParameters.v1(
    clients = Seq(TLMasterParameters.v2(
      name = s"${superscalarParams.uniqueName}-imem",
      sourceId = IdRange(0, superscalarParams.core.ss.icacheMSHRs),
      requestFifo = true,
      emits = TLMasterToSlaveTransferSizes(
        get = TransferSizes(1, SSTileLink.maxTransferBytes)
      )
    ))
  )))

  val dmemBridge = LazyModule(new TLMasterBundleBridge(TLMasterPortParameters.v1(
    clients = Seq(TLMasterParameters.v1(
      name = s"${superscalarParams.uniqueName}-dmem",
      sourceId = IdRange(0, 1 << superscalarParams.core.ss.idBits),
      supportsProbe = TransferSizes(SSTileLink.maxTransferBytes, SSTileLink.maxTransferBytes)
    )),
    minLatency = 1
  )))

  val uncacheBridge = LazyModule(new TLMasterBundleBridge(TLMasterPortParameters.v1(
    clients = Seq(TLMasterParameters.v2(
      name = s"${superscalarParams.uniqueName}-uncache",
      sourceId = IdRange(0, 1),
      requestFifo = true,
      emits = TLMasterToSlaveTransferSizes(
        get = TransferSizes(1, SSTileLink.beatBytes),
        putPartial = TransferSizes(1, SSTileLink.beatBytes)
      )
    )),
    minLatency = 1
  )))

  val ptwBridge = LazyModule(new TLMasterBundleBridge(TLMasterPortParameters.v1(
    clients = Seq(TLMasterParameters.v2(
      name = s"${superscalarParams.uniqueName}-ptw",
      sourceId = IdRange(0, 1),
      requestFifo = true,
      emits = TLMasterToSlaveTransferSizes(
        get = TransferSizes(SSTileLink.beatBytes, SSTileLink.beatBytes)
      )
    )),
    minLatency = 1
  )))

  tlMasterXbar.node := imemBridge.node
  tlMasterXbar.node := dmemBridge.node
  tlMasterXbar.node := uncacheBridge.node
  tlMasterXbar.node := ptwBridge.node
  tlOtherMastersNode := tlMasterXbar.node
  masterNode :=* tlOtherMastersNode
  DisableMonitors { implicit p => tlSlaveXbar.node :*= slaveNode }

  ResourceBinding {
    Resource(cpuDevice, "reg").bind(ResourceAddress(tileId))
  }

  override lazy val module = new SuperscalarTileModuleImp(this)
}

class SuperscalarTileModuleImp(outer: SuperscalarTile) extends BaseTileModuleImp(outer) {
  val core = Module(new _root_.superscalar.Core()(outer.p))
  val start = RegNext(true.B, init = false.B)

  core.io.imem <> outer.imemBridge.module.io.tl
  core.io.dmem <> outer.dmemBridge.module.io.tl
  core.io.uncache_mem <> outer.uncacheBridge.module.io.tl
  core.io.ptw_mem <> outer.ptwBridge.module.io.tl
  core.io.hart_id := outer.hartIdSinkNode.bundle
  core.io.init_pc := outer.resetVectorSinkNode.bundle
  core.io.start := start
  outer.decodeCoreInterrupts(core.io.interrupts)
  val clint_time = WireDefault(0.U(64.W))
  BoringUtils.addSink(clint_time, "clint_mtime", disableDedup = true)
  core.io.time.valid := true.B
  core.io.time.bits := clint_time
  BoringUtils.addSource(
    core.io.branch_prediction_perf,
    "superscalar_branch_prediction_perf",
    disableDedup = true
  )

  require(core.io.hart_id.getWidth >= outer.hartIdSinkNode.bundle.getWidth,
    s"core hartId wire (${core.io.hart_id.getWidth}b) truncates external hartId wire (${outer.hartIdSinkNode.bundle.getWidth}b)")
  require(core.io.init_pc.getWidth >= outer.resetVectorSinkNode.bundle.getWidth,
    s"core initPC wire (${core.io.init_pc.getWidth}b) truncates reset vector wire (${outer.resetVectorSinkNode.bundle.getWidth}b)")

  outer.traceSourceNode.bundle := 0.U.asTypeOf(outer.traceSourceNode.bundle)
  outer.traceCoreSourceNode.bundle := 0.U.asTypeOf(outer.traceCoreSourceNode.bundle)
  outer.bpwatchSourceNode.bundle := 0.U.asTypeOf(outer.bpwatchSourceNode.bundle)

  outer.reportHalt(None)
  outer.reportCease(None)
  outer.reportWFI(None)
}
