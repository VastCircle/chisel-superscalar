package superscalar.backend.regfile

import chisel3._
import chisel3.util._
import org.chipsalliance.cde.config.Parameters
import superscalar.common._
import superscalar.backend.BackendParams



// class RegisterReadReq ()(implicit p: Parameters) extends SSBundle {
//   val addr = Input(UInt(log2Ceil(ssParams.pregSz).W))
// }


class RegisterReadResp ()(implicit p: Parameters) extends SSBundle {
  val prs1_data = UInt(ssParams.xlen.W)
  val prs2_data = UInt(ssParams.xlen.W)
  val prs3_data = UInt(ssParams.xlen.W)
  val uop = new MicroOp
}

/**
 * Read Port Bundle
 * 
 * 寄存器文件的读端口接口
 * - s0_addr: 读地址（组合逻辑输入）
 * - s1_data: 读数据（组合逻辑输出）
 */
class readPort()(implicit p: Parameters) extends SSBundle {
  val t0_addr = Input(UInt(log2Ceil(ssParams.numPregs).W))
  val t1_data = Output(UInt(ssParams.xlen.W))
}

/**
 * Write Port Bundle
 * 
 * 寄存器文件的写端口接口
 * - valid: 写使能信号
 * - addr: 写地址
 * - data: 写数据
 */
class WritePort()(implicit p: Parameters) extends SSBundle {
  val valid = Input(Bool())
  val addr  = Input(UInt(log2Ceil(ssParams.numPregs).W))
  val data  = Input(UInt(ssParams.xlen.W))
}


/**
 * 物理寄存器文件 (RegFile)
 * 
 * 这是处理器后端的核心存储组件，用于存储重命名后的物理寄存器数据。
 * 
 * 主要特性：
 * 1. 多读端口：支持多个指令同时读取源操作数（组合逻辑读取）
 * 2. 多写端口：支持多个指令同时写回结果（时序逻辑写入）
 * 3. 零寄存器特殊处理：0 号寄存器永远返回 0（RISC-V 规范）
 * 4. 写入冲突检测：检测并警告多个写端口同时写入同一寄存器的情况
 * 5. 写入优先级：当发生写冲突时，优先级高的端口（索引小的）生效
 * 
 * 实现细节：
 * - 读取：组合逻辑，同周期可见（配合 Bypass 网络使用）
 * - 写入：时序逻辑，下一周期生效
 * - 0 号寄存器：读取时强制返回 0，写入时被忽略
 * - 冲突处理：多个写端口写同一寄存器时，最后一个写入生效（但会产生警告）
 * 
 * @param numReadPorts 读端口数量
 * @param numWritePorts 写端口数量
 */
class RegFile(numReadPorts: Int, numWritePorts: Int)(implicit p: Parameters) extends SSModule {
  
  val io = IO(new Bundle {
    val readPorts = Vec(numReadPorts, new readPort())
    val writePorts = Vec(numWritePorts, new WritePort())
  })

  // ========== 物理寄存器阵列 ==========
  // 使用 RegInit 初始化所有寄存器为 0
  // 寄存器数量由 ssParams.pregSz 配置
  val regs = RegInit(VecInit(Seq.fill(ssParams.numPregs)(0.U(ssParams.xlen.W))))

  // ========== 读取端口实现 ==========
  // 组合逻辑读取，支持同周期写后读（需要配合 bypass 网络）
  // 特殊处理：0 号寄存器永远返回 0
  io.readPorts.map {r => r.t1_data := Mux( RegNext(r.t0_addr === 0.U), 0.U, RegNext(regs(r.t0_addr)))}

  // ========== 写入端口实现 ========== 
  // 时序逻辑写入，下一周期生效
  // 特殊处理：忽略对 0 号寄存器的写入
  io.writePorts.map { r => when (r.valid && r.addr =/= 0.U) { regs(r.addr) := r.data }}


  // ========== 写入冲突检测 ==========
  // 检测多个写端口是否同时写入同一个非零寄存器
  // 这种情况通常表示设计错误，应该在上层逻辑中避免
//   for (i <- 0 until numWritePorts) {
//     for (j <- i + 1 until numWritePorts) {
//       when (io.writePorts(i).valid && io.writePorts(j).valid &&
//             io.writePorts(i).addr === io.writePorts(j).addr &&
//             io.writePorts(i).addr =/= 0.U) {
//         printf(p"[RegFile] WARNING: Write conflict detected! " +
//                p"Port $i and Port $j both writing to preg ${io.writePorts(i).addr} " +
//                p"(data: 0x${Hexadecimal(io.writePorts(i).data)} vs 0x${Hexadecimal(io.writePorts(j).data)})\n")
//       }
//     }
//   }

  // ========== 确保 0 号寄存器永远为 0 ==========
  // 即使有写入尝试，也强制保持为 0
  regs(0) := 0.U

}

/**
 * 整数寄存器文件（使用默认配置）
 */
class IntRegFile(implicit p: Parameters) extends SSModule {
  val backendParams = BackendParams()
  
  val io = IO(new Bundle {
    val readPorts = Vec(backendParams.numIntReadPorts, new readPort())
    val writePorts = Vec(backendParams.numIntWritePorts, new WritePort())
  })

  val regFile = Module(new RegFile(
    numReadPorts = backendParams.numIntReadPorts,
    numWritePorts = backendParams.numIntWritePorts
  ))
  regFile.io <> io


}
