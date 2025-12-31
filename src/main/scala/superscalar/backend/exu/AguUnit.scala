package superscalar.backend.exu

import chisel3._
import chisel3.util._
import org.chipsalliance.cde.config.Parameters
import superscalar.common._
import superscalar.backend.BackendParams
import superscalar.backend.decode.ImmGen
import freechips.rocketchip.rocket.constants.MemoryOpConstants

/**
 * AguExu - 地址生成单元 (Address Generation Unit)
 * 
 * 计算访存地址并生成访存请求，支持：
 * - Load 指令：LB, LH, LW, LD, LBU, LHU, LWU
 * - Store 指令：SB, SH, SW, SD
 * 
 * 注意：AguExu 只负责地址计算和请求生成，实际的访存操作由独立的 LSU 模块处理。
 * 
 * 参考设计文档：.kiro/specs/execution-units/design.md
 * Requirements: 3.1-3.7, 4.2, 4.4, 6.5, 9.6, 9.7
 */
class AguUnit(implicit p: Parameters) extends SSModule
  with MemoryOpConstants
{
  val io = IO(new AguExuIO)

  val fu_type = WireInit(0.U.asTypeOf(io.fu_type))

  fu_type(FC_AGEN) := true.B
  fu_type(FC_DGEN) := true.B

  io.fu_type := fu_type 

  
  // ========== 输入信号 ==========
  val valid = io.req.valid && !io.flush
  val uop = io.req.bits.uop
  val base = io.req.bits.prs1_data  // 基址寄存器
  val storeData = io.req.bits.prs2_data  // Store 数据
  
  // 立即数解码
  val offset = ImmGen(uop.imm_packed, uop.imm_sel)
  
  // 地址计算：基址 + 偏移
  // 对于 Load 指令：addr = rs1 + imm
  // 对于 Store 指令：addr = rs1 + imm
  val addr = base + offset
  
  // ========== Task 4.2: 地址对齐检查 ==========
  // Requirements: 3.6, 6.5
  
  // 根据访存大小检查对齐
  // mem_size: 0=byte, 1=half, 2=word, 3=double
  val misaligned = MuxLookup(uop.mem_size, false.B)(Seq(
    0.U -> false.B,                   // Byte: 总是对齐
    1.U -> (addr(0) =/= 0.U),         // Half: addr[0] 必须为 0
    2.U -> (addr(1, 0) =/= 0.U),      // Word: addr[1:0] 必须为 0
    3.U -> (addr(2, 0) =/= 0.U)       // Double: addr[2:0] 必须为 0
  ))
  
  // ========== Task 4.3: 访存请求生成 ==========
  // Requirements: 3.4, 3.5
  
  // 生成访存请求到 LSU
  io.memReq.valid := valid && !misaligned
  io.memReq.bits.uop := uop
  io.memReq.bits.addr := addr
  io.memReq.bits.data := storeData  // Store 数据
  io.memReq.bits.cmd := uop.mem_cmd  // 访存命令 (Load/Store)
  io.memReq.bits.size := uop.mem_size  // 访存大小
  io.memReq.bits.signed := uop.mem_signed  // 符号扩展标记
  
  // ========== Task 4.4: RV64I 访存指令支持 ==========
  // Requirements: 9.6, 9.7
  // 
  // RV64I 扩展访存指令：
  // - LWU: 32 位无符号加载 (mem_size=2, mem_signed=false)
  // - LD:  64 位加载 (mem_size=3, mem_signed=true/false)
  // - SD:  64 位存储 (mem_size=3)
  // 
  // 这些信息已经在 Decode 阶段设置到 uop.mem_size 和 uop.mem_signed 中
  // AGU 只需要正确传递这些信息到访存请求
  
  // ========== Task 4.5: AguExu 控制逻辑 ==========
  // Requirements: 4.2, 4.4
  
  // Store 指令的写回逻辑
  // Store 指令在 AGU 完成地址计算后即可写回（写回 x0，表示完成）
  // Load 指令需要等待 LSU 返回数据后才能写回
  val isStore = uop.uses_stq
  val isLoad = uop.uses_ldq
  
  // x0 寄存器特殊处理
  val writeX0 = uop.pdst === 0.U
  val shouldWriteback = valid && isStore && !writeX0
  
  // 写回请求（仅用于 Store 指令）
  io.writeBack.valid := shouldWriteback
  io.writeBack.bits.uop := uop
  io.writeBack.bits.data := 0.U  // Store 不需要写回数据
  io.writeBack.bits.redirect := false.B
  io.writeBack.bits.redirect_pc := 0.U
  

  
  // flush 信号处理
  // 当 flush 信号有效时，取消所有输出
  when (io.flush) {
    io.memReq.valid := false.B
    io.writeBack.valid := false.B
  }
  
  // 输入握手信号
  // AGU 总是 ready（单周期执行），除非 LSU 不能接收请求
  io.req.ready := io.memReq.ready || !valid
}

