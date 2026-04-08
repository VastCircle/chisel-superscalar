package superscalar.subsystem

import org.chipsalliance.cde.config.Parameters

import freechips.rocketchip.devices.debug.HasPeripheryDebug
import freechips.rocketchip.devices.tilelink.{CanHavePeripheryCLINT, CanHavePeripheryPLIC}
import freechips.rocketchip.prci.{ClockCrossingType, NoResetCrossing, ResetCrossingType, SynchronousCrossing}
import freechips.rocketchip.subsystem._

import superscalar.tile.{SuperscalarTile, SuperscalarTileParams}

case class SuperscalarCrossingParams(
  crossingType: ClockCrossingType = SynchronousCrossing(),
  master: HierarchicalElementPortParamsLike = HierarchicalElementMasterPortParams(),
  slave: HierarchicalElementSlavePortParams = HierarchicalElementSlavePortParams(),
  mmioBaseAddressPrefixWhere: TLBusWrapperLocation = CBUS,
  resetCrossingType: ResetCrossingType = NoResetCrossing(),
  forceSeparateClockReset: Boolean = false
) extends HierarchicalElementCrossingParamsLike

case class SuperscalarTileAttachParams(
  tileParams: SuperscalarTileParams,
  crossingParams: SuperscalarCrossingParams
) extends CanAttachTile {
  type TileType = SuperscalarTile
}

trait HasSuperscalarTiles {
  this: BaseSubsystem with InstantiatesHierarchicalElements =>
  val superscalarTiles = totalTiles.values.collect { case t: SuperscalarTile => t }
}

class SuperscalarSubsystem(implicit p: Parameters) extends BaseSubsystem
    with InstantiatesHierarchicalElements
    with HasTileNotificationSinks
    with HasTileInputConstants
    with CanHavePeripheryCLINT
    with CanHavePeripheryPLIC
    with HasPeripheryDebug
    with HasHierarchicalElementsRootContext
    with HasHierarchicalElements
    with HasSuperscalarTiles {
  override lazy val module = new SuperscalarSubsystemModuleImp(this)
}

class SuperscalarSubsystemModuleImp[+L <: SuperscalarSubsystem](_outer: L) extends BaseSubsystemModuleImp(_outer)
    with HasHierarchicalElementsRootContextModuleImp {
  override lazy val outer = _outer
}
