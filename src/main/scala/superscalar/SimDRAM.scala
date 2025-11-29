package superscalar

import chisel3._
import chisel3.util._
import superscalar.common._
import org.chipsalliance.cde.config.Parameters

// DPI-C 接口：用于 Verilator 仿真时访问 C++ 侧的内存
class SimDRAM(memSize: Long = 128L * 1024 * 1024)(implicit val p: Parameters) extends BlackBox with HasBlackBoxInline {
  val io = IO(new Bundle {
    val clock = Input(Clock())
    val reset = Input(Reset())
    
    // 读端口
    val raddr = Input(UInt(64.W))
    val rdata = Output(UInt(64.W))
    val rvalid = Input(Bool())
    
    // 写端口
    val waddr = Input(UInt(64.W))
    val wdata = Input(UInt(64.W))
    val wmask = Input(UInt(8.W))
    val wvalid = Input(Bool())
  })
  
  setInline(s"$desiredName.v",
    s"""
    |module $desiredName(
    |  input         clock,
    |  input         reset,
    |  input  [63:0] raddr,
    |  output [63:0] rdata,
    |  input         rvalid,
    |  input  [63:0] waddr,
    |  input  [63:0] wdata,
    |  input  [7:0]  wmask,
    |  input         wvalid
    |);
    |
    |  // DPI-C 函数声明
    |  import "DPI-C" function longint simdram_read(input longint addr);
    |  import "DPI-C" function void simdram_write(input longint addr, input longint data, input byte mask);
    |
    |  // 读逻辑
    |  wire [63:0] read_data = rvalid ? simdram_read(raddr) : 64'h0;
    |  assign rdata = read_data;
    |
    |  // 写逻辑
    |  always @(posedge clock) begin
    |    if (wvalid && !reset) begin
    |      simdram_write(waddr, wdata, wmask);
    |    end
    |  end
    |
    |endmodule
    |""".stripMargin)
}

// AXI4-Lite 从设备接口 - 连接到 SimDRAM
class AXI4LiteSimMemory(memSize: Long = 128L * 1024 * 1024)(implicit p: Parameters) extends SSModule {
  val io = IO(new Bundle {
    val axi = Flipped(new AXI4LiteMaster(ssParams.xlen, ssParams.xlen))
  })
  
  // 实例化 SimDRAM
  val simdram = Module(new SimDRAM(memSize))
  simdram.io.clock := clock
  simdram.io.reset := reset
  
  // AXI 状态机
  val sIdle :: sReadAddr :: sReadData :: sWriteAddr :: sWriteData :: sWriteResp :: Nil = Enum(6)
  val state = RegInit(sIdle)
  
  // 保存的地址和数据
  val savedRAddr = RegInit(0.U(64.W))
  val savedWAddr = RegInit(0.U(64.W))
  val savedWData = RegInit(0.U(64.W))
  val savedWStrb = RegInit(0.U(8.W))
  
  // 默认输出
  io.axi.arready := false.B
  io.axi.rvalid := false.B
  io.axi.r.data := 0.U
  io.axi.r.resp := 0.U
  
  io.axi.awready := false.B
  io.axi.wready := false.B
  io.axi.bvalid := false.B
  io.axi.b.resp := 0.U
  
  // SimDRAM 默认输入
  simdram.io.raddr := savedRAddr
  simdram.io.rvalid := false.B
  simdram.io.waddr := savedWAddr
  simdram.io.wdata := savedWData
  simdram.io.wmask := savedWStrb
  simdram.io.wvalid := false.B
  
  switch(state) {
    is(sIdle) {
      // 优先处理读请求
      when(io.axi.arvalid) {
        io.axi.arready := true.B
        savedRAddr := io.axi.ar.addr
        state := sReadData
      }.elsewhen(io.axi.awvalid && io.axi.wvalid) {
        // 同时接收写地址和写数据
        io.axi.awready := true.B
        io.axi.wready := true.B
        savedWAddr := io.axi.aw.addr
        savedWData := io.axi.w.data
        savedWStrb := io.axi.w.strb
        state := sWriteData
      }.elsewhen(io.axi.awvalid) {
        // 只有写地址
        io.axi.awready := true.B
        savedWAddr := io.axi.aw.addr
        state := sWriteAddr
      }
    }
    
    is(sReadData) {
      // 从 SimDRAM 读取数据
      simdram.io.raddr := savedRAddr
      simdram.io.rvalid := true.B
      io.axi.rvalid := true.B
      io.axi.r.data := simdram.io.rdata
      io.axi.r.resp := 0.U  // OKAY
      
      when(io.axi.rready) {
        state := sIdle
      }
    }
    
    is(sWriteAddr) {
      // 等待写数据
      when(io.axi.wvalid) {
        io.axi.wready := true.B
        savedWData := io.axi.w.data
        savedWStrb := io.axi.w.strb
        state := sWriteData
      }
    }
    
    is(sWriteData) {
      // 执行写操作
      simdram.io.waddr := savedWAddr
      simdram.io.wdata := savedWData
      simdram.io.wmask := savedWStrb
      simdram.io.wvalid := true.B
      state := sWriteResp
    }
    
    is(sWriteResp) {
      // 发送写响应
      io.axi.bvalid := true.B
      io.axi.b.resp := 0.U  // OKAY
      
      when(io.axi.bready) {
        state := sIdle
      }
    }
  }
}

// 顶层模块：处理器 + SimDRAM（用于 Verilator 仿真）
class SuperscalarCoreWithSimDRAM(implicit p: Parameters) extends SSModule {
  val io = IO(new Bundle {
    val debug = new Bundle {
      val pc = Output(UInt(ssParams.xlen.W))
      val commitValid = Output(Vec(ssParams.commitWidth, Bool()))
      val commitPC = Output(Vec(ssParams.commitWidth, UInt(ssParams.xlen.W)))
    }
  })

  // // 实例化处理器核心
  // val core = Module(new SuperscalarCoreWithAXI)
  
  // // 实例化 SimDRAM
  // val mem = Module(new AXI4LiteSimMemory(128L * 1024 * 1024))
  
  // 连接 AXI 接口
  // mem.io.axi <> core.io.mem
  
  // 调试输出
  // io.debug <> core.io.debug
}

