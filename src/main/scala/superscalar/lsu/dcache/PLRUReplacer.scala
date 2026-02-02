package superscalar.lsu.dcache

import chisel3._
import chisel3.util._
import org.chipsalliance.cde.config.Parameters
import superscalar.common._

/**
 * PLRU (Pseudo-Least Recently Used) 替换器
 * 
 * 对于 4 路组相联的缓存，使用 3 位 PLRU 状态：
 * 
 *                     bit0
 *                    /    \
 *                   /      \
 *                bit1      bit2
 *                /  \      /  \
 *               /    \    /    \
 *             way0 way1 way2 way3
 * 
 * - bit0 = 0：最近访问了 way0 或 way1
 * - bit0 = 1：最近访问了 way2 或 way3
 * - bit1 = 0：最近访问了 way0
 * - bit1 = 1：最近访问了 way1
 * - bit2 = 0：最近访问了 way2
 * - bit2 = 1：最近访问了 way3
 * 
 */
class PLRUReplacer(numSets: Int, numWays: Int)(implicit p: Parameters) extends Module {
  require(numWays == 4, "PLRU only supports 4-way")
  
  val io = IO(new Bundle {
    // 访问接口：更新 PLRU 状态
    val access = Input(new Bundle {
      val valid = Bool()
      val set = UInt(log2Ceil(numSets).W)
      val way = UInt(log2Ceil(numWays).W)
    })
    
    // 替换接口：获取要替换的路
    val victim = new Bundle {
      val set = Input(UInt(log2Ceil(numSets).W))
      val way = Output(UInt(log2Ceil(numWays).W))
    }
  })
  
  // PLRU 状态数组：每个 set 3 位
  val plru_state = Reg(Vec(numSets, UInt(3.W)))
  
  // ========== 更新逻辑 ==========
  when (io.access.valid) {
    val state = plru_state(io.access.set)
    val new_state = MuxLookup(io.access.way, state)(Seq(
      0.U -> Cat(state(2), 1.U, 1.U),  // way0: bit0=1, bit1=1
      1.U -> Cat(state(2), 0.U, 1.U),  // way1: bit0=1, bit1=0
      2.U -> Cat(1.U, state(1), 0.U),  // way2: bit0=0, bit2=1
      3.U -> Cat(0.U, state(1), 0.U)   // way3: bit0=0, bit2=0
    ))
    plru_state(io.access.set) := new_state
  }
  
  // ========== 替换选择 ==========
  val state = plru_state(io.victim.set)
  io.victim.way := MuxCase(0.U, Seq(
    (!state(0) && !state(1)) -> 0.U,  // bit0=0, bit1=0 -> way0
    (!state(0) &&  state(1)) -> 1.U,  // bit0=0, bit1=1 -> way1
    ( state(0) && !state(2)) -> 2.U,  // bit0=1, bit2=0 -> way2
    ( state(0) &&  state(2)) -> 3.U   // bit0=1, bit2=1 -> way3
  ))
}

object PLRUReplacer {
  def apply(numSets: Int, numWays: Int)(implicit p: Parameters): PLRUReplacer = {
    Module(new PLRUReplacer(numSets, numWays))
  }
}
