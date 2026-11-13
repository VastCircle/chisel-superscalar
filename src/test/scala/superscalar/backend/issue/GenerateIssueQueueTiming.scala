package superscalar.backend.issue

import chisel3._
import circt.stage.ChiselStage
import org.chipsalliance.cde.config.Parameters
import superscalar.common._

/** Same constant execution-port capabilities for local baseline/candidate DC. */
class IssueQueueTiming(params: IssueParams, useStaticQueue: Boolean)(implicit p: Parameters) extends SSModule {
  val io = IO(new IssueQueueIO(params))
  private val queueIO = if (useStaticQueue) Module(new StaticIssueQueue(params)).io
    else Module(new IssueQueue(params)).io
  io <> queueIO
  val capabilities = if (params.iqType == IQ_MEM) Seq(Set(FC_AGEN, FC_DGEN))
    else Seq.fill(ssParams.numALUs)(Set(FC_ALU)) ++
      Seq(Set(FC_BRU), Set(FC_CSR), Set(FC_MUL, FC_DIV))
  require(capabilities.size == params.issueWidth)
  for (port <- capabilities.indices; fu <- 0 until FC_SZ) {
    queueIO.FromDataPath(port)(fu) := capabilities(port)(fu).B
  }
}

object GenerateIssueQueueTiming extends App {
  require(args.length == 3, "usage: GenerateIssueQueueTiming static|collapsing int|mem target-dir")
  require(Set("static", "collapsing")(args(0)))
  require(Set("int", "mem")(args(1)))
  val coreParams = SSCoreConfigs("mega", SSCoreParams(enableDifftest = false))
  implicit val p: Parameters = Parameters.empty.alterPartial {
    case SSCoreParamsKey => coreParams
  }
  val params = coreParams.issueParams.find(_.iqType == (if (args(1) == "int") IQ_INT else IQ_MEM)).get
  ChiselStage.emitSystemVerilogFile(
    new IssueQueueTiming(params, args(0) == "static"),
    Array("--target-dir", args(2)),
    Array("-disable-all-randomization", "-strip-debug-info", "--lowering-options=disallowLocalVariables,noAlwaysComb")
  )
}
