package superscalar.generator.system

import org.chipsalliance.cde.config.Config

import freechips.rocketchip.subsystem.HierarchicalLocation

import superscalar.subsystem.SuperscalarCrossingParams

class WithNSuperscalarCores(
  n: Int,
  location: HierarchicalLocation,
  crossing: SuperscalarCrossingParams
) extends superscalar.system.WithNSuperscalarCores(n, location, crossing) {
  def this(n: Int, location: HierarchicalLocation) = this(n, location, SuperscalarCrossingParams())
  def this(n: Int) = this(n, freechips.rocketchip.subsystem.InSubsystem)
}

class SuperscalarBringupConfig extends Config(
  new superscalar.system.SuperscalarBringupConfig
)
