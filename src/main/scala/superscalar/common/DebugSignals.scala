package superscalar.common

import chisel3._
import chisel3.util._
import org.chipsalliance.cde.config.Parameters
import superscalar.backend.BackendParams

class LoadUnitDebugSignals extends Bundle {
  val stage_valid = UInt(4.W)
  val stage_ready = UInt(4.W)
  val stage_vaddr = Vec(4, UInt(64.W))
  val stage_paddr = Vec(4, UInt(64.W))
  val status = UInt(16.W)
  val replay_cause = UInt(4.W)
}

class MguDebugSignals extends Bundle {
  val req_valid = Bool()
  val req_ready = Bool()
  val req_pc = UInt(64.W)
  val mul_stage_valid = UInt(3.W)
  val div_req_ready = Bool()
  val div_resp_valid = Bool()
  val writeback_valid = Bool()
  val writeback_pc = UInt(64.W)
}

class IssueQueueDebugSignals(
  numEntries: Int,
  issueWidth: Int,
  robPtrWidth: Int,
  pregWidth: Int
) extends Bundle {
  val div_candidate_valid = Bool()
  val div_candidate_index = UInt(log2Ceil(numEntries).max(1).W)
  val div_candidate_pc = UInt(64.W)
  val div_candidate_rob_ptr = UInt(robPtrWidth.W)
  val div_candidate_psrc1 = UInt(pregWidth.W)
  val div_candidate_psrc2 = UInt(pregWidth.W)
  val div_candidate_fu_mask = UInt(FC_SZ.W)
  val div_candidate_source_ready = UInt(2.W)
  val div_candidate_wakeup = UInt(2.W)
  val div_candidate_issue_ready = Bool()
  val div_candidate_port_match = UInt(issueWidth.W)
  val div_candidate_port_eligible = UInt(issueWidth.W)
  val div_candidate_port_mask = UInt(issueWidth.W)
  val port_valid = UInt(issueWidth.W)
  val port_ready = UInt(issueWidth.W)
}

class RobHeadDebugSignals(implicit p: Parameters) extends SSBundle {
  val ptr = UInt((log2Ceil(ssParams.robSize) + 1).W)
  val pc = UInt(64.W)
  val inst = UInt(32.W)
  // {empty, walk, redirect, valid, executed, exception, uses_stq}
  val flags = UInt(7.W)
  val stq_ptr = UInt((log2Ceil(ssParams.storeQueueSize) + 1).W)
}

class StoreUnitDebugSignals(implicit p: Parameters) extends SSBundle {
  private val robPtrWidth = log2Ceil(ssParams.robSize) + 1
  private val stqPtrWidth = log2Ceil(ssParams.storeQueueSize) + 1

  // [0:1] replay valid/ready, followed by S0-S3 and SQ/writeback status.
  val control = UInt(26.W)
  val stage_pc = Vec(4, UInt(64.W))
  val stage_vaddr = Vec(3, UInt(ssParams.vaddrBitsExtended.W))
  val stage_paddr = UInt(32.W)
  val stage_rob_ptr = Vec(4, UInt(robPtrWidth.W))
  val stage_stq_ptr = Vec(4, UInt(stqPtrWidth.W))
}

class StoreQueueDebugSignals(size: Int)(implicit p: Parameters) extends SSBundle {
  private val ptrWidth = log2Ceil(size) + 1
  private val robPtrWidth = log2Ceil(ssParams.robSize) + 1
  private val stqPtrWidth = log2Ceil(ssParams.storeQueueSize) + 1
  private val dgenPorts = BackendParams().numLsuExu

  // Entry vectors are ordered with entry 0 in bit 0.
  val valid = UInt(size.W)
  val committed = UInt(size.W)
  val vaddr_valid = UInt(size.W)
  val paddr_valid = UInt(size.W)
  val data_valid = UInt(size.W)
  val alloc_ptr = UInt(ptrWidth.W)
  val drain_ptr = UInt(ptrWidth.W)
  // Bit 0=head-can-drain, 1=head-to-SBuffer, 2=head-to-uncache,
  // 3:4=SBuffer valid/ready, 5:6=uncache valid/ready, 7=replay valid,
  // 8=commit, 9=allocate, 10:11=address-update valid/ready,
  // 12:13=DGEN valid/ready, 14=redirect, 15=any SQ entry valid.
  val control = UInt(16.W)
  val head_pc = UInt(64.W)
  val head_rob_ptr = UInt(robPtrWidth.W)
  val head_stq_ptr = UInt(stqPtrWidth.W)
  val head_vaddr = UInt(ssParams.vaddrBitsExtended.W)
  val head_paddr = UInt(32.W)
  val head_data = UInt(ssParams.xlen.W)
  val head_mask = UInt((ssParams.xlen / 8).W)
  val dgen_valid = UInt(dgenPorts.W)
  val dgen_ready = UInt(dgenPorts.W)
  val dgen_index = UInt(log2Ceil(ssParams.storeQueueSize).W)
  val dgen_data = UInt(ssParams.xlen.W)
}

class SBufferDebugSignals(size: Int)(implicit p: Parameters) extends SSBundle {
  private val indexWidth = log2Ceil(size)

  val state = UInt(2.W)
  val entry_valid = UInt(size.W)
  val entry_inflight = UInt(size.W)
  val entry_same_block = UInt(size.W)
  // [0:11] enq valid/ready, DCache valid/ready, response valid/replay/hit/refill,
  //         read-fire, DCache-fire, empty, flush.
  val control = UInt(12.W)
  val enq_paddr = UInt(32.W)
  val enq_data = UInt(ssParams.xlen.W)
  val enq_mask = UInt((ssParams.xlen / 8).W)
  val dcache_paddr = UInt(32.W)
  val dcache_id = UInt(indexWidth.W)
  val response_id = UInt(indexWidth.W)
}

class StorePathDebugSignals(implicit p: Parameters) extends SSBundle {
  private val backendParams = BackendParams()

  val unit = Vec(backendParams.numStorePipe, new StoreUnitDebugSignals)
  val queue = new StoreQueueDebugSignals(backendParams.storeQueueSize)
  val sbuffer = new SBufferDebugSignals(backendParams.sbufferSize)
}

class BackendDebugSignals(implicit p: Parameters) extends SSBundle {
  val commit_valid = Bool()
  val commit_pc = UInt(64.W)
  val load = new LoadUnitDebugSignals
  val mgu = new MguDebugSignals
  val issue = new IssueQueueDebugSignals(
    ssParams.issueParams.find(_.iqType == superscalar.common.IQ_INT).get.numEntries,
    ssParams.issueParams.find(_.iqType == superscalar.common.IQ_INT).get.issueWidth,
    log2Ceil(ssParams.robSize) + 1,
    log2Ceil(ssParams.numPregs)
  )
  val rob_head = new RobHeadDebugSignals
  val store = new StorePathDebugSignals
}

class U280DebugSignals(implicit p: Parameters) extends SSBundle {
  val backend = new BackendDebugSignals
  val no_commit_cycles = UInt(32.W)
  val last_commit_pc = UInt(64.W)
  val stall_trigger = Bool()
}
