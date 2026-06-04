package superscalar.system

import org.chipsalliance.cde.config.Parameters

import freechips.rocketchip.devices.tilelink._
import freechips.rocketchip.subsystem._
import freechips.rocketchip.util.DontTouch
import sifive.blocks.devices.uart.HasPeripheryUART

import superscalar.subsystem.{SuperscalarSubsystem, SuperscalarSubsystemModuleImp}

/** Example top-level system that wraps the SuperscalarSubsystem with standard Rocket-Chip periphery. */
class ExampleSuperscalarSystem(implicit p: Parameters) extends SuperscalarSubsystem
    with HasAsyncExtInterrupts
    with CanHaveMasterAXI4MemPort
    with CanHaveMasterAXI4MMIOPort
    with CanHaveSlaveAXI4Port
    with HasPeripheryUART {
  // BootROM drives the tile reset vector during bring-up.
  val bootROM = p(BootROMLocated(location)).map { BootROM.attach(_, this, CBUS) }
  val maskROMs = p(MaskROMLocated(location)).map { MaskROM.attach(_, this, CBUS) }

  override lazy val module = new ExampleSuperscalarSystemModuleImp(this)
}

class ExampleSuperscalarSystemModuleImp[+L <: ExampleSuperscalarSystem](_outer: L)
    extends SuperscalarSubsystemModuleImp(_outer)
    with HasRTCModuleImp
    with HasExtInterruptsModuleImp
    with DontTouch
