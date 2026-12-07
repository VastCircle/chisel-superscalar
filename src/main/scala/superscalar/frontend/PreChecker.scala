package superscalar.frontend

import chisel3._
import chisel3.util._
import superscalar._
import org.chipsalliance.cde.config.Parameters
import superscalar.common._
import superscalar.frontend.BPU._

/**
 * PreChecker 输出 - 预检查结果
 */
class PreCheckerResp(implicit p: Parameters) extends SSBundle {
  val redirect        = Bool()                                // 是否需要重定向
  val redirect_target  = UInt(ssParams.vaddrBitsExtended.W)            // 重定向目标地址
  val redirect_idx     = UInt(log2Ceil(ssParams.fetchWidth).W) // 导致重定向的指令索引
  val ftq_idx          = UInt(log2Ceil(ssParams.ftqSize).W)   // 错误预测的FTQ索引
  val mispred_type     = UInt(3.W)                            // 错误预测类型
}

/**
 * PreChecker 错误预测类型
 */
object MispredictType {
  val width = 3

  val NONE              = 0.U(width.W)  // 无错误预测
  val JAL_NOT_TAKEN     = 1.U(width.W)  // JAL被预测为不跳转
  val TARGET_MISMATCH   = 2.U(width.W)  // 跳转目标地址不匹配
  val BR_TARGET_WRONG   = 3.U(width.W)  // 条件分支目标地址错误
  val JALR_TARGET_WRONG = 4.U(width.W)  // JALR目标地址错误（仅用于统计，实际无法在此阶段检查）
}

/**
 * PreChecker - 预检查器
 *
 * 参考香山处理器的PreChecker设计，在F3阶段进行预检查：
 *
 * 主要功能：
 * 1. 检测无条件跳转指令（JAL）是否被错误预测为不跳转
 * 2. 检测跳转目标地址是否与BPU预测一致
 * 3. 及时发现预测错误，生成重定向信号
 * 4. 减少错误预测的代价（相比等到执行阶段才发现）
 *
 * 检查内容：
 * - JAL指令：必定跳转，检查是否被预测为不跳转，检查目标地址
 * - 条件分支（BEQ/BNE等）：如果预测跳转，检查目标地址是否正确
 * - JALR：无法在此阶段检查（需要寄存器值），仅做记录
 *
 * 简化点（相比香山完整实现）：
 * - 不处理RVC压缩指令的特殊情况
 * - 不处理跨cacheline的复杂情况
 * - 简化的异常处理
 */
class PreChecker(implicit p: Parameters) extends SSModule {
  val io = IO(new Bundle {
    // ========== 输入：预译码信息 ==========
    val valid      = Input(Bool())                                      // 输入有效
    val ftq_idx     = Input(UInt(log2Ceil(ssParams.ftqSize).W))         // FTQ索引
    val pc         = Input(Vec(ssParams.fetchWidth, UInt(ssParams.vaddrBitsExtended.W)))  // 指令PC
    val insts      = Input(Vec(ssParams.fetchWidth, UInt(32.W)))       // 指令码
    val inst_mask   = Input(Vec(ssParams.fetchWidth, Bool()))           // 指令有效掩码
    val br_dec_sigs  = Input(Vec(ssParams.fetchWidth, new BranchDecodeSignals))  // 预译码信号

    // ========== 输入：BPU预测信息 ==========
    val predictions = Input(Vec(ssParams.bankWidth, new BranchPrediction))  // BPU预测结果
    val pred_taken   = Input(Bool())                                     // BPU预测是否跳转
    val pred_target  = Input(UInt(ssParams.vaddrBitsExtended.W))                 // BPU预测的跳转目标

    // ========== 输出：预检查结果 ==========
    val resp = Output(new PreCheckerResp)

    // ========== 调试接口 ==========
    val debug = Output(new Bundle {
      val jal_not_taken_count    = UInt(32.W)  // JAL未跳转错误计数
      val target_mismatch_count = UInt(32.W)  // 目标地址不匹配计数
      val total_redirects      = UInt(32.W)  // 总重定向次数
    })
  })

  // ========== 默认输出 ==========
  io.resp.redirect := false.B
  io.resp.redirect_target := 0.U
  io.resp.redirect_idx := 0.U
  io.resp.ftq_idx := io.ftq_idx
  io.resp.mispred_type := MispredictType.NONE

  // ========== 性能计数器 ==========
  val jal_not_taken_count = RegInit(0.U(32.W))
  val target_mismatch_count = RegInit(0.U(32.W))
  val total_redirects = RegInit(0.U(32.W))

  io.debug.jal_not_taken_count := jal_not_taken_count
  io.debug.target_mismatch_count := target_mismatch_count
  io.debug.total_redirects := total_redirects

  // ========== PreChecker核心逻辑 ==========
  when(io.valid) {
    // 按顺序检查每条指令
    var found_mispred = false.B
    var redirect_idx = 0.U(log2Ceil(ssParams.fetchWidth).W)
    var redirect_target = 0.U(ssParams.vaddrBitsExtended.W)
    var mispred_type = MispredictType.NONE

    for (i <- 0 until ssParams.fetchWidth) {
      when(io.inst_mask(i) && !found_mispred) {
        val br_sig = io.br_dec_sigs(i)
        val inst_pc = io.pc(i)
        val cfi_type = br_sig.cfi_type
        val decoded_target = br_sig.target

        // 获取对应的BPU预测（需要根据指令位置索引到对应的bank）
        val bank_idx = (i.U >> 1)(log2Ceil(ssParams.bankWidth)-1, 0)  // 每个bank 2条指令
        val bpu_pred = io.predictions(bank_idx)

        // ========== 检查1：JAL指令必定跳转 ==========
        // 如果是JAL但BPU预测不跳转，或者预测跳转但这不是最后一条指令
        when(cfi_type === CFI_JAL) {
          // JAL指令检查
          val jal_should_taken = true.B
          val pred_incorrect = !io.pred_taken || (io.pred_taken && io.pred_target =/= decoded_target)

          when(pred_incorrect) {
            // JAL预测错误：要么没预测跳转，要么目标地址错误
            found_mispred := true.B
            redirect_idx := i.U
            redirect_target := decoded_target
            mispred_type := Mux(!io.pred_taken,
                              MispredictType.JAL_NOT_TAKEN,
                              MispredictType.TARGET_MISMATCH)

            // 统计
            when(!io.pred_taken) {
              jal_not_taken_count := jal_not_taken_count + 1.U
            }.otherwise {
              target_mismatch_count := target_mismatch_count + 1.U
            }
          }
        }

        // ========== 检查2：条件分支的目标地址 ==========
        // 如果BPU预测条件分支跳转，检查目标地址是否正确
        .elsewhen(cfi_type === CFI_BR && io.pred_taken) {
          // 只有当BPU预测跳转时才检查目标地址
          // 注意：我们无法在此阶段知道分支是否真的会跳转（需要执行），
          // 但可以检查如果跳转，目标地址是否正确
          when(io.pred_target =/= decoded_target) {
            // 条件分支目标地址错误
            found_mispred := true.B
            redirect_idx := i.U
            redirect_target := decoded_target  // 使用预译码得到的正确目标
            mispred_type := MispredictType.BR_TARGET_WRONG

            target_mismatch_count := target_mismatch_count + 1.U
          }
        }

        // ========== 检查3：JALR指令 ==========
        // JALR的目标地址依赖寄存器值，无法在此阶段检查
        // 这里只做记录，实际检查在执行阶段
        .elsewhen(cfi_type === CFI_JALR) {
          // JALR目标地址需要寄存器值，PreChecker无法检查
          // 但如果BPU预测跳转，我们可以假设接受BPU的预测
          // 错误会在执行阶段被发现

          // 这里不做任何检查，让它通过
          // 如果需要，可以在这里添加一些启发式规则
        }
      }
    }

    // ========== 输出重定向信息 ==========
    when(found_mispred) {
      io.resp.redirect := true.B
      io.resp.redirect_target := redirect_target
      io.resp.redirect_idx := redirect_idx
      io.resp.ftq_idx := io.ftq_idx
      io.resp.mispred_type := mispred_type

      total_redirects := total_redirects + 1.U
    }
  }

  // ========== 断言检查 ==========
  // 确保重定向信号与有效信号一致
  assert(!io.resp.redirect || io.valid, "PreChecker should not redirect when input is invalid")

  // 确保重定向的指令索引在有效范围内
  when(io.resp.redirect) {
    assert(io.inst_mask(io.resp.redirect_idx), "Redirect index should point to a valid instruction")
  }
}

/**
 * PreChecker辅助工具对象
 */
object PreCheckerUtils {
  /**
   * 检查CFI指令类型是否是无条件跳转
   */
  def isUnconditionalJump(cfi_type: UInt): Bool = {
    cfi_type === CFI_JAL || cfi_type === CFI_JALR
  }

  /**
   * 检查CFI指令类型是否是条件分支
   */
  def isConditionalBranch(cfi_type: UInt): Bool = {
    cfi_type === CFI_BR
  }

  /**
   * 检查是否是控制流指令
   */
  def isCFI(cfi_type: UInt): Bool = {
    cfi_type === CFI_BR || cfi_type === CFI_JAL || cfi_type === CFI_JALR
  }
}

/**
 * PreChecker测试模块
 */
class PreCheckerTest(implicit p: Parameters) extends SSModule {
  val io = IO(new Bundle {
    val start = Input(Bool())
    val done = Output(Bool())
    val passed = Output(Bool())
  })

  val checker = Module(new PreChecker)

  // 测试状态机
  val s_idle :: s_test_jal :: s_test_br :: s_done :: Nil = Enum(4)
  val state = RegInit(s_idle)

  val test_passed = RegInit(true.B)

  // 默认输入
  checker.io.valid := false.B
  checker.io.ftq_idx := 0.U
  checker.io.pc := VecInit(Seq.fill(ssParams.fetchWidth)(0.U))
  checker.io.insts := VecInit(Seq.fill(ssParams.fetchWidth)(0.U))
  checker.io.inst_mask := VecInit(Seq.fill(ssParams.fetchWidth)(false.B))
  checker.io.br_dec_sigs := VecInit(Seq.fill(ssParams.fetchWidth)(0.U.asTypeOf(new BranchDecodeSignals)))
  checker.io.predictions := VecInit(Seq.fill(ssParams.bankWidth)(0.U.asTypeOf(new BranchPrediction)))
  checker.io.pred_taken := false.B
  checker.io.pred_target := 0.U

  switch(state) {
    is(s_idle) {
      when(io.start) {
        state := s_test_jal
      }
    }

    is(s_test_jal) {
      // 测试：JAL指令被预测为不跳转
      checker.io.valid := true.B
      checker.io.inst_mask(0) := true.B
      checker.io.pc(0) := 0x80000000L.U

      // 设置预译码信号：这是一个JAL指令
      checker.io.br_dec_sigs(0).cfi_type := CFI_JAL
      checker.io.br_dec_sigs(0).target := 0x80001000L.U

      // BPU预测：不跳转（错误）
      checker.io.pred_taken := false.B

      // 应该检测到错误预测
      when(checker.io.resp.redirect) {
        test_passed := test_passed &&
                     (checker.io.resp.mispred_type === MispredictType.JAL_NOT_TAKEN) &&
                     (checker.io.resp.redirect_target === 0x80001000L.U)
      }.otherwise {
        test_passed := false.B
      }

      state := s_test_br
    }

    is(s_test_br) {
      // 测试：条件分支目标地址错误
      checker.io.valid := true.B
      checker.io.inst_mask(0) := true.B
      checker.io.pc(0) := 0x80000004L.U

      // 设置预译码信号：这是一个条件分支
      checker.io.br_dec_sigs(0).cfi_type := CFI_BR
      checker.io.br_dec_sigs(0).target := 0x80002000L.U

      // BPU预测：跳转，但目标地址错误
      checker.io.pred_taken := true.B
      checker.io.pred_target := 0x80003000L.U  // 错误的目标

      // 应该检测到目标地址错误
      when(checker.io.resp.redirect) {
        test_passed := test_passed &&
                     (checker.io.resp.mispred_type === MispredictType.BR_TARGET_WRONG) &&
                     (checker.io.resp.redirect_target === 0x80002000L.U)
      }.otherwise {
        test_passed := false.B
      }

      state := s_done
    }

    is(s_done) {
      state := s_idle
    }
  }

  io.done := (state === s_done)
  io.passed := test_passed
}
