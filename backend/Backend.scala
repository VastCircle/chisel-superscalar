package superscalar.backend

import chisel3._
import chisel3.util._
import superscalar.common._


// 后端模块：译码、发射、执行、ROB、提交
class Backend(implicit val p: Parameters) extends SSModule {
  val io = IO(new Bundle {
    // 来自前端的指令
    val fromFrontend = Flipped(Decoupled(Vec(ssParams.fetchWidth, new FrontendPacket)))
    
    // 反馈给前端
    val toFrontend = Output(new Bundle {
      val flush = Bool()
      val redirectPC = UInt(ssParams.xlen.W)
      val branchUpdate = Valid(new Bundle {
        val pc = UInt(ssParams.xlen.W)
        val taken = Bool()
        val target = UInt(ssParams.xlen.W)
      })
    })
    
    // 数据内存接口
    val dmem = new Bundle {
      val addr = Output(UInt(ssParams.xlen.W))
      val writeData = Output(UInt(ssParams.xlen.W))
      val writeEn = Output(Bool())
      val readEn = Output(Bool())
      val readData = Input(UInt(ssParams.xlen.W))
    }
    
    // 调试接口
    val debug = new Bundle {
      val commitValid = Output(Vec(ssParams.commitWidth, Bool()))
      val commitPC = Output(Vec(ssParams.commitWidth, UInt(ssParams.xlen.W)))
    }
  })
  
  // 实例化后端各个阶段
  val decodeStage = Module(new DecodeStage)
  val issueStage = Module(new IssueStage)
  val executeStage = Module(new ExecuteStage)
  val rob = Module(new ReorderBuffer)
  val regFile = Module(new RegisterFile)
  
  // 刷新信号
  val flush = WireDefault(false.B)
  val redirectPC = WireDefault(0.U(ssParams.xlen.W))
  
  // ========== 译码阶段 ==========
  // 将前端的指令包转换为译码阶段的输入
  val decodeInput = Wire(Decoupled(Vec(ssParams.decodeWidth, new InstructionBundle)))
  decodeInput.valid := io.fromFrontend.valid
  io.fromFrontend.ready := decodeInput.ready
  
  for (i <- 0 until ssParams.decodeWidth) {
    val frontendPkt = io.fromFrontend.bits(i)
    decodeInput.bits(i).valid := frontendPkt.valid
    decodeInput.bits(i).pc := frontendPkt.pc
    decodeInput.bits(i).inst := frontendPkt.inst
    // 其他字段在译码阶段填充
    decodeInput.bits(i).rs1 := 0.U
    decodeInput.bits(i).rs2 := 0.U
    decodeInput.bits(i).rd := 0.U
    decodeInput.bits(i).imm := 0.U
    decodeInput.bits(i).opcode := 0.U
    decodeInput.bits(i).funct3 := 0.U
    decodeInput.bits(i).funct7 := 0.U
    decodeInput.bits(i).aluOp := AluOp.ADD
    decodeInput.bits(i).fuType := FUType.ALU
    decodeInput.bits(i).useRs1 := false.B
    decodeInput.bits(i).useRs2 := false.B
    decodeInput.bits(i).useRd := false.B
    decodeInput.bits(i).robIdx := 0.U
  }
  
  decodeStage.io.fetchIn <> decodeInput
  decodeStage.io.flush := flush
  
  // ========== 发射阶段 ==========
  issueStage.io.decodeIn <> decodeStage.io.decodeOut
  issueStage.io.flush := flush
  issueStage.io.robAllocGrant := rob.io.allocGrant
  issueStage.io.robIdxBase := rob.io.allocIdx
  rob.io.allocReq := issueStage.io.robAllocReq
  
  // ========== 执行阶段 ==========
  for (i <- 0 until config.issueWidth) {
    if (i < config.numALUs) {
      executeStage.io.issueIn(i) <> issueStage.io.issueOut(i)
    } else {
      executeStage.io.issueIn(i).ready := false.B
    }
  }
  
  // 连接寄存器文件读端口
  executeStage.io.rs1Addr <> regFile.io.rs1Addr
  executeStage.io.rs1Data <> regFile.io.rs1Data
  executeStage.io.rs2Addr <> regFile.io.rs2Addr
  executeStage.io.rs2Data <> regFile.io.rs2Data
  
  // ========== 写回到 ROB ==========
  for (i <- 0 until config.numALUs) {
    rob.io.writebacks(i).valid := executeStage.io.executeOut(i).valid
    rob.io.writebacks(i).bits.robIdx := executeStage.io.executeOut(i).bits.robIdx
    rob.io.writebacks(i).bits.data := executeStage.io.results(i)
    rob.io.writebacks(i).bits.rd := executeStage.io.executeOut(i).bits.rd
    executeStage.io.executeOut(i).ready := true.B
  }
  
  // ========== 提交阶段 ==========
  for (i <- 0 until config.commitWidth) {
    regFile.io.writeEn(i) := rob.io.commit(i).valid
    regFile.io.writeAddr(i) := rob.io.commit(i).bits.rd
    regFile.io.writeData(i) := rob.io.commit(i).bits.data
  }
  
  rob.io.flush := flush
  
  // ========== 分支处理 ==========
  // 检测分支指令的执行结果，如果预测错误则刷新流水线
  // 简化版本：暂不实现完整的分支处理
  io.toFrontend.flush := flush
  io.toFrontend.redirectPC := redirectPC
  io.toFrontend.branchUpdate.valid := false.B
  io.toFrontend.branchUpdate.bits.pc := 0.U
  io.toFrontend.branchUpdate.bits.taken := false.B
  io.toFrontend.branchUpdate.bits.target := 0.U
  
  // ========== 数据内存接口（简化） ==========
  io.dmem.addr := 0.U
  io.dmem.writeData := 0.U
  io.dmem.writeEn := false.B
  io.dmem.readEn := false.B
  
  // ========== 调试接口 ==========
  io.debug.commitValid := VecInit(rob.io.commit.map(_.valid))
  io.debug.commitPC := VecInit(rob.io.commit.map(_.bits.pc))
}

