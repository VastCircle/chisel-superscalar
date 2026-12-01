package superscalar.common

import chisel3._
import chisel3.util._
import org.chipsalliance.cde.config.Parameters
import superscalar.backend.BackendParams

class LoadUnitDebugSignals extends Bundle {
  val stageValid = UInt(4.W)
  val stageReady = UInt(4.W)
  val stageVaddr = Vec(4, UInt(64.W))
  val stagePaddr = Vec(4, UInt(64.W))
  val status = UInt(16.W)
  val replayCause = UInt(4.W)
}

class MguDebugSignals extends Bundle {
  val reqValid = Bool()
  val reqReady = Bool()
  val reqPc = UInt(64.W)
  val mulStageValid = UInt(3.W)
  val divReqReady = Bool()
  val divRespValid = Bool()
  val writebackValid = Bool()
  val writebackPc = UInt(64.W)
}

class IssueQueueDebugSignals(
  numEntries: Int,
  issueWidth: Int,
  robPtrWidth: Int,
  pregWidth: Int
) extends Bundle {
  val divCandidateValid = Bool()
  val divCandidateIndex = UInt(log2Ceil(numEntries).max(1).W)
  val divCandidatePc = UInt(64.W)
  val divCandidateRobPtr = UInt(robPtrWidth.W)
  val divCandidatePsrc1 = UInt(pregWidth.W)
  val divCandidatePsrc2 = UInt(pregWidth.W)
  val divCandidateFuMask = UInt(FC_SZ.W)
  val divCandidateSourceReady = UInt(2.W)
  val divCandidateWakeup = UInt(2.W)
  val divCandidateIssueReady = Bool()
  val divCandidatePortMatch = UInt(issueWidth.W)
  val divCandidatePortEligible = UInt(issueWidth.W)
  val divCandidatePortMask = UInt(issueWidth.W)
  val portValid = UInt(issueWidth.W)
  val portReady = UInt(issueWidth.W)
}

class RobHeadDebugSignals(implicit p: Parameters) extends SSBundle {
  val ptr = UInt((log2Ceil(ssParams.robSize) + 1).W)
  val pc = UInt(64.W)
  val inst = UInt(32.W)
  // {empty, walk, redirect, valid, executed, exception, uses_stq}
  val flags = UInt(7.W)
  val stqPtr = UInt((log2Ceil(ssParams.storeQueueSize) + 1).W)
}

class StoreUnitDebugSignals(implicit p: Parameters) extends SSBundle {
  private val robPtrWidth = log2Ceil(ssParams.robSize) + 1
  private val stqPtrWidth = log2Ceil(ssParams.storeQueueSize) + 1

  // [0:1] replay valid/ready, followed by S0-S3 and SQ/writeback status.
  val control = UInt(26.W)
  val stagePc = Vec(4, UInt(64.W))
  val stageVaddr = Vec(3, UInt(ssParams.vaddrBitsExtended.W))
  val stagePaddr = UInt(32.W)
  val stageRobPtr = Vec(4, UInt(robPtrWidth.W))
  val stageStqPtr = Vec(4, UInt(stqPtrWidth.W))
}

class StoreQueueDebugSignals(size: Int)(implicit p: Parameters) extends SSBundle {
  private val ptrWidth = log2Ceil(size) + 1
  private val robPtrWidth = log2Ceil(ssParams.robSize) + 1
  private val stqPtrWidth = log2Ceil(ssParams.storeQueueSize) + 1
  private val dgenPorts = BackendParams().numLsuExu

  // Entry vectors are ordered with entry 0 in bit 0.
  val valid = UInt(size.W)
  val committed = UInt(size.W)
  val vaddrValid = UInt(size.W)
  val paddrValid = UInt(size.W)
  val dataValid = UInt(size.W)
  val allocPtr = UInt(ptrWidth.W)
  val drainPtr = UInt(ptrWidth.W)
  // Bit 0=head-can-drain, 1=head-to-SBuffer, 2=head-to-uncache,
  // 3:4=SBuffer valid/ready, 5:6=uncache valid/ready, 7=replay valid,
  // 8=commit, 9=allocate, 10:11=address-update valid/ready,
  // 12:13=DGEN valid/ready, 14=redirect, 15=any SQ entry valid.
  val control = UInt(16.W)
  val headPc = UInt(64.W)
  val headRobPtr = UInt(robPtrWidth.W)
  val headStqPtr = UInt(stqPtrWidth.W)
  val headVaddr = UInt(ssParams.vaddrBitsExtended.W)
  val headPaddr = UInt(32.W)
  val headData = UInt(ssParams.xlen.W)
  val headMask = UInt((ssParams.xlen / 8).W)
  val dgenValid = UInt(dgenPorts.W)
  val dgenReady = UInt(dgenPorts.W)
  val dgenIndex = UInt(log2Ceil(ssParams.storeQueueSize).W)
  val dgenData = UInt(ssParams.xlen.W)
}

class SBufferDebugSignals(size: Int)(implicit p: Parameters) extends SSBundle {
  private val indexWidth = log2Ceil(size)

  val state = UInt(2.W)
  val entryValid = UInt(size.W)
  val entryInflight = UInt(size.W)
  val entrySameBlock = UInt(size.W)
  // [0:11] enq valid/ready, DCache valid/ready, response valid/replay/hit/refill,
  //         read-fire, DCache-fire, empty, flush.
  val control = UInt(12.W)
  val enqPaddr = UInt(32.W)
  val enqData = UInt(ssParams.xlen.W)
  val enqMask = UInt((ssParams.xlen / 8).W)
  val dcachePaddr = UInt(32.W)
  val dcacheId = UInt(indexWidth.W)
  val responseId = UInt(indexWidth.W)
}

class StorePathDebugSignals(implicit p: Parameters) extends SSBundle {
  private val backendParams = BackendParams()

  val unit = Vec(backendParams.numStorePipe, new StoreUnitDebugSignals)
  val queue = new StoreQueueDebugSignals(backendParams.storeQueueSize)
  val sbuffer = new SBufferDebugSignals(backendParams.sbufferSize)
}

class BackendDebugSignals(implicit p: Parameters) extends SSBundle {
  val commitValid = Bool()
  val commitPc = UInt(64.W)
  val load = new LoadUnitDebugSignals
  val mgu = new MguDebugSignals
  val issue = new IssueQueueDebugSignals(
    ssParams.issueParams.find(_.iqType == superscalar.common.IQ_INT).get.numEntries,
    ssParams.issueParams.find(_.iqType == superscalar.common.IQ_INT).get.issueWidth,
    log2Ceil(ssParams.robSize) + 1,
    log2Ceil(ssParams.numPregs)
  )
  val robHead = new RobHeadDebugSignals
  val store = new StorePathDebugSignals
}

class U280DebugSignals(implicit p: Parameters) extends SSBundle {
  val backend = new BackendDebugSignals
  val noCommitCycles = UInt(32.W)
  val lastCommitPc = UInt(64.W)
  val stallTrigger = Bool()
}
