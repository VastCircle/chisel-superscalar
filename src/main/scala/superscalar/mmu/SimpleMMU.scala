package superscalar.mmu

import chisel3._
import chisel3.util._
import org.chipsalliance.cde.config.Parameters
import superscalar.common._
import superscalar.lsu.TLBReq

// Legacy one-cycle address checker kept for narrow MMU/PMA unit tests.
class SimpleMMU(numPorts: Int, regions: Seq[PmaRegion] = PmaDefaults.regions)(implicit p: Parameters) extends SSModule {
  require(regions.nonEmpty, "SimpleMMU requires at least one address region")

  val io = IO(new Bundle {
    val ports = Vec(numPorts, Flipped(new TLBReq))
  })

  private def inRegion(addr: UInt, region: PmaRegion): Bool = {
    val base = region.base.U(pAddrBits.W)
    val upper = region.base + region.size
    if (upper >= (BigInt(1) << pAddrBits)) {
      addr >= base
    } else {
      val bound = upper.U(pAddrBits.W)
      addr >= base && addr < bound
    }
  }

  for (port <- io.ports) {
    port.req.ready := true.B

    val req_fire = port.req.fire
    val req_valid = RegNext(req_fire, false.B)
    val req_vaddr = RegEnable(port.req.bits.vaddr, 0.U.asTypeOf(port.req.bits.vaddr), req_fire)
    val req_cmd = RegEnable(port.req.bits.cmd, 0.U.asTypeOf(port.req.bits.cmd), req_fire)
    val req_is_paddr = RegEnable(port.req.bits.is_paddr, false.B, req_fire)

    val translated_paddr = Wire(UInt(pAddrBits.W))
    translated_paddr := req_vaddr(pAddrBits - 1, 0)

    val region_hits = VecInit(regions.map(region => inRegion(translated_paddr, region)))
    val hit = region_hits.reduce(_ || _)

    val cacheable = Mux(hit, Mux1H(region_hits, VecInit(regions.map(_.cacheable.B))), false.B)
    val mmio = Mux(hit, Mux1H(region_hits, VecInit(regions.map(_.mmio.B))), false.B)
    val readable = Mux(hit, Mux1H(region_hits, VecInit(regions.map(_.readable.B))), false.B)
    val writable = Mux(hit, Mux1H(region_hits, VecInit(regions.map(_.writable.B))), false.B)

    val is_write = req_cmd === freechips.rocketchip.rocket.M_XWR
    val access_denied = req_valid && (!hit || Mux(is_write, !writable, !readable))
    val access_cause = Mux(is_write,
      freechips.rocketchip.rocket.Causes.store_access.U(ssParams.xlen.W),
      freechips.rocketchip.rocket.Causes.load_access.U(ssParams.xlen.W)
    )

    port.resp.paddr := Mux(req_is_paddr, req_vaddr(pAddrBits - 1, 0), translated_paddr)
    port.resp.miss := false.B
    port.resp.exception := access_denied
    port.resp.exc_cause := Mux(access_denied, access_cause, 0.U)
    port.resp.cacheable := req_valid && cacheable
    port.resp.mmio := req_valid && mmio
    port.resp.pmp_valid := req_valid
    port.resp.pmp_exception := false.B
    port.resp.pmp_cacheable := req_valid && cacheable
    port.resp.pmp_mmio := req_valid && mmio
  }
}

object SimpleMMU {
  def apply(numPorts: Int)(implicit p: Parameters): SimpleMMU = Module(new SimpleMMU(numPorts))
}
