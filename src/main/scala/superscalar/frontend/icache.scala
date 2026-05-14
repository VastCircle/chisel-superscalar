package superscalar.frontend

import chisel3._
import chisel3.util._
import superscalar.common._
import utility.DataHoldBypass
import org.chipsalliance.cde.config.Parameters
import chisel3.util.random._
import freechips.rocketchip.tilelink._
import bus.tilelink._

case class ICacheConfig(
  numSets: Int = 64,          // 缓存组数（64 组）
  blockSize: Int = 64,        // 每个缓存块大小（64字节 = 16条指令）
  numWays: Int = 4,           // 路数（4路组相联）
  fetchBytes: Int = 8,       // 每次取指字节数（4条指令）
  numBanks: Int = 1           // 存储体数量（双体交错）
) {
  require(isPow2(numSets), "numSets must be power of 2")
  require(isPow2(blockSize), "blockSize must be power of 2")
  require(isPow2(numWays), "numWays must be power of 2")
  require(numBanks == 1 || numBanks == 2, "numBanks must be 1 or 2")

  def generatePipeControl(lastFire: Bool, thisFire: Bool, thisFlush: Bool, lastFlush: Bool): Bool = {
    val valid = RegInit(false.B)
    when(thisFlush)(valid := false.B)
      .elsewhen(lastFire && !lastFlush)(valid := true.B)
      .elsewhen(thisFire)(valid := false.B)
    valid
  }
  
  val offsetBits = log2Ceil(blockSize)        // 块内偏移位数（6位）
  val indexBits = log2Ceil(numSets)           // 索引位数（6位）
  val wordsPerBlock = blockSize / 4           // 每块的字数（16个字）
  val refillCycles = blockSize / 8            // 重填周期数（8个周期）
  val wordBits = fetchBytes * 8               // 取指位宽（128位）
  val untagBits = offsetBits + indexBits      // 非标签位数
  val tagBits = 40 - untagBits                // 标签位数
  val isDM = numWays == 1                     // 是否直接映射
}

/**
 * ICache 请求信号
 */
class ICacheReq(implicit p: Parameters) extends SSBundle()(p) {
  val addr = UInt(ssParams.xlen.W)
}

/**
 * ICache 响应信号
 */
class ICacheResp(cacheConfig: ICacheConfig)(implicit p: Parameters) extends SSBundle()(p) {
  val data = UInt(cacheConfig.wordBits.W)
  val replay = Bool()
  val ae = Bool()  // access exception
}

class toIfuIO(implicit p: Parameters) extends SSBundle()(p) {
  val icacheResp = Valid(new ICacheResp(ICacheConfig()))
  val icacheReady = Bool()
}


class toIcacheIO(implicit p: Parameters) extends SSBundle()(p) {
  val icacheStop = Bool()
  val ifuReady = Bool()
}
/**

 */
class ICache(cacheConfig: ICacheConfig = ICacheConfig())(implicit p: Parameters) extends SSModule {
  val io = IO(new Bundle {
    // CPU 侧接口（基于 BOOM 设计）
    val ftqReq = Flipped(new ftqToIcacheIO)

    // 让icache 发起itlb 访问 
    // val toitlb = Output(Bool())
    
    val toIfu = new toIfuIO()
    // val invalidate = Input(Bool())             // 缓存失效信号
    val fromIfu = Flipped(new toIcacheIO())

    
    // 性能计数器
    val perf = Output(new Bundle {
      val acquire = Bool()
    })

    // 内存侧接口（TileLink-UL）
    val mem = new TLBundle(SSTileLink.imemBundleParams(1))

  })
  
  import cacheConfig._

  def row(addr: UInt) = addr(untagBits-1, offsetBits-log2Ceil(refillCycles))
  def refillrow(addr: UInt) = addr(offsetBits - 1, offsetBits-log2Ceil(refillCycles))

  // 流水线准备好接收数据了
  val s0_valid = WireInit(false.B)
  val s1_ready, s2_ready = WireInit(false.B)
  val s0_fire,s1_fire, s2_fire = WireInit(false.B)
  val s0_flush,s1_flush,s2_flush = WireInit(false.B)

  val refill_valid = RegInit(false.B)


  val refill_epoch = RegInit(0.U(2.W))  // 当前epoch（2位足够，可区分4个epoch）
  val refill_epoch_reg = RegInit(0.U(2.W))  // 当前refill所属的epoch

  when (io.ftqReq.redirect.valid) {
    refill_epoch := refill_epoch + 1.U
  }



  // ========== 3阶段流水线信号 ==========
  // ******* s0: 请求阶段，接收虚拟地址请求，从Tag Array读取tag,从data Array 读取数据 ******
  s0_valid := io.ftqReq.req.valid
  s0_flush := io.ftqReq.redirect.valid
  val s0_vaddr = io.ftqReq.req.bits.startPC
  s0_fire := s0_valid && s1_ready && !s0_flush && io.fromIfu.ifuReady

  val s0_row = row(s0_vaddr)

  // 请求
  io.ftqReq.req.ready := s1_ready && io.fromIfu.ifuReady
  io.toIfu.icacheReady := s1_ready
  
  // ******* s1: 标签比较阶段，和传递过来的物理地址比较 *******
  val s1_valid = cacheConfig.generatePipeControl(s0_fire,s1_fire, s1_flush, s0_flush)
  s1_flush := io.ftqReq.redirect.valid
  val s1_vaddr = RegEnable(s0_vaddr,0.U.asTypeOf(s0_vaddr),s0_fire)

  val s1_tag_hit = Wire(Vec(cacheConfig.numWays, Bool()))
  val s1_hit = s1_tag_hit.reduce(_||_)


  val s1_row = row(s1_vaddr)

  val s1_data = Wire(Vec(cacheConfig.numWays, UInt(wordBits.W)))


  s1_fire  := s1_valid && s2_ready && !s1_flush
  s1_ready := s2_ready || !s1_valid 

  
  // ******* s2: 数据输出阶段 *******
  val s1_refill_match_s0,s2_refill_match_s0,s2_refill_match_s1 = WireInit(false.B)

  val redirect_req = io.ftqReq.redirect.valid
  val redirect_reg = RegInit(false.B)

  when (s2_fire) {
    redirect_reg := false.B
  }.elsewhen(redirect_req && refill_valid) {
    redirect_reg := true.B
  }

  val redirect = redirect_reg || redirect_req
  dontTouch(redirect)

  dontTouch(s1_refill_match_s0)
  dontTouch(s2_refill_match_s0)
  dontTouch(s2_refill_match_s1)

  val s2_valid = cacheConfig.generatePipeControl(s1_fire, s2_fire, s2_flush && !refill_valid, s1_flush)
  
  s2_flush := io.ftqReq.redirect.valid
  val s2_hit   = RegEnable(s1_hit,false.B,s1_fire)
  val s2_data  = RegEnable(s1_data,0.U.asTypeOf(s1_data),s1_fire)
  val s2_vaddr = RegEnable(s1_vaddr,0.U.asTypeOf(s1_vaddr),s1_fire)



  // ========== 缓存存储 ==========
  // Tag 数组：按set排布，每个set有numWays个tag
  val tagArray = SyncReadMem(numSets, Vec(numWays, UInt(tagBits.W)))


  val tagRdata = tagArray.read(s0_vaddr(untagBits-1, offsetBits), s0_fire)
  val s1_tag_array = DataHoldBypass(tagRdata,RegNext(s0_fire))

  // Valid bit 数组：标记缓存块是否有效
  val vbArray = RegInit(0.U((numSets * numWays).W))
  
  // ========== 重填逻辑 ==========
  val invalidated = Reg(Bool())
  val refill_fire = io.mem.a.fire
  val refill_cnt = RegInit(0.U(log2Ceil(refillCycles).W))

  val refill_one_beat = io.mem.d.fire
  val refill_done = refill_one_beat && refill_cnt === (refillCycles - 1).U
  // val refill_active = refill_valid && !refill_is_stale  // 只有"新世界"的refill才算active

  // 命中了，就直接fire了 ，或者refill 完成了
  // 很明显，这样的话 s2在refill的时候就是一个阻塞的状态
  // 需要ifu 那边能够接受到icache 返回的数据,要不然就不发送
 val s2_data_valid = s2_hit || (!s2_hit && ((refill_done ) || s2_refill_match_s0 || s2_refill_match_s1 ))

  // TODO: redirect时理论不需要 icacheStop 就可以握手了,我先不管吧
  s2_fire  := s2_valid && s2_data_valid && !io.fromIfu.icacheStop 
  s2_ready := (s2_data_valid && !io.fromIfu.icacheStop) || !s2_valid 



  // 这个 ！RegNext(refill_valid) , 就是为了防止下一拍的miss
  val s2_miss = s2_valid && !s2_hit && !RegNext(refill_valid)
  
  // 在s2时有效，锁存refill_paddr
  // ifu 传递过来的物理地址
  // val refillPaddr = RegEnable(io.fromIfu.s1_paddr, s1_valid && !(refillValid || s2_miss))
  val refill_vaddr = s2_vaddr
  val refill_tag = refill_vaddr(tagBits + untagBits - 1, untagBits)
  val refill_idx = refill_vaddr(untagBits - 1, offsetBits)

  // val refill_addr_reg = RegEnable(refill_vaddr, refill_fire)
  // val refill_idx_reg = refill_addr_reg(untagBits - 1, offsetBits)
  // val refill_tag_reg = refill_addr_reg(tagBits + untagBits - 1, untagBits)

  when (refill_fire) {
    refill_cnt := 0.U
  }.elsewhen (refill_one_beat) {
    refill_cnt := Mux(refill_done, 0.U, refill_cnt + 1.U)
  }
  
 
  // 重填计数和完成信号
  
  // 替换策略：通过LFSR选择替换的way
  val replWay = if (isDM) 0.U else LFSR(16, refill_fire)(log2Ceil(numWays)-1, 0)

  dontTouch(replWay)
  
  // ========== 标签比较逻辑 ==========
  // 当最后一个beat写入完成后，更新tag_array
  when (refill_done) {
    tagArray.write(refill_idx, VecInit(Seq.fill(numWays)(refill_tag)), 
                   Seq.tabulate(numWays)(replWay === _.U))
  }
  
  // 更新valid bit数组
  when (refill_one_beat) {
    vbArray := vbArray.bitSet(Cat(replWay, refill_idx), refill_done && !invalidated)
  }
  
  // 缓存失效处理
  // when (io.invalidate) {
    // vbArray := 0.U
    // invalidated := true.B
  // }
  // 
  // s1阶段标签比较,是否命中
  // 检查当前s1请求是否与正在进行的refill匹配
  val s1_idx = s1_vaddr(untagBits-1, offsetBits)
  val s1_tag = s1_vaddr(ssParams.vaddrBitsExtended-1, untagBits)
  dontTouch(s1_tag)

  val s0_idx = s0_vaddr(untagBits-1, offsetBits)
  val s0_tag = s0_vaddr(ssParams.vaddrBitsExtended-1, untagBits)

  val refill_match_s1 = s2_valid  && !s2_hit &&  (refill_idx === s1_idx) && (refill_tag === s1_tag) && refill_valid && s1_valid
  val refill_match_s0 = s2_valid  && !s2_hit &&  (refill_idx === s0_idx) && (refill_tag === s0_tag) && refill_valid && s0_valid

  s1_refill_match_s0 := RegEnable(refill_match_s0, false.B, s0_fire)
  // 如果有两个连续的读 ， 且第一个miss 了 ， 就需要去bypass了 , 要不然接受到的是旧的数据
  s2_refill_match_s1 := RegEnable(refill_match_s1 ,false.B,s1_fire)

  s2_refill_match_s0 := RegEnable(s1_refill_match_s0,false.B,s1_fire)



  
  for (i <- 0 until numWays) {
    // 修复索引位宽问题：确保索引位宽足够
    val vb_idx = Cat(i.U(log2Ceil(numWays).W), s1_idx)
    val s1_vb = vbArray(vb_idx)
    dontTouch(s1_vb)
    val tag = s1_tag_array(i)
    val normal_hit = s1_vb && tag === s1_tag
    s1_tag_hit(i) := normal_hit 
  }

  dontTouch(s1_tag_hit)





  
  // 确保最多只有一路命中
  assert(PopCount(s1_tag_hit) <= 1.U || !s1_valid)


  val refill_buffer = Reg(Vec(refillCycles, UInt(wordBits.W)))
  
  // ========== 数据数组 ==========
  val ramDepth = numSets * refillCycles
  
  // 根据bank数量选择不同的实现
    // 单体实现
    // 一次8字节的写入
    // 需要写 refillCycles周期
    // val dataArray = SyncReadMem(ramDepth, Vec(numWays, UInt(wordBits.W)))
  val dataArray = SyncReadMem(ramDepth, Vec(numWays, UInt(wordBits.W)))
    

  val refill_row = refillrow(refill_vaddr)  // 真正需要的行


  val s0_ren = s0_fire // 握手的时候读取
  val wen = refill_one_beat && !invalidated

  dontTouch(wen)
    

  val mem_idx = Mux(refill_one_beat, 
                    (refill_idx << log2Ceil(refillCycles)) | refill_cnt, 
                    row(s0_vaddr))
    
  val wmask = UIntToOH(replWay)(numWays-1, 0).asBools
    
  // TODO: 目前在refill 结束的时候才认为是握手，理论上是不是在接受到需要的数据的时候就可以握手了
  // 写入数据
  when (wen) {
    // 将64位数据扩展到wordBits位
    val expandedData = if (wordBits == 64) io.mem.d.bits.data
                      else Cat(io.mem.d.bits.data, io.mem.d.bits.data)
    dataArray.write(mem_idx, VecInit(Seq.fill(numWays) { expandedData }), wmask)
    refill_buffer(refill_cnt) := io.mem.d.bits.data
  }

  // 暂存下来需要refill的数据
  // bypass 的原因是由于是s0阶段发起的读tag,在refill_done 的时候才更新新的tag,s1阶段比较的tag可能是无效的 
  // 同样此时s0读取的tag也是不对的，就需要bypass
  // val refill_data = DataHoldBypass(io.mem.resp.bits.data,refill_one_beat && refill_row === mem_idx)

    // 把s1 对应的也存下来 ， 需要bypass的
  // val s1_refill_bypass_data = DataHoldBypass(io.mem.resp.bits.data,refill_one_beat && s1_row === mem_idx)
  // val s0_refill_bypass_data = DataHoldBypass(io.mem.resp.bits.data,refill_one_beat && s0_row === mem_idx)




    // 保持并寄存,s1_data 是整行的数据 ，包括很多个way
  s1_data := DataHoldBypass(dataArray.read(row(s0_vaddr), s0_ren),RegNext(s0_ren))


  // ========== s2阶段：数据输出 ==========
  val s2_tag_hit = RegEnable(s1_tag_hit,0.U.asTypeOf(s1_tag_hit),s1_fire)
  val s2_hit_way = OHToUInt(s2_tag_hit)
  val s2_way_mux = Mux1H(s2_tag_hit, s2_data) // 选择一行
  
  // 检查s2阶段是否是refill期间的hit
  // val s2_refill_match = RegEnable(refill_match, false.B, s1_fire)
  
  // 保护关键信号不被优化
  dontTouch(s2_hit)
  dontTouch(s2_way_mux)
  // dontTouch(refill_data)
  dontTouch(s2_tag_hit)
  dontTouch(io.mem.d.bits.data)
  dontTouch(s1_data)
  dontTouch(refill_row)
  dontTouch(mem_idx)
  // dontTouch(s2_bypass_en)
  
  // 输出响应
  // toIfu 是单向的,只有握手了才拉高valid信号
  // 如果是refill期间的hit，使用refill数据；否则使用正常的缓存数据或refill数据
  // io.toIfu.icacheResp.bits.data := Mux(s2_hit && !(s2_refill_match_s0 || s2_refill_match_s1), s2_way_mux, 
  //                                  Mux(s2_refill_match_s0,s0_refill_bypass_data,
  //                                  Mux(s2_refill_match_s1,s1_refill_bypass_data,refill_data)))
  val s2_refill_row = refillrow(s2_vaddr)

  io.toIfu.icacheResp.bits.data := Mux(s2_hit && !(s2_refill_match_s0 || s2_refill_match_s1), s2_way_mux, 
                                   Mux(io.mem.d.fire && s2_refill_row === 7.U, io.mem.d.bits.data,
                                   refill_buffer(s2_refill_row)))


  dontTouch(s2_refill_match_s0)
  dontTouch(s2_refill_match_s1)

  dontTouch(s2_refill_row)


  io.toIfu.icacheResp.bits.ae := false.B
  io.toIfu.icacheResp.bits.replay := false.B
  io.toIfu.icacheResp.valid := s2_fire && !io.fromIfu.icacheStop && !redirect_reg
  

  // ========== 内存接口 ==========
  // 发现s2_miss，向内存发起请求
  io.mem.a.valid := !(s2_refill_match_s0 || s2_refill_match_s1) && s2_miss && !redirect_req && s2_valid && !refill_valid
  io.mem.a.bits.opcode := TLMessages.Get
  io.mem.a.bits.param := 0.U
  io.mem.a.bits.size := log2Ceil(blockSize).U
  io.mem.a.bits.source := 0.U
  io.mem.a.bits.address := (refill_vaddr >> offsetBits) << offsetBits
  io.mem.a.bits.mask := Fill(SSTileLink.beatBytes, 1.U(1.W))
  io.mem.a.bits.data := 0.U
  io.mem.a.bits.corrupt := false.B
  io.mem.a.bits.user := DontCare
  io.mem.a.bits.echo := DontCare

  when (io.mem.a.fire) {
    printf(p"[ICacheTL] opcode=${io.mem.a.bits.opcode} size=${io.mem.a.bits.size} addr=0x${Hexadecimal(io.mem.a.bits.address)} mask=0x${Hexadecimal(io.mem.a.bits.mask)}\n")
  }

  io.mem.d.ready := true.B
  when (io.mem.d.fire) {
    assert(io.mem.d.bits.opcode === TLMessages.AccessAckData, "ICache refill expects AccessAckData")
    assert(!io.mem.d.bits.denied, "ICache refill should not be denied")
    assert(!io.mem.d.bits.corrupt, "ICache refill should not be corrupt")
  }
  
  // 性能计数器
  io.perf.acquire := io.mem.a.fire
  
  // ========== 重填状态控制 ==========
  // 用来控制发送请求的

  when (!refill_valid) { invalidated := false.B }
  when (refill_fire) { 
    refill_valid := true.B 
    refill_epoch_reg := refill_epoch  // 记录这个refill属于哪个epoch
  }
  when (refill_done) { refill_valid := false.B }
}

/**
 * ICache 包装器 - 适配 Frontend 接口
 * 
 * 将 Frontend 的简单接口转换为 ICache 的 BOOM 风格接口
 */
class ICacheWrapper(cacheConfig: ICacheConfig = ICacheConfig())(implicit p: Parameters) extends SSModule {
  val io = IO(new Bundle {
    // Frontend 侧接口
    val ftqReq = Flipped(Decoupled(new ICacheReq))
    
    // 内存侧接口
    val mem = new TLBundle(SSTileLink.imemBundleParams(1))
   
  })
  
  val cache = Module(new ICache(cacheConfig))

  cache.io.ftqReq <> io.ftqReq
  
  // 连接内存接口
  cache.io.mem <> io.mem
}
