package superscalar.backend.exu

import chisel3._
import chisel3.util._
import org.chipsalliance.cde.config.Parameters
import superscalar.common._
import superscalar.backend.BackendParams
import superscalar.backend.BackendBundles.ExuOutBundle
import superscalar.BranchPredictionPerfEvents
import superscalar.RedirectBundle

/**
 * Execution Unit Bundles
 * 定义执行单元的核心接口和数据结构
 * 
 */

/**
 * RegisterReadResp - 寄存器读取响应
 * 从 DataPath 的寄存器读取阶段传递给执行单元的数据
 * 
 */
class RegisterReadResp(implicit p: Parameters) extends SSBundle {
  val uop = new MicroOp()                  // 微操作
  val prs1_data = UInt(ssParams.xlen.W)    // 物理源操作数 1
  val prs2_data = UInt(ssParams.xlen.W)    // 物理源操作数 2
  val prs3_data = UInt(ssParams.xlen.W)    // 物理源操作数 3（用于某些指令，如 FMA）
}

/**
 * WriteBackReq - 写回请求
 * 执行单元完成计算后输出的写回请求
 * 
 */
// class WriteBackReq(implicit p: Parameters) extends SSBundle {
//   val uop = new MicroOp()                                    // 微操作（包含 pdst 等信息）
//   val data = UInt(ssParams.xlen.W)                           // 结果数据
//   val redirect = Bool()                                      // 是否需要重定向（分支指令）
//   val redirect_pc = UInt(ssParams.vaddrBitsExtended.W)        // 重定向目标地址
//   val debug_pc = UInt(ssParams.vaddrBitsExtended.W)           // 调试 PC
// }

/**
 * BypassData - 前递数据
 * 用于数据前递网络，在执行阶段就将结果传递给后续指令
 * 
 */
class BypassData(implicit p: Parameters) extends SSBundle {
  private val backendParams = BackendParams()
  
  val pdest = UInt(backendParams.pregIdxWidth.W)    // 目的寄存器号
  val data = UInt(ssParams.xlen.W)                  // 数据
}

/**
 * MemoryRequest - 访存请求
 * AGU 生成的访存请求，传递给 LSU 模块
 * 
 */
class MemoryRequest(implicit p: Parameters) extends SSBundle {
  val uop  = new MicroOp()                                   // 微操作（包含 pdst 等信息）
  val vaddr = UInt(ssParams.vaddrBitsExtended.W)              // 访存地址
  val paddr = UInt(ssParams.vaddrBitsExtended.W)              // 访存地址
  val paddr_valid = Bool()                                      // 访存地址是否为物理地址
  val data = UInt(ssParams.xlen.W)                           // Store 数据
}

/**
 * ExuIO - 执行单元通用接口
 * 所有执行单元（AluExu, BruExu, AguExu）共享的统一接口
 * 
 */
class ExuIO(implicit p: Parameters) extends baseExuIO {
  // 输入：来自 DataPath 的寄存器读取响应
  val req = Flipped(Decoupled(new RegisterReadResp))
  
  // 输出：写回请求
  val writeBack = Valid(new ExuOutBundle)
  
}

class BruExuIO(implicit p: Parameters) extends ExuIO {
  val branchPredictionPerf = Output(new BranchPredictionPerfEvents)
  // The writeback stage is owned by BruUnit. Backend supplies the current
  // global redirect so the unit can suppress flushed results internally.
  val redirect = Flipped(Valid(new RedirectBundle))
  val redirectCandidate = Valid(new RedirectBundle)
}

class MguExuIO(implicit p: Parameters) extends baseExuIO {
  // 输入：来自 DataPath 的寄存器读取响应
  val req = Flipped(Decoupled(new RegisterReadResp))
  
  // 输出：写回请求
  val writeBack = Valid(new ExuOutBundle)

  val redirect = Flipped(Valid(new RedirectBundle))
  
}

/**
 * AguExuIO - AGU 执行单元专用接口
 * AGU 需要额外的访存请求输出端口
 */
class AguExuIO(implicit p: Parameters) extends baseExuIO {
  // 输入：来自 DataPath 的寄存器读取响应
  val req = Flipped(Decoupled(new RegisterReadResp))
  
  // 输出：访存请求到 LSU
  val memReq = Decoupled(new MemoryRequest)

  

}


trait baseExuIO extends SSBundle {
  val fu_type = Output(Vec(FC_SZ, Bool()))
}
