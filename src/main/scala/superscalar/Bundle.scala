package superscalar


import chisel3._
import chisel3.util._
import org.chipsalliance.cde.config.Parameters
import superscalar.common._

import superscalar.frontend._
import bus.simplebus.SimpleBusCmd
import superscalar.backend.BackendBundles.CommitSignal



class CommitBundle(implicit p: Parameters) extends SSBundle {
  val pc = UInt(ssParams.xlen.W)
  val ftq_ptr = new FtqPtr
}


class BackendtoFrontendIO(implicit p: Parameters) extends SSBundle {
  val redirect = Valid(new RedirectBundle)
  val commit = Vec(ssParams.commitWidth, new CommitSignal)
}


class FTQtoBackendIO(implicit p: Parameters) extends SSBundle {
  // 这个包含1.单条指令的握手  整组指令的握手
  val ibuf = Vec(ssParams.decodeWidth, Decoupled(new IBufEntry))
}

class MemReq (implicit p: Parameters) extends SSBundle {
  val addr = UInt(ssParams.xlen.W)
  val cmd  = SimpleBusCmd()
  val size = UInt(2.W)
  val id = UInt(ssParams.idBits.W)
}

class MemResp (implicit p: Parameters) extends SSBundle {
  val data = UInt(ssParams.xlen.W)
  val id = UInt(ssParams.idBits.W)
  val last = Bool()
}



class MemIO(implicit p: Parameters) extends SSBundle {
  val req = Decoupled(new MemReq)
  val resp = Flipped(Decoupled(new MemResp))
}









