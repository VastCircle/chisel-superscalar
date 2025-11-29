package superscalar

import chisel3._
import chisel3.util._
import superscalar.common._
import org.chipsalliance.cde.config.Parameters

/**
 * SimUART - 用于仿真的简单串口
 * 
 * 内存映射：
 * - 0x00: 数据寄存器（写入发送字符）
 * - 0x04: 状态寄存器（bit 0: TX ready，bit 1: RX valid）
 */
class SimUART extends BlackBox with HasBlackBoxInline {
  val io = IO(new Bundle {
    val clock = Input(Clock())
    val reset = Input(Reset())
    
    // 写端口（发送）
    val valid = Input(Bool())
    val data = Input(UInt(8.W))
  })
  
  setInline(s"$desiredName.v",
    s"""
    |module $desiredName(
    |  input        clock,
    |  input        reset,
    |  input        valid,
    |  input  [7:0] data
    |);
    |
    |  // DPI-C 函数声明
    |  import "DPI-C" function void uart_putchar(input byte ch);
    |
    |  // 发送逻辑
    |  always @(posedge clock) begin
    |    if (!reset && valid) begin
    |      uart_putchar(data);
    |    end
    |  end
    |
    |endmodule
    |""".stripMargin)
}

/**
 * UART 控制器 - AXI4-Lite 从设备接口
 * 
 * 地址映射：
 * - 0x00: TX 数据寄存器（写）
 * - 0x04: 状态寄存器（读）
 *   - bit 0: TX ready (always 1)
 *   - bit 1: RX valid (always 0)
 */
class AXI4LiteUART(baseAddr: Long = 0x10000000L)(implicit p: Parameters) extends SSModule {
  val io = IO(new Bundle {
    val axi = Flipped(new AXI4LiteMaster(ssParams.xlen, ssParams.xlen))
  })
  
  // 实例化 SimUART
  val uart = Module(new SimUART)
  // uart.io.clock := io.axi.clock
  // uart.io.reset := io.axi.reset
  
  // AXI 状态机
  val sIdle :: sWriteData :: sWriteResp :: sReadData :: Nil = Enum(4)
  val state = RegInit(sIdle)
  
  // 寄存器
  val txData = RegInit(0.U(8.W))
  
  // 默认输出
  io.axi.arready := false.B
  io.axi.rvalid := false.B
  io.axi.r.data := 0.U
  io.axi.r.resp := 0.U
  
  io.axi.awready := false.B
  io.axi.wready := false.B
  io.axi.bvalid := false.B
  io.axi.b.resp := 0.U
  
  uart.io.valid := false.B
  uart.io.data := 0.U
  
  switch(state) {
    is(sIdle) {
      // 处理读请求
      when(io.axi.arvalid) {
        io.axi.arready := true.B
        state := sReadData
      }
      // 处理写请求
      .elsewhen(io.axi.awvalid && io.axi.wvalid) {
        io.axi.awready := true.B
        io.axi.wready := true.B
        
        val offset = io.axi.aw.addr(3, 0)
        when(offset === 0.U) {
          // 写入 TX 数据寄存器
          txData := io.axi.w.data(7, 0)
          state := sWriteData
        }.otherwise {
          // 其他地址写入忽略
          state := sWriteResp
        }
      }
      .elsewhen(io.axi.awvalid) {
        io.axi.awready := true.B
        val offset = io.axi.aw.addr(3, 0)
        when(offset === 0.U) {
          state := sWriteData
        }.otherwise {
          state := sWriteResp
        }
      }
    }
    
    is(sWriteData) {
      when(io.axi.wvalid) {
        io.axi.wready := true.B
        txData := io.axi.w.data(7, 0)
        
        // 发送字符到 UART
        uart.io.valid := true.B
        uart.io.data := io.axi.w.data(7, 0)
        
        state := sWriteResp
      }.otherwise {
        // 已经有写数据了，直接发送
        uart.io.valid := true.B
        uart.io.data := txData
        
        state := sWriteResp
      }
    }
    
    is(sWriteResp) {
      io.axi.bvalid := true.B
      io.axi.b.resp := 0.U  // OKAY
      
      when(io.axi.bready) {
        state := sIdle
      }
    }
    
    is(sReadData) {
      io.axi.rvalid := true.B
      io.axi.r.resp := 0.U  // OKAY
      
      // 读取状态寄存器：TX always ready
      io.axi.r.data := 1.U  // bit 0 = 1 (TX ready)
      
      when(io.axi.rready) {
        state := sIdle
      }
    }
  }
}

/**
 * 简化的 UART 模块 - 直接内存映射接口
 * 不使用 AXI，直接提供读写接口
 */
class SimpleUART extends Module {
  val io = IO(new Bundle {
    val write = Input(Bool())
    val wdata = Input(UInt(8.W))
  })
  
  val uart = Module(new SimUART)
  uart.io.clock := clock
  uart.io.reset := reset
  uart.io.valid := io.write
  uart.io.data := io.wdata
}

