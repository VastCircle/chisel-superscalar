package superscalar.backend.rename

import chisel3._
import chisel3.util._
import superscalar._
import org.chipsalliance.cde.config.Parameters
import superscalar.common._
import superscalar.backend._


class RenameIO(implicit p: Parameters) extends SSBundle {
    
    val fromDecode  = Flipped(Vec(ssParams.decodeWidth, Decoupled(new MicroOp)))


    val commit = Vec(ssParams.commitWidth, Flipped(Valid(new CommitReq)))

    val writeback = Vec(ssParams.commitWidth, Flipped(ValidIO(new BusyTableWbReq)))


    // rename 传递给dispatch 有前一个cycle的
    // TODO : dispatch 需不需要整体的ready 信号
    val toDispatch = Vec(ssParams.renameWidth, Decoupled(new MicroOp)) 

    val flush = Input(Bool()) // 不管怎么会有flush信号的

    val redirect = Input(Bool())
    
    // Export architectural register mappings for Difftest
    val archRegMap = Output(Vec(32, UInt(log2Ceil(ssParams.pregSz).W)))

}


class toRenameMapTableIO(implicit p: Parameters) extends SSBundle {

    // 要加入valid 是因为有些指令不一定有寄存器
    val read_req = Vec(ssParams.renameWidth, Valid(new MapReq))  // 查询请求
    val read_resp = Vec(ssParams.renameWidth,Flipped(new MapResp)) // 返回请求

    val write_req = Vec(ssParams.renameWidth, Valid(new RemapReq)) // 写入请求

    val commit_req = Vec(ssParams.commitWidth, Valid(new CommitReq)) // 提交请求

    val redirect = Output(Bool())
    
    // Export architectural register mappings for Difftest
    val archRegMap = Output(Vec(32, UInt(log2Ceil(ssParams.pregSz).W)))

}


// cycle 1 读取freelist table , 返回最新的rename数据

// 输入ldst ， 返回 pdst
class toFreeListIO(implicit p: Parameters) extends SSBundle {
    val req =  Vec(ssParams.renameWidth, Decoupled(new FreeListReq)) // 单独请求
    val resp = Vec(ssParams.renameWidth, Input(new FreeListResp))

    val commit = Vec(ssParams.commitWidth, Valid(new CommitReq))


    val redirect = Output(Bool())
}




// rename 阶段分两个阶段，一个阶段访问map_table获取源操作数的物理寄存器，
//一个阶段访问freelist获取目标寄存器,并且更新map_table
// rename 分为两个cycle , 第二个cycle 和dispatch 同一个cycle
// freelist 和 maptable 在第一个cycle 访问
// busyTable 在第二个cycle 访问


class Rename(implicit p: Parameters) extends SSModule {

    val io = IO(new RenameIO)

    val fromDecode = io.fromDecode


    val t0_fires ,t1_fires = WireInit(VecInit(Seq.fill(ssParams.renameWidth)(false.B)))
    val t0_readys ,t1_readys,t2_readys = WireInit(VecInit(Seq.fill(ssParams.renameWidth)(false.B)))



    // 实例化三个核心子模块
    val mapTable = Module(new RenameMapTable)
    val freeList = Module(new FreeList)
    val busyTable = Module(new BusyTable)

    freeList.io.redirect := io.redirect
    mapTable.io.redirect := io.redirect

    // ========== Stage 1: 读取映射表和查询忙状态 ==========

    // 1. 准备读取请求，从当前的微指令中提取逻辑寄存器
    val t0_mapReadReqs = Wire(Vec(ssParams.renameWidth, Valid(new MapReq)))

    t0_mapReadReqs.zip(fromDecode).foreach{ case (req, uop) =>
      req.valid := uop.valid 
      req.bits.lrs1 := uop.bits.lrs1
      req.bits.lrs2 := uop.bits.lrs2
      req.bits.lrs3 := uop.bits.lrs3
      req.bits.ldst := uop.bits.ldst
    }

    mapTable.io.read_req := t0_mapReadReqs

    mapTable.io.commit_req := io.commit

    // val t0_valid = io.fromDecode.valid
    val t0_valids = io.fromDecode.map(uop => uop.valid)  // 单独的valid 信号

    // t0_readys := io.fromDecode.map(uop => uop.ready)  // 单独的ready 信号

    t0_readys.zipWithIndex.foreach { case (ready, index) =>
      ready := !t0_valids(index) || t0_fires(index)
    }

    io.fromDecode.zip(t0_readys).foreach { case (uop, ready) =>
      uop.ready := ready
    }



    // 2. 读取映射表的响应
    // 假设第一个cycle 就得到结果了
    val t0_mapReadResp = mapTable.io.read_resp

    // 1. 准备FreeList的分配请求
    // val t0_freeListReqs = Wire(Vec(ssParams.renameWidth, new FreeListReq))

    freeList.io.req.zip(fromDecode).foreach{ case (req, uop) =>
      req.valid := uop.valid && (uop.bits.ldst =/= 0.U)
      req.bits.ldst := uop.bits.ldst
    }

    freeList.io.commit := io.commit

    // freeList.io.req := t0_freeListReqs

    val t1_valids = RegInit(VecInit(Seq.fill(ssParams.renameWidth)(false.B)))

    for (i <- 0 until ssParams.renameWidth) {
      t1_fires(i) := t1_valids(i) && t2_readys(i)
    }


    (0 until ssParams.renameWidth).foreach { i =>
      when (io.flush) {
        t1_valids(i) := false.B
      } .elsewhen(t0_fires(i)) {  // 还是不懂为什么使用t1_ready ， 先尝试一下吧
        t1_valids(i) := true.B
      }.elsewhen(t1_fires(i))  {
        t1_valids(i) := false.B
      }
    }

    val t1_mapReadResp = Wire(Vec(ssParams.renameWidth, new MapResp))
      
    t1_mapReadResp.zipWithIndex.foreach { case (resp,index) => 
       resp := RegEnable(t0_mapReadResp(index), t0_fires(index))
    }   


    // val t1_reqs = RegEnable(fromDecode, t0_valid && t1_ready) // 直接一次性传递过去
    val t1_reqs = (0 until ssParams.renameWidth).map { i =>
      RegEnable(fromDecode(i).bits, t0_fires(i))
    }

    val t0_freeListResp = freeList.io.resp
    val t1_freeListResp = Wire(Vec(ssParams.renameWidth, new FreeListResp))

    t1_freeListResp.zipWithIndex.foreach { case (resp,index) => 
       resp := RegEnable(t0_freeListResp(index), t0_valids(index) && t1_readys(index))
    }


    // 3. 准备映射表的写入请求（更新映射关系）
    
    mapTable.io.write_req.zipWithIndex.foreach{ case (req, index) =>

      req.valid :=  t1_fires(index) 
      req.bits.ldst := t1_reqs(index).ldst
      req.bits.pdst := t1_freeListResp(index).pdst

    }


    // BusyTable 在 第二个cycle 读取
    // 3. 准备BusyTable的读取请求（查询源寄存器是否就绪）
    // val t1_busyAllocReqs = Wire(Vec(ssParams.renameWidth, Valid(new BusyTableRenameReq)))

    busyTable.io.allocReqs.zipWithIndex.foreach{ case (req,index) =>
      req.valid := t1_valids(index)
      req.bits.prs1 := t1_mapReadResp(index).prs1
      req.bits.prs2 := t1_mapReadResp(index).prs2
      req.bits.prs3 := t1_mapReadResp(index).prs3
      req.bits.pdest := t1_freeListResp(index).pdst
    }

    busyTable.io.wbReqs <> io.writeback

    io.toDispatch.zipWithIndex.foreach{ case (out_uop, index) =>


      val uop = Wire(new MicroOp)

      uop := t1_reqs(index)  // 先把原来的微指令传递过去

      // 更新源操作数的物理寄存器
      // 这里还需要做一次bypass
      // bpyass 的逻辑 就是 ，对于每个源寄存器，需要去检查前面的目的寄存器 ， 然后最老的那个就要直接bypass 过来
      // 不过foldLeft 是一个串行链 , 效率确实可能没有掩码的效果好

      val prs1_bypass = (0 until index).foldLeft(t1_mapReadResp(index).prs1) { (acc,i) => 
        Mux(uop.ldst === t1_reqs(i).ldst, t1_freeListResp(i).pdst, acc)
      }

      val prs2_bypass = (0 until index).foldLeft(t1_mapReadResp(index).prs2) { (acc,i) => 
        Mux(uop.ldst === t1_reqs(i).ldst, t1_freeListResp(i).pdst, acc)
      }
      val prs3_bypass = (0 until index).foldLeft(t1_mapReadResp(index).prs3) { (acc,i) => 
        Mux(uop.ldst === t1_reqs(i).ldst, t1_freeListResp(i).pdst, acc)
      }

      uop.prs1 :=  prs1_bypass
      uop.prs2 :=  prs2_bypass
      uop.prs3 :=  prs3_bypass

      // 更新目标寄存器的物理寄存器
      uop.pdst := t1_freeListResp(index).pdst

      // 更新源操作数的就绪状态
      uop.prs1_ready := busyTable.io.ready_resps(index).prs1_ready
      uop.prs2_ready := busyTable.io.ready_resps(index).prs2_ready
      uop.prs3_ready := busyTable.io.ready_resps(index).prs3_ready

      out_uop.bits := uop

      out_uop.valid := t1_valids(index)

      t2_readys(index) := out_uop.ready

    }

    // io.toDispatch <> DontCare



    // 注意：allocReqs用于两个目的，这里复用
    // busyTable.io.allocReqs := t1_busyAllocReqs

    // ========== 握手信号处理 ==========

    // ========== Export Architectural Register Map for Difftest ==========
    io.archRegMap := mapTable.io.archRegMap

}




