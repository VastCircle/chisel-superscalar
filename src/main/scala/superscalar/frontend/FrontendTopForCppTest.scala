// package superscalar.frontend

// import chisel3._
// import chisel3.util._
// import superscalar._
// import superscalar.common._
// import org.chipsalliance.cde.config.Parameters

// /**
//  * 前端测试顶层模块 - 专门用于 C++ 后端测试
//  *
//  * 设计思路:
//  * 1. 提供简单明确的接口给 C++ 后端
//  * 2. 包含简单的指令内存模拟
//  * 3. 暴露必要的调试信号
//  * 4. 信号命名便于 Verilator 访问
//  */
// class FrontendTopForCppTest(implicit p: Parameters) extends Module {
//   def ssParams = p(SSCoreParamsKey)
//   val io = IO(new Bundle {
//     // ===== 控制接口 =====
//     val initPC = Input(UInt(ssParams.vaddrBitsExtended.W))
//     val start = Input(Bool())

//     // ===== 与 C++ 模拟后端的接口 =====

//     // 后端准备好信号
//     val backendReady = Input(Bool())

//     // 前端输出（指令数据）- 简化为两路输出
//     val toBackend_valid = Output(Bool())
//     val toBackend_bits_0_valid = Output(Bool())
//     val toBackend_bits_0_pc = Output(UInt(ssParams.xlen.W))
//     val toBackend_bits_0_inst = Output(UInt(32.W))
//     val toBackend_bits_0_ftqIdx = Output(UInt(log2Ceil(ssParams.ftqSize).W))
//     val toBackend_bits_0_predTaken = Output(Bool())
//     val toBackend_bits_0_predTarget = Output(UInt(ssParams.xlen.W))

//     val toBackend_bits_1_valid = Output(Bool())
//     val toBackend_bits_1_pc = Output(UInt(ssParams.xlen.W))
//     val toBackend_bits_1_inst = Output(UInt(32.W))
//     val toBackend_bits_1_ftqIdx = Output(UInt(log2Ceil(ssParams.ftqSize).W))
//     val toBackend_bits_1_predTaken = Output(Bool())
//     val toBackend_bits_1_predTarget = Output(UInt(ssParams.xlen.W))

//     val toBackend_bits_2_valid = Output(Bool())
//     val toBackend_bits_2_pc = Output(UInt(ssParams.xlen.W))
//     val toBackend_bits_2_inst = Output(UInt(32.W))
//     val toBackend_bits_2_ftqIdx = Output(UInt(log2Ceil(ssParams.ftqSize).W))
//     val toBackend_bits_2_predTaken = Output(Bool())
//     val toBackend_bits_2_predTarget = Output(UInt(ssParams.xlen.W))

//     val toBackend_bits_3_valid = Output(Bool())
//     val toBackend_bits_3_pc = Output(UInt(ssParams.xlen.W))
//     val toBackend_bits_3_inst = Output(UInt(32.W))
//     val toBackend_bits_3_ftqIdx = Output(UInt(log2Ceil(ssParams.ftqSize).W))
//     val toBackend_bits_3_predTaken = Output(Bool())
//     val toBackend_bits_3_predTarget = Output(UInt(ssParams.xlen.W))


//     // 重定向接口
//     val redirect_valid = Input(Bool())
//     val redirect_target = Input(UInt(ssParams.xlen.W))
//     val redirect_ftqPtr = Input(new FtqPtr)
//     val redirect_cfi_idx = Input(UInt(log2Ceil(ssParams.fetchWidth).W))

//     // ===== 调试接口 =====

//     // BPU 统计
//     // val debug_bpu_predictions = Output(UInt(32.W))
//     // val debug_bpu_btbHits = Output(UInt(32.W))

//     // FTQ 状态
//     val debug_ftq_numValid = Output(UInt(log2Ceil(ssParams.ftqSize + 1).W))
//     val debug_ftq_bpuPtr_value = Output(UInt(log2Ceil(ssParams.ftqSize).W))
//     val debug_ftq_bpuPtr_flag = Output(Bool())
//     val debug_ftq_ifuPtr_value = Output(UInt(log2Ceil(ssParams.ftqSize).W))
//     val debug_ftq_ifuPtr_flag = Output(Bool())

//     // IFU 统计
//     val debug_ifu_fetchCount = Output(UInt(32.W))
//     val debug_ifu_cacheHits = Output(UInt(32.W))

//     // 流水线状态
//     val debug_fetchedInsts = Output(UInt(32.W))
//   })

//   // ========== 实例化前端 ==========

//   val frontend = Module(new DecoupledFrontend)

//   // ========== 初始化 ==========

//   frontend.io.initPC := io.initPC
//   frontend.io.start := io.start

//   // ========== 模拟内存（返回测试指令） ==========

//   // 创建一个包含各种指令的测试程序
// // 大量分支指令的测试程序 - 可以直接复制到 FrontendTopForCppTest.scala

// val testProgram = VecInit(Seq(
//   // ========== 初始化寄存器 ==========
//   "h00000093".U(32.W),  // 0x00: addi x1, x0, 0      # x1 = 0
//   "h00a00113".U(32.W),  // 0x04: addi x2, x0, 10     # x2 = 10
//   "h01400193".U(32.W),  // 0x08: addi x3, x0, 20     # x3 = 20
//   "h00100213".U(32.W),  // 0x0c: addi x4, x0, 1      # x4 = 1
//   "h00200293".U(32.W),  // 0x10: addi x5, x0, 2      # x5 = 2
  
//   // ========== 测试1: 总是跳转的分支 (Always Taken) ==========
//   "h00000313".U(32.W),  // 0x14: addi x6, x0, 0      # x6 = 0
//   "h00000393".U(32.W),  // 0x18: addi x7, x0, 0      # x7 = 0
//   "h00638463".U(32.W),  // 0x1c: beq x7, x6, 8       # always taken -> 0x24
//   "h00100413".U(32.W),  // 0x20: addi x8, x0, 1      # 不应该执行
//   "h00200413".U(32.W),  // 0x24: addi x8, x0, 2      # x8 = 2
  
//   // ========== 测试2: 总是不跳转的分支 (Always Not Taken) ==========
//   "h00100493".U(32.W),  // 0x28: addi x9, x0, 1      # x9 = 1
//   "h00200513".U(32.W),  // 0x2c: addi x10, x0, 2     # x10 = 2
//   "h00a48463".U(32.W),  // 0x30: beq x9, x10, 8      # never taken
//   "h00300593".U(32.W),  // 0x34: addi x11, x0, 3     # x11 = 3
//   "h00400613".U(32.W),  // 0x38: addi x12, x0, 4     # x12 = 4
  
//   // ========== 测试3: 条件分支链 (Branch Chain) ==========
//   "h00500693".U(32.W),  // 0x3c: addi x13, x0, 5     # x13 = 5
//   "h00500713".U(32.W),  // 0x40: addi x14, x0, 5     # x14 = 5
//   "h00e68463".U(32.W),  // 0x44: beq x13, x14, 8     # taken -> 0x4c
//   "h00100793".U(32.W),  // 0x48: addi x15, x0, 1     # 不执行
//   "h00600793".U(32.W),  // 0x4c: addi x15, x0, 6     # x15 = 6
//   "h00700813".U(32.W),  // 0x50: addi x16, x0, 7     # x16 = 7
//   "h00f80463".U(32.W),  // 0x54: beq x16, x15, 8     # not taken
//   "h00800893".U(32.W),  // 0x58: addi x17, x0, 8     # x17 = 8
  
//   // ========== 测试4: 后向分支 (Backward Branch - 简单循环) ==========
//   "h00000913".U(32.W),  // 0x5c: addi x18, x0, 0     # x18 = 0
//   "h00300993".U(32.W),  // 0x60: addi x19, x0, 3     # x19 = 3
//   "h00190913".U(32.W),  // 0x64: addi x18, x18, 1    # x18++ (loop_start)
//   "hff392ee3".U(32.W),  // 0x68: bne x18, x19, -4    # if x18 != 3, goto 0x64
  
//   // ========== 测试5: 嵌套分支 (Nested Branches) ==========
//   "h00a00a13".U(32.W),  // 0x6c: addi x20, x0, 10    # x20 = 10
//   "h00a00a93".U(32.W),  // 0x70: addi x21, x0, 10    # x21 = 10
//   "h015a0663".U(32.W),  // 0x74: beq x20, x21, 12    # taken -> 0x80
//   "h00100b13".U(32.W),  // 0x78: addi x22, x0, 1     # 不执行
//   "h0080006f".U(32.W),  // 0x7c: jal x0, 8           # 不执行
//   "h00500b13".U(32.W),  // 0x80: addi x22, x0, 5     # x22 = 5
//   "h00500b93".U(32.W),  // 0x84: addi x23, x0, 5     # x23 = 5
//   "h017b0463".U(32.W),  // 0x88: beq x22, x23, 8     # taken -> 0x90
//   "h00100c13".U(32.W),  // 0x8c: addi x24, x0, 1     # 不执行
//   "h00600c13".U(32.W),  // 0x90: addi x24, x0, 6     # x24 = 6
  
//   // ========== 测试6: 多路分支 (Multiple Branches) ==========
//   "h00100c93".U(32.W),  // 0x94: addi x25, x0, 1     # x25 = 1
//   "h00100d13".U(32.W),  // 0x98: addi x26, x0, 1     # x26 = 1
//   "h01ac8463".U(32.W),  // 0x9c: beq x25, x26, 8     # taken -> 0xa4
//   "h0040006f".U(32.W),  // 0xa0: jal x0, 4           # 不执行
//   "h00200d93".U(32.W),  // 0xa4: addi x27, x0, 2     # x27 = 2
//   "h00200e13".U(32.W),  // 0xa8: addi x28, x0, 2     # x28 = 2
//   "h01cd8463".U(32.W),  // 0xac: beq x27, x28, 8     # taken -> 0xb4
//   "h0040006f".U(32.W),  // 0xb0: jal x0, 4           # 不执行
//   "h00300e93".U(32.W),  // 0xb4: addi x29, x0, 3     # x29 = 3
  
//   // ========== 测试7: BNE 分支 ==========
//   "h00a00f13".U(32.W),  // 0xb8: addi x30, x0, 10    # x30 = 10
//   "h01400f93".U(32.W),  // 0xbc: addi x31, x0, 20    # x31 = 20
//   "h01ff1463".U(32.W),  // 0xc0: bne x30, x31, 8     # taken -> 0xc8
//   "h00100093".U(32.W),  // 0xc4: addi x1, x0, 1      # 不执行
//   "h00200093".U(32.W),  // 0xc8: addi x1, x0, 2      # x1 = 2
  
//   // ========== 测试8: 大循环 (Bigger Loop) ==========
//   "h00000113".U(32.W),  // 0xcc: addi x2, x0, 0      # x2 = 0
//   "h00500193".U(32.W),  // 0xd0: addi x3, x0, 5      # x3 = 5
//   "h00110113".U(32.W),  // 0xd4: addi x2, x2, 1      # x2++ (big_loop_start)
//   "h00210213".U(32.W),  // 0xd8: addi x4, x2, 2      # x4 = x2 + 2
//   "h00310293".U(32.W),  // 0xdc: addi x5, x2, 3      # x5 = x2 + 3
//   "hfe311ce3".U(32.W),  // 0xe0: bne x2, x3, -8      # if x2 != 5, goto 0xd4
  
//   // ========== 测试9: 前向条件跳转链 ==========
//   "h00100313".U(32.W),  // 0xe4: addi x6, x0, 1      # x6 = 1
//   "h00200393".U(32.W),  // 0xe8: addi x7, x0, 2      # x7 = 2
//   "h00730463".U(32.W),  // 0xec: beq x6, x7, 8       # not taken
//   "h00300413".U(32.W),  // 0xf0: addi x8, x0, 3      # x8 = 3
//   "h00400493".U(32.W),  // 0xf4: addi x9, x0, 4      # x9 = 4
//   "h00848463".U(32.W),  // 0xf8: beq x9, x8, 8       # not taken
//   "h00500513".U(32.W),  // 0xfc: addi x10, x0, 5     # x10 = 5
  
//   // ========== 测试10: 无条件跳转 + 条件分支混合 ==========
//   "h0100006f".U(32.W),  // 0x100: jal x0, 16         # jump to 0x110
//   "h00100593".U(32.W),  // 0x104: addi x11, x0, 1    # 不执行
//   "h00200613".U(32.W),  // 0x108: addi x12, x0, 2    # 不执行
//   "h00300693".U(32.W),  // 0x10c: addi x13, x0, 3    # 不执行
//   "h00a00713".U(32.W),  // 0x110: addi x14, x0, 10   # x14 = 10
//   "h00a00793".U(32.W),  // 0x114: addi x15, x0, 10   # x15 = 10
//   "h00f70463".U(32.W),  // 0x118: beq x14, x15, 8    # taken -> 0x120
//   "h00100813".U(32.W),  // 0x11c: addi x16, x0, 1    # 不执行
//   "h00b00813".U(32.W),  // 0x120: addi x16, x0, 11   # x16 = 11
  
//   // ========== 结束: 无限循环 ==========
//   "h00000013".U(32.W),  // 0x124: nop
//   "h00000013".U(32.W),  // 0x128: nop
//   "hffdff06f".U(32.W)   // 0x12c: jal x0, -4         # jump to 0x128
// ))


//   // 内存接口 - 简单的同步 RAM 模拟
//   frontend.io.imem.req.ready := true.B

//   dontTouch(frontend.io.imem.req.ready)

//   // 突发传输控制逻辑和延迟模拟
//   val cnt = RegInit(0.U(3.W))                    // 突发beat计数器
//   val delay_cnt = RegInit(0.U(3.W))              // 延迟计数器
//   val trans_valid = RegInit(false.B)             // 突发传输有效
//   val delay_phase = RegInit(false.B)             // 延迟阶段标志
//   val burst_base_addr = RegInit(0.U(32.W))       // 突发基地址
  
//   val INITIAL_DELAY = 5.U  // 初始访问延迟（3个周期）
  
//   // 突发传输状态机
//   when(frontend.io.imem.req.fire) {
//     // 新请求到来，进入延迟阶段
//     delay_phase := true.B
//     trans_valid := false.B
//     delay_cnt := 0.U
//     cnt := 0.U
//     burst_base_addr := frontend.io.imem.req.bits.addr
//   }.elsewhen(delay_phase && delay_cnt === INITIAL_DELAY) {
//     // 延迟结束，开始突发传输
//     delay_phase := false.B
//     trans_valid := true.B
//   }.elsewhen(frontend.io.imem.resp.fire && cnt === 7.U) {
//     // 突发传输结束
//     trans_valid := false.B
//   }

//   // 延迟计数器递增
//   when(delay_phase) {
//     delay_cnt := delay_cnt + 1.U
//   }

//   // 突发beat计数器递增（在响应握手时）
//   when(trans_valid && frontend.io.imem.resp.fire) {
//     cnt := cnt + 1.U
//   }

//   // 响应valid信号：只在突发传输阶段有效
//   frontend.io.imem.resp.valid := trans_valid

//   // 计算当前beat的地址和指令索引
//   // 每个beat传输8字节（2条指令），所以地址偏移是cnt * 8
//   val current_addr = burst_base_addr + (cnt << 3.U)
//   val instIdx = (current_addr - 0x80000000L.U) >> 2.U
  
//   // 检查指令有效性
//   val validInst0 = instIdx < testProgram.length.U
//   val validInst1 = (instIdx + 1.U) < testProgram.length.U

//   // 获取当前beat的指令
//   val inst0 = Mux(validInst0, testProgram(instIdx), 0x00000013.U)
//   val inst1 = Mux(validInst1, testProgram(instIdx + 1.U), 0x00000013.U)

    


//   // MemResp.data 是 64 位，包含两条 32 位指令
//   frontend.io.imem.resp.bits.data := Cat(inst1, inst0)
//   dontTouch(frontend.io.imem.resp.bits.data)
//   frontend.io.imem.resp.bits.error := false.B
//   frontend.io.imem.resp.bits.last := cnt === 7.U  // 第8个beat（cnt=7）时结束突发传输
  
//   // 调试信号
//   dontTouch(cnt)
//   dontTouch(delay_cnt)
//   dontTouch(trans_valid)
//   dontTouch(delay_phase)
//   dontTouch(current_addr)
//   dontTouch(instIdx)

//   // ========== 连接后端接口 ==========

//   // 后端 ready 信号
//   frontend.io.toBackend.ibuf.ready := io.backendReady

//   // 前端输出
//   io.toBackend_valid := frontend.io.toBackend.ibuf.valid

//   // 第一路输出
//   io.toBackend_bits_0_valid := frontend.io.toBackend.ibuf.bits(0).inst =/= 0.U
//   io.toBackend_bits_0_pc := frontend.io.toBackend.ibuf.bits(0).pc
//   io.toBackend_bits_0_inst := frontend.io.toBackend.ibuf.bits(0).inst
//   io.toBackend_bits_0_ftqIdx := frontend.io.toBackend.ibuf.bits(0).ftqPtr.value
//   io.toBackend_bits_0_predTaken := frontend.io.toBackend.ibuf.bits(0).predTaken
//   io.toBackend_bits_0_predTarget := frontend.io.toBackend.ibuf.bits(0).predTarget

//   // 第二路输出
//   io.toBackend_bits_1_valid := frontend.io.toBackend.ibuf.bits(1).inst =/= 0.U
//   io.toBackend_bits_1_pc := frontend.io.toBackend.ibuf.bits(1).pc
//   io.toBackend_bits_1_inst := frontend.io.toBackend.ibuf.bits(1).inst
//   io.toBackend_bits_1_ftqIdx := frontend.io.toBackend.ibuf.bits(1).ftqPtr.value
//   io.toBackend_bits_1_predTaken := frontend.io.toBackend.ibuf.bits(1).predTaken
//   io.toBackend_bits_1_predTarget := frontend.io.toBackend.ibuf.bits(1).predTarget

//   // 第三路输出
//   io.toBackend_bits_2_valid := frontend.io.toBackend.ibuf.bits(2).inst =/= 0.U
//   io.toBackend_bits_2_pc := frontend.io.toBackend.ibuf.bits(2).pc
//   io.toBackend_bits_2_inst := frontend.io.toBackend.ibuf.bits(2).inst
//   io.toBackend_bits_2_ftqIdx := frontend.io.toBackend.ibuf.bits(2).ftqPtr.value
//   io.toBackend_bits_2_predTaken := frontend.io.toBackend.ibuf.bits(2).predTaken
//   io.toBackend_bits_2_predTarget := frontend.io.toBackend.ibuf.bits(2).predTarget

//   // 第四路输出
//   io.toBackend_bits_3_valid := frontend.io.toBackend.ibuf.bits(3).inst =/= 0.U
//   io.toBackend_bits_3_pc := frontend.io.toBackend.ibuf.bits(3).pc
//   io.toBackend_bits_3_inst := frontend.io.toBackend.ibuf.bits(3).inst
//   io.toBackend_bits_3_ftqIdx := frontend.io.toBackend.ibuf.bits(3).ftqPtr.value
//   io.toBackend_bits_3_predTaken := frontend.io.toBackend.ibuf.bits(3).predTaken
//   io.toBackend_bits_3_predTarget := frontend.io.toBackend.ibuf.bits(3).predTarget



//   // 重定向接口
//   frontend.io.fromBackend.redirect.valid := RegNext(io.redirect_valid)
//   frontend.io.fromBackend.redirect.bits.target := RegNext(io.redirect_target)
//   frontend.io.fromBackend.redirect.bits.ftqPtr := RegNext(io.redirect_ftqPtr)
//   frontend.io.fromBackend.redirect.bits.cfi_idx := RegNext(io.redirect_cfi_idx)
//   frontend.io.fromBackend.redirect.bits.mispredict := true.B  // 暂时固定为 true
//   frontend.io.fromBackend.redirect.bits.taken := false.B       // 默认值
//   frontend.io.fromBackend.redirect.bits.cfi_type := 0.U        // 默认值
//   frontend.io.fromBackend.redirect.bits.uop := DontCare        // 不关心

//   // Commit 接口（暂时不使用）
//   frontend.io.fromBackend.commit.valid := false.B
//   frontend.io.fromBackend.commit.bits.pc := 0.U

//   // ========== 调试信号 ==========

//   // BPU 统计
//   // io.debug_bpu_predictions := frontend.io.debug.bpuStats.predictions
//   // io.debug_bpu_btbHits := frontend.io.debug.bpuStats.btbHits

//   // FTQ 状态
//   io.debug_ftq_numValid := frontend.io.debug.ftqStats.numValid
//   io.debug_ftq_bpuPtr_value := frontend.io.debug.ftqStats.bpuPtr.value
//   io.debug_ftq_bpuPtr_flag := frontend.io.debug.ftqStats.bpuPtr.flag
//   io.debug_ftq_ifuPtr_value := frontend.io.debug.ftqStats.ifuPtr.value
//   io.debug_ftq_ifuPtr_flag := frontend.io.debug.ftqStats.ifuPtr.flag

//   // IFU 统计
//   io.debug_ifu_fetchCount := frontend.io.debug.ifuStats.fetchCount
//   io.debug_ifu_cacheHits := frontend.io.debug.ifuStats.cacheHits

//   // 统计取到的指令数
//   val fetchedInstsCount = RegInit(0.U(32.W))
//   when(frontend.io.toBackend.ibuf.fire) {
//     // fetchedInstsCount := fetchedInstsCount + PopCount(frontend.io.toBackend.ibuf.bits.map(_.inst =/= 0.U))
//   }
//   io.debug_fetchedInsts := fetchedInstsCount
// }
