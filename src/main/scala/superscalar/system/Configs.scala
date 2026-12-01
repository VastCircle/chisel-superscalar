package superscalar.system

import org.chipsalliance.cde.config.Config

import freechips.rocketchip.devices.tilelink.BootROMLocated
import freechips.rocketchip.subsystem._
import freechips.rocketchip.system.BaseConfig

import superscalar.subsystem.{SuperscalarCrossingParams, SuperscalarTileAttachParams}
import superscalar.common.{SSCoreConfigs, StorageType}
import superscalar.tile.{SuperscalarCoreParams, SuperscalarTileParams}

private object BootRomCompat {
  private val bootRomImagePath = "./bootrom/bootrom.img"

  // Local Mill builds and the vendored Chipyard tree use different BootROMParams
  // signatures, but both keep contentFileName as the final case-class field.
  def overrideContentFileName[A <: Product](params: A): A = {
    val args = params.productIterator.toArray
    require(args.nonEmpty, s"Unexpected BootROM params shape: ${params.getClass.getName}")

    val replacement: AnyRef = args.last match {
      case _: String => bootRomImagePath
      case null => bootRomImagePath
      case wrapper =>
        val ctor = wrapper.getClass.getConstructors.find(_.getParameterCount == 1).getOrElse {
          throw new IllegalStateException(
            s"Unsupported BootROM content wrapper: ${wrapper.getClass.getName}"
          )
        }
        ctor.newInstance(bootRomImagePath).asInstanceOf[AnyRef]
    }

    args(args.length - 1) = replacement

    val copyMethod = params.getClass.getMethods.find { method =>
      method.getName == "copy" && method.getParameterCount == args.length
    }.getOrElse {
      throw new IllegalStateException(
        s"Unable to locate copy method for ${params.getClass.getName}"
      )
    }

    copyMethod.invoke(params, args.map(_.asInstanceOf[AnyRef]): _*).asInstanceOf[A]
  }
}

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

class WithSuperscalarDifftest(
  enabled: Boolean,
  location: HierarchicalLocation = InSubsystem
) extends Config((site, here, up) => {
  case TilesLocated(`location`) =>
    up(TilesLocated(`location`)).map {
      case params: SuperscalarTileAttachParams =>
        params.copy(
          tileParams = params.tileParams.copy(
            core = params.tileParams.core.copy(
              ss = params.tileParams.core.ss.copy(enableDifftest = enabled)
            )
          )
        )
      case other => other
    }
})

class WithSuperscalarStorage(
  storageType: StorageType,
  location: HierarchicalLocation = InSubsystem
) extends Config((site, here, up) => {
  case TilesLocated(`location`) =>
    up(TilesLocated(`location`)).map {
      case params: SuperscalarTileAttachParams =>
        params.copy(
          tileParams = params.tileParams.copy(
            core = params.tileParams.core.copy(
              ss = params.tileParams.core.ss.copy(storageType = storageType)
            )
          )
        )
      case other => other
    }
})

class WithSuperscalarCoreProfile(
  profile: String,
  location: HierarchicalLocation = InSubsystem
) extends Config((site, here, up) => {
  case TilesLocated(`location`) =>
    up(TilesLocated(`location`)).map {
      case params: SuperscalarTileAttachParams =>
        params.copy(
          tileParams = params.tileParams.copy(
            core = params.tileParams.core.copy(
              ss = SSCoreConfigs(profile, params.tileParams.core.ss)
            )
          )
        )
      case other => other
    }
})

class SuperscalarBringupConfig extends Config(
  new Config((site, here, up) => {
    case BootROMLocated(InSubsystem) =>
      up(BootROMLocated(InSubsystem)).map(BootRomCompat.overrideContentFileName(_))
  }) ++
  new WithSuperscalarUART(address = 0x10000000L) ++
  new WithNSuperscalarCores(1) ++
  new WithCoherentBusTopology ++
  new BaseConfig
)
