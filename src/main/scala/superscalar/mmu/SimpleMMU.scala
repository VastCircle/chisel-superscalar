package superscalar.mmu

import chisel3._
import chisel3.util._
import org.chipsalliance.cde.config.Parameters
import superscalar.common._
import superscalar.lsu.TLBReq

case class SimpleMMURegion(
  base: BigInt,
  size: BigInt,
  readable: Boolean,
  writable: Boolean,
  cacheable: Boolean,
  mmio: Boolean
)

object SimpleMMURegion {
  def dram(base: BigInt, size: BigInt): SimpleMMURegion =
    SimpleMMURegion(base, size, readable = true, writable = true, cacheable = true, mmio = false)

  def mmio(base: BigInt, size: BigInt, readable: Boolean = true, writable: Boolean = true): SimpleMMURegion =
    SimpleMMURegion(base, size, readable = readable, writable = writable, cacheable = false, mmio = true)
}

object SimpleMMUDefaults {
  val dramBase: BigInt = BigInt("80000000", 16)
  val dramSize: BigInt = 2L * 1024 * 1024 * 1024

  val regions: Seq[SimpleMMURegion] = Seq(
    SimpleMMURegion.dram(dramBase, dramSize)
  )
}

class SimpleMMU(numPorts: Int, regions: Seq[SimpleMMURegion] = SimpleMMUDefaults.regions)(implicit p: Parameters) extends SSModule {
  require(regions.nonEmpty, "SimpleMMU requires at least one address region")

  val io = IO(new Bundle {
    val ports = Vec(numPorts, Flipped(new TLBReq))
  })

  private def inRegion(addr: UInt, region: SimpleMMURegion): Bool = {
    val base = region.base.U(PAddrBits.W)
    val upper = region.base + region.size
    if (upper >= (BigInt(1) << PAddrBits)) {
      addr >= base
    } else {
      val bound = upper.U(PAddrBits.W)
      addr >= base && addr < bound
    }
  }

  for (port <- io.ports) {
    port.req.ready := true.B

    val reqFire = port.req.fire
    val reqValid = RegNext(reqFire, false.B)
    val reqVaddr = RegEnable(port.req.bits.vaddr, 0.U.asTypeOf(port.req.bits.vaddr), reqFire)
    val reqCmd = RegEnable(port.req.bits.cmd, 0.U.asTypeOf(port.req.bits.cmd), reqFire)
    val reqIsPaddr = RegEnable(port.req.bits.is_paddr, false.B, reqFire)

    val translatedPaddr = Wire(UInt(PAddrBits.W))
    translatedPaddr := reqVaddr(PAddrBits - 1, 0)

    val regionHits = VecInit(regions.map(region => inRegion(translatedPaddr, region)))
    val hit = regionHits.reduce(_ || _)

    val cacheable = Mux(hit, Mux1H(regionHits, VecInit(regions.map(_.cacheable.B))), false.B)
    val mmio = Mux(hit, Mux1H(regionHits, VecInit(regions.map(_.mmio.B))), false.B)
    val readable = Mux(hit, Mux1H(regionHits, VecInit(regions.map(_.readable.B))), false.B)
    val writable = Mux(hit, Mux1H(regionHits, VecInit(regions.map(_.writable.B))), false.B)

    val isWrite = reqCmd === freechips.rocketchip.rocket.M_XWR
    val accessDenied = reqValid && (!hit || Mux(isWrite, !writable, !readable))
    val unsupportedMmio = reqValid && mmio
    val accessCause = Mux(isWrite,
      freechips.rocketchip.rocket.Causes.store_access.U(ssParams.xlen.W),
      freechips.rocketchip.rocket.Causes.load_access.U(ssParams.xlen.W)
    )

    port.resp.paddr := Mux(reqIsPaddr, reqVaddr(PAddrBits - 1, 0), translatedPaddr)
    port.resp.miss := false.B
    port.resp.exception := accessDenied || unsupportedMmio
    port.resp.exc_cause := Mux(accessDenied || unsupportedMmio, accessCause, 0.U)
    port.resp.cacheable := reqValid && cacheable
    port.resp.mmio := reqValid && mmio
  }
}

object SimpleMMU {
  def apply(numPorts: Int)(implicit p: Parameters): SimpleMMU = Module(new SimpleMMU(numPorts))
}
