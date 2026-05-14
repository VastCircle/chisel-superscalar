package top

import chisel3._
import chisel3.util.{Cat, log2Ceil}
import difftest.common.DifftestMem
import org.chipsalliance.cde.config.Parameters
import org.chipsalliance.diplomacy.lazymodule.{InModuleBody, LazyModule, LazyModuleImp}

import freechips.rocketchip.amba.AMBACorrupt
import freechips.rocketchip.amba.axi4._
import freechips.rocketchip.diplomacy.{AddressSet, RegionType, TransferSizes}
import freechips.rocketchip.resources.DiplomaticSRAM
import freechips.rocketchip.subsystem.{CanHaveMasterAXI4MemPort, ExtMem}
import freechips.rocketchip.util.{BundleMap, SeqMemToAugmentedSeqMem}

class AXI4DifftestRAM(
    address: AddressSet,
    cacheable: Boolean = true,
    executable: Boolean = true,
    beatBytes: Int = 4,
    devName: Option[String] = None,
    errors: Seq[AddressSet] = Nil,
    wcorrupt: Boolean = true)
  (implicit p: Parameters) extends DiplomaticSRAM(address, beatBytes, devName) {
  val node = AXI4SlaveNode(Seq(AXI4SlavePortParameters(
    Seq(AXI4SlaveParameters(
      address       = List(address) ++ errors,
      resources     = resources,
      regionType    = if (cacheable) RegionType.UNCACHED else RegionType.IDEMPOTENT,
      executable    = executable,
      supportsRead  = TransferSizes(1, beatBytes),
      supportsWrite = TransferSizes(1, beatBytes),
      interleavedId = Some(0))),
    beatBytes  = beatBytes,
    requestKeys = if (wcorrupt) Seq(AMBACorrupt) else Seq(),
    minLatency = 1)))

  private val outer = this

  lazy val module = new Impl
  class Impl extends LazyModuleImp(this) {
    val (in, edgeIn) = node.in(0)
    val memByte = BigInt(1) << mask.count(identity)
    val mem = DifftestMem(memByte, beatBytes)
    val address = outer.address

    val corrupt = if (edgeIn.bundle.requestFields.contains(AMBACorrupt)) {
      Some(SyncReadMem(1 << mask.count(identity), UInt(2.W)))
    } else {
      None
    }

    val rAddr = Cat((mask zip (in.ar.bits.addr >> log2Ceil(beatBytes)).asBools).filter(_._1).map(_._2).reverse)
    val wAddr = Cat((mask zip (in.aw.bits.addr >> log2Ceil(beatBytes)).asBools).filter(_._1).map(_._2).reverse)
    val rSel0 = address.contains(in.ar.bits.addr)
    val wSel0 = address.contains(in.aw.bits.addr)

    val wFull = RegInit(false.B)
    val wId   = Reg(UInt())
    val wEcho = Reg(BundleMap(in.params.echoFields))
    val rSel1 = Reg(Bool())
    val wSel1 = Reg(Bool())

    when (in.b.fire) { wFull := false.B }
    when (in.aw.fire) { wFull := true.B }

    when (in.aw.fire) {
      wId := in.aw.bits.id
      wSel1 := wSel0
      wEcho :<= in.aw.bits.echo
    }

    val wData = VecInit.tabulate(beatBytes) { i => in.w.bits.data(8 * (i + 1) - 1, 8 * i) }
    when (in.aw.fire && wSel0) {
      mem.write(wAddr, wData, in.w.bits.strb.asBools)
      corrupt.foreach(_.write(wAddr, in.w.bits.user(AMBACorrupt).asUInt))
    }

    in.b.valid := wFull
    in.aw.ready := in.w.valid && (in.b.ready || !wFull)
    in.w.ready := in.aw.valid && (in.b.ready || !wFull)

    in.b.bits.id   := wId
    in.b.bits.resp := Mux(wSel1, AXI4Parameters.RESP_OKAY, AXI4Parameters.RESP_DECERR)
    in.b.bits.echo :<= wEcho

    val rFull = RegInit(false.B)
    val rId   = Reg(UInt())
    val rEcho = Reg(BundleMap(in.params.echoFields))

    when (in.r.fire) { rFull := false.B }
    when (in.ar.fire) { rFull := true.B }

    when (in.ar.fire) {
      rId := in.ar.bits.id
      rSel1 := rSel0
      rEcho :<= in.ar.bits.echo
    }

    val ren = in.ar.fire && rSel0
    val rData = mem.readAndHold(rAddr, ren)
    val rCorrupt = corrupt.map(_.readAndHold(rAddr, ren)(0)).getOrElse(false.B)

    in.r.valid := rFull
    in.ar.ready := in.r.ready || !rFull

    in.r.bits.id   := rId
    in.r.bits.resp := Mux(rSel1, Mux(rCorrupt, AXI4Parameters.RESP_SLVERR, AXI4Parameters.RESP_OKAY), AXI4Parameters.RESP_DECERR)
    in.r.bits.data := Cat(rData.reverse)
    in.r.bits.echo :<= rEcho
    in.r.bits.last := true.B
  }
}

class SimDifftestAXIMem(edge: AXI4EdgeParameters, size: BigInt, base: BigInt = 0)(implicit p: Parameters) extends LazyModule {
  val node = AXI4MasterNode(List(edge.master))
  val srams = AddressSet.misaligned(base, size).map { aSet =>
    LazyModule(new AXI4DifftestRAM(
      address = aSet,
      beatBytes = edge.bundle.dataBits / 8,
      wcorrupt = edge.slave.requestKeys.contains(AMBACorrupt)))
  }
  val xbar = AXI4Xbar()
  srams.foreach { s => s.node := AXI4Buffer() := AXI4Fragmenter() := xbar }
  xbar := node
  lazy val module = new LazyModuleImp(this) {}
  val io_axi4 = InModuleBody { node.makeIOs() }
}

object SimDifftestAXIMem {
  def connectMem(dut: CanHaveMasterAXI4MemPort)(implicit p: Parameters): Seq[SimDifftestAXIMem] = {
    dut.mem_axi4.zip(dut.memAXI4Node.in).map { case (io, (_, edge)) =>
      val mem = LazyModule(new SimDifftestAXIMem(edge, base = p(ExtMem).get.master.base, size = p(ExtMem).get.master.size))
      Module(mem.module).suggestName("mem")
      mem.io_axi4.head <> io
      mem
    }.toSeq
  }
}
