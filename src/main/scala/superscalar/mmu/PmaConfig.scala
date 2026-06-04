package superscalar.mmu

case class PmaRegion(
  base: BigInt,
  size: BigInt,
  readable: Boolean,
  writable: Boolean,
  cacheable: Boolean,
  mmio: Boolean
)

object PmaRegion {
  def dram(base: BigInt, size: BigInt): PmaRegion =
    PmaRegion(base, size, readable = true, writable = true, cacheable = true, mmio = false)

  def rom(base: BigInt, size: BigInt, cacheable: Boolean = false): PmaRegion =
    PmaRegion(base, size, readable = true, writable = false, cacheable = cacheable, mmio = false)

  def mmio(base: BigInt, size: BigInt, readable: Boolean = true, writable: Boolean = true): PmaRegion =
    PmaRegion(base, size, readable = readable, writable = writable, cacheable = false, mmio = true)
}

object PmaDefaults {
  val dramBase: BigInt = BigInt("80000000", 16)
  val dramSize: BigInt = 2L * 1024 * 1024 * 1024

  // Rocket-Chip default BootROM window.
  val bootRomBase: BigInt = BigInt("10000", 16)
  val bootRomSize: BigInt = BigInt("10000", 16)

  // Standard Rocket-Chip CLINT/PLIC windows.
  val clintBase: BigInt = BigInt("02000000", 16)
  val clintSize: BigInt = BigInt("10000", 16)
  val plicBase: BigInt = BigInt("0c000000", 16)
  val plicSize: BigInt = BigInt("04000000", 16)

  // Standard UART console window.
  val uartBase: BigInt = BigInt("10000000", 16)
  val uartSize: BigInt = BigInt("1000", 16)

  val regions: Seq[PmaRegion] = Seq(
    PmaRegion.rom(bootRomBase, bootRomSize),
    PmaRegion.mmio(clintBase, clintSize),
    PmaRegion.mmio(plicBase, plicSize),
    PmaRegion.mmio(uartBase, uartSize),
    PmaRegion.dram(dramBase, dramSize),
    // Keep a slightly larger console/MMIO aperture around the UART block.
    PmaRegion.mmio(0x10000000L, 0x10000L)
  )
}
