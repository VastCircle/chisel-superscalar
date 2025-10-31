package superscalar

import chisel3._
import chisel3.util._

// AXI4-Lite 读地址通道
class AXI4LiteAR(addrWidth: Int) extends Bundle {
  val addr = UInt(addrWidth.W)
  val prot = UInt(3.W)  // Protection type
}

// AXI4-Lite 读数据通道
class AXI4LiteR(dataWidth: Int) extends Bundle {
  val data = UInt(dataWidth.W)
  val resp = UInt(2.W)  // Response: 0=OKAY, 1=EXOKAY, 2=SLVERR, 3=DECERR
}

// AXI4-Lite 写地址通道
class AXI4LiteAW(addrWidth: Int) extends Bundle {
  val addr = UInt(addrWidth.W)
  val prot = UInt(3.W)
}

// AXI4-Lite 写数据通道
class AXI4LiteW(dataWidth: Int) extends Bundle {
  val data = UInt(dataWidth.W)
  val strb = UInt((dataWidth/8).W)  // Write strobes
}

// AXI4-Lite 写响应通道
class AXI4LiteB extends Bundle {
  val resp = UInt(2.W)
}

// AXI4-Lite 主设备接口（Master）
class AXI4LiteMaster(addrWidth: Int = 64, dataWidth: Int = 64) extends Bundle {
  // 读地址通道
  val arvalid = Output(Bool())
  val arready = Input(Bool())
  val ar = Output(new AXI4LiteAR(addrWidth))
  
  // 读数据通道
  val rvalid = Input(Bool())
  val rready = Output(Bool())
  val r = Input(new AXI4LiteR(dataWidth))
  
  // 写地址通道
  val awvalid = Output(Bool())
  val awready = Input(Bool())
  val aw = Output(new AXI4LiteAW(addrWidth))
  
  // 写数据通道
  val wvalid = Output(Bool())
  val wready = Input(Bool())
  val w = Output(new AXI4LiteW(dataWidth))
  
  // 写响应通道
  val bvalid = Input(Bool())
  val bready = Output(Bool())
  val b = Input(new AXI4LiteB)
}

// 简化的内存请求
class MemReq(implicit val config: SuperscalarConfig) extends Bundle {
  val valid = Bool()
  val addr = UInt(config.xlen.W)
  val isWrite = Bool()
  val writeData = UInt(config.xlen.W)
  val size = UInt(3.W)  // 0=byte, 1=half, 2=word, 3=dword
}

class MemResp(implicit val config: SuperscalarConfig) extends Bundle {
  val valid = Bool()
  val data = UInt(config.xlen.W)
  val error = Bool()
}

// 内存仲裁器：将指令和数据访问请求仲裁到统一的 AXI 接口
class MemoryArbiter(implicit val config: SuperscalarConfig) extends Module {
  val io = IO(new Bundle {
    // 指令内存请求（来自 Frontend）
    val ireq = Flipped(Decoupled(new Bundle {
      val addr = UInt(config.xlen.W)
    }))
    val iresp = Decoupled(new Bundle {
      val data = Vec(config.fetchWidth, UInt(32.W))
      val valid = Vec(config.fetchWidth, Bool())
    })
    
    // 数据内存请求（来自 Backend）
    val dreq = Flipped(Decoupled(new MemReq))
    val dresp = Decoupled(new MemResp)
    
    // AXI 接口
    val axi = new AXI4LiteMaster(config.xlen, config.xlen)
  })
  
  // 仲裁状态机
  val sIdle :: sIFetch :: sDRead :: sDWrite :: sWaitResp :: Nil = Enum(5)
  val state = RegInit(sIdle)
  
  // 默认输出
  io.ireq.ready := false.B
  io.iresp.valid := false.B
  io.iresp.bits.data := VecInit(Seq.fill(config.fetchWidth)(0.U(32.W)))
  io.iresp.bits.valid := VecInit(Seq.fill(config.fetchWidth)(false.B))
  
  io.dreq.ready := false.B
  io.dresp.valid := false.B
  io.dresp.bits.data := 0.U
  io.dresp.bits.valid := false.B
  io.dresp.bits.error := false.B
  
  io.axi.arvalid := false.B
  io.axi.ar.addr := 0.U
  io.axi.ar.prot := 0.U
  io.axi.rready := false.B
  
  io.axi.awvalid := false.B
  io.axi.aw.addr := 0.U
  io.axi.aw.prot := 0.U
  io.axi.wvalid := false.B
  io.axi.w.data := 0.U
  io.axi.w.strb := ((1L << (config.xlen/8)) - 1).U
  io.axi.bready := false.B
  
  // 保存请求
  val savedAddr = RegInit(0.U(config.xlen.W))
  val savedWriteData = RegInit(0.U(config.xlen.W))
  val isInstrFetch = RegInit(false.B)
  
  switch(state) {
    is(sIdle) {
      // 优先处理指令取指（避免饿死）
      when(io.ireq.valid) {
        io.ireq.ready := true.B
        savedAddr := io.ireq.bits.addr
        isInstrFetch := true.B
        state := sIFetch
      }.elsewhen(io.dreq.valid) {
        io.dreq.ready := true.B
        savedAddr := io.dreq.bits.addr
        savedWriteData := io.dreq.bits.writeData
        isInstrFetch := false.B
        when(io.dreq.bits.isWrite) {
          state := sDWrite
        }.otherwise {
          state := sDRead
        }
      }
    }
    
    is(sIFetch) {
      // 发起读请求
      io.axi.arvalid := true.B
      io.axi.ar.addr := savedAddr
      io.axi.ar.prot := 0.U
      
      when(io.axi.arready) {
        state := sWaitResp
      }
    }
    
    is(sDRead) {
      // 发起读请求
      io.axi.arvalid := true.B
      io.axi.ar.addr := savedAddr
      io.axi.ar.prot := 0.U
      
      when(io.axi.arready) {
        state := sWaitResp
      }
    }
    
    is(sDWrite) {
      // 发起写地址和写数据
      io.axi.awvalid := true.B
      io.axi.aw.addr := savedAddr
      io.axi.aw.prot := 0.U
      io.axi.wvalid := true.B
      io.axi.w.data := savedWriteData
      
      when(io.axi.awready && io.axi.wready) {
        state := sWaitResp
      }
    }
    
    is(sWaitResp) {
      when(isInstrFetch) {
        // 等待读响应（指令）
        io.axi.rready := true.B
        when(io.axi.rvalid) {
          // 简化：假设一次读取返回所有指令
          for (i <- 0 until config.fetchWidth) {
            io.iresp.bits.data(i) := io.axi.r.data((i+1)*32-1, i*32)
            io.iresp.bits.valid(i) := true.B
          }
          io.iresp.valid := true.B
          state := sIdle
        }
      }.otherwise {
        // 数据访问响应
        when(savedWriteData =/= 0.U) {  // 写操作
          io.axi.bready := true.B
          when(io.axi.bvalid) {
            io.dresp.valid := true.B
            io.dresp.bits.valid := true.B
            io.dresp.bits.error := io.axi.b.resp =/= 0.U
            state := sIdle
          }
        }.otherwise {  // 读操作
          io.axi.rready := true.B
          when(io.axi.rvalid) {
            io.dresp.valid := true.B
            io.dresp.bits.valid := true.B
            io.dresp.bits.data := io.axi.r.data
            io.dresp.bits.error := io.axi.r.resp =/= 0.U
            state := sIdle
          }
        }
      }
    }
  }
}

// 简单的 AXI 从设备 - 模拟内存
class AXI4LiteMemory(memSize: Int = 128 * 1024)(implicit val config: SuperscalarConfig) extends Module {
  val io = IO(new Bundle {
    val axi = Flipped(new AXI4LiteMaster(config.xlen, config.xlen))
  })
  
  val mem = SyncReadMem(memSize / (config.xlen/8), UInt(config.xlen.W))
  
  // 初始化一些指令
  val initData = Seq(
    "h00100093".U,  // addi x1, x0, 1
    "h00200113".U,  // addi x2, x0, 2
    "h002081b3".U,  // add x3, x1, x2
    "h00300213".U,  // addi x4, x0, 3
    "h004182b3".U,  // add x5, x3, x4
    "h00000013".U,  // nop
    "h00000013".U,  // nop
    "h00000013".U   // nop
  )
  
  // 读地址通道
  val arfire = io.axi.arvalid && io.axi.arready
  val arAddr = RegInit(0.U(config.xlen.W))
  when(arfire) {
    arAddr := io.axi.ar.addr
  }
  io.axi.arready := !io.axi.rvalid || io.axi.rready
  
  // 读数据通道
  val rvalid = RegInit(false.B)
  val rdata = RegInit(0.U(config.xlen.W))
  
  when(arfire) {
    val addr = io.axi.ar.addr >> log2Ceil(config.xlen/8)
    val readData = mem.read(addr)
    rdata := readData
    rvalid := true.B
  }.elsewhen(io.axi.rready) {
    rvalid := false.B
  }
  
  io.axi.rvalid := rvalid
  io.axi.r.data := rdata
  io.axi.r.resp := 0.U  // OKAY
  
  // 写地址通道
  val awfire = io.axi.awvalid && io.axi.awready
  val awAddr = RegInit(0.U(config.xlen.W))
  when(awfire) {
    awAddr := io.axi.aw.addr
  }
  io.axi.awready := (!io.axi.wvalid || io.axi.wready) && (!io.axi.bvalid || io.axi.bready)
  
  // 写数据通道
  val wfire = io.axi.wvalid && io.axi.wready
  when(wfire && awfire) {
    val addr = io.axi.aw.addr >> log2Ceil(config.xlen/8)
    mem.write(addr, io.axi.w.data)
  }
  io.axi.wready := io.axi.awvalid && (!io.axi.bvalid || io.axi.bready)
  
  // 写响应通道
  val bvalid = RegInit(false.B)
  when(wfire && awfire) {
    bvalid := true.B
  }.elsewhen(io.axi.bready) {
    bvalid := false.B
  }
  
  io.axi.bvalid := bvalid
  io.axi.b.resp := 0.U  // OKAY
}

