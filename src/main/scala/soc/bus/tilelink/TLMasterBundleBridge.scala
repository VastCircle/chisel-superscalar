package bus.tilelink

import chisel3._

import org.chipsalliance.cde.config.Parameters
import org.chipsalliance.diplomacy.lazymodule.{LazyModule, LazyModuleImp}

import freechips.rocketchip.tilelink.{TLClientNode, TLMasterPortParameters}

class TLMasterBundleBridge(portParams: TLMasterPortParameters)(implicit p: Parameters) extends LazyModule {
  val node = TLClientNode(Seq(portParams))

  lazy val module = new Impl
  class Impl extends LazyModuleImp(this) {
    private val (out, _) = node.out(0)
    val io = IO(new Bundle {
      val tl = Flipped(chiselTypeOf(out))
    })

    out <> io.tl
  }
}
