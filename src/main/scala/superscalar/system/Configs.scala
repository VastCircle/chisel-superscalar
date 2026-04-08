package superscalar.system

import org.chipsalliance.cde.config.Config

import freechips.rocketchip.devices.tilelink.{BootROMLocated, BootROMParams}
import freechips.rocketchip.subsystem._
import freechips.rocketchip.system.BaseConfig
import freechips.rocketchip.util.SystemFileName

import superscalar.subsystem.{SuperscalarCrossingParams, SuperscalarTileAttachParams}
import superscalar.tile.{SuperscalarCoreParams, SuperscalarTileParams}

class WithNSuperscalarCores(
  n: Int,
  location: HierarchicalLocation,
  crossing: SuperscalarCrossingParams
) extends Config((site, here, up) => {
  case TilesLocated(`location`) => {
    val prev = up(TilesLocated(`location`))
    val idOffset = up(NumTiles)
    List.tabulate(n) { i =>
      SuperscalarTileAttachParams(
        SuperscalarTileParams(
          core = SuperscalarCoreParams(),
          tileId = i + idOffset
        ),
        crossing
      )
    } ++ prev
  }
  case NumTiles => up(NumTiles) + n
}) {
  def this(n: Int, location: HierarchicalLocation = InSubsystem) = this(
    n,
    location,
    SuperscalarCrossingParams(
      master = HierarchicalElementMasterPortParams.locationDefault(location),
      slave = HierarchicalElementSlavePortParams.locationDefault(location),
      mmioBaseAddressPrefixWhere = location match {
        case InSubsystem => CBUS
        case InCluster(clusterId) => CCBUS(clusterId)
      }
    )
  )
}

class SuperscalarBringupConfig extends Config(
  new Config((site, here, up) => {
    case BootROMLocated(InSubsystem) =>
      up(BootROMLocated(InSubsystem)).map(_.copy(
        contentFileName = SystemFileName("./generators/rocket-chip/bootrom/bootrom.img")
      ))
  }) ++
  new WithNSuperscalarCores(1) ++
  new WithCoherentBusTopology ++
  new BaseConfig
)
