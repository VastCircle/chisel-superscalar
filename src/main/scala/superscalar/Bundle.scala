package superscalar


import chisel3._
import chisel3.util._
import org.chipsalliance.cde.config.Parameters
import superscalar.common._

import superscalar.frontend._


class CommitBundle(implicit p: Parameters) extends SSBundle {
  val pc = UInt(ssParams.xlen.W)
}





class BackendtoFrontendIO(implicit p: Parameters) extends SSBundle {
  val redirect = Valid(new RedirectBundle)
  val commit = Valid(new CommitBundle)
}


class FTQtoBackendIO(implicit p: Parameters) extends SSBundle {
  val ibuf = Decoupled(Vec(ssParams.decodeWidth, new IBufEntry))
}


class MemIO(implicit p: Parameters) extends SSBundle {
  val req = Decoupled(new MemReq)
  val resp = Flipped(Decoupled(new MemResp))
}









