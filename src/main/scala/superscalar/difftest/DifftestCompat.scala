package superscalar.difftest

import chisel3._
import chisel3.util._
import org.chipsalliance.cde.config.Parameters

import superscalar.common.SSCoreParamsKey

import scala.util.Try

trait CompatDifftestBundle {
  this: Bundle =>

  val coreid = UInt(8.W)

  def bridgeClassName: String
  def bridgeArgs: Seq[AnyRef] = Seq.empty
}

class DiffCSRState extends Bundle with CompatDifftestBundle {
  override val bridgeClassName = "difftest.DiffCSRState"

  val privilegeMode = UInt(64.W)
  val mstatus = UInt(64.W)
  val sstatus = UInt(64.W)
  val mepc = UInt(64.W)
  val sepc = UInt(64.W)
  val mtval = UInt(64.W)
  val stval = UInt(64.W)
  val mtvec = UInt(64.W)
  val stvec = UInt(64.W)
  val mcause = UInt(64.W)
  val scause = UInt(64.W)
  val satp = UInt(64.W)
  val mip = UInt(64.W)
  val mie = UInt(64.W)
  val mscratch = UInt(64.W)
  val sscratch = UInt(64.W)
  val mideleg = UInt(64.W)
  val medeleg = UInt(64.W)
}

class DiffInstrCommit(val numPhyRegs: Int = 32) extends Bundle with CompatDifftestBundle {
  override val bridgeClassName = "difftest.DiffInstrCommit"
  override def bridgeArgs: Seq[AnyRef] = Seq(Int.box(numPhyRegs))

  val valid = Bool()
  val skip = Bool()
  val isRVC = Bool()
  val rfwen = Bool()
  val fpwen = Bool()
  val vecwen = Bool()
  val v0wen = Bool()
  val wpdest = UInt(log2Ceil(numPhyRegs).W)
  val wdest = UInt(8.W)
  val otherwpdest = Vec(8, UInt(8.W))
  val otherV0Wen = Vec(8, Bool())
  val pc = UInt(64.W)
  val instr = UInt(32.W)
  val robIdx = UInt(10.W)
  val lqIdx = UInt(7.W)
  val sqIdx = UInt(7.W)
  val isLoad = Bool()
  val isStore = Bool()
  val nFused = UInt(8.W)
  val special = UInt(8.W)
  val index = UInt(8.W)
}

class DiffArchEvent extends Bundle with CompatDifftestBundle {
  override val bridgeClassName = "difftest.DiffArchEvent"

  val valid = Bool()
  val interrupt = UInt(32.W)
  val exception = UInt(32.W)
  val exceptionPC = UInt(64.W)
  val exceptionInst = UInt(32.W)
  val hasNMI = Bool()
  val virtualInterruptIsHvictlInject = Bool()
  val irToHS = Bool()
  val irToVS = Bool()
}

class DiffTrapEvent extends Bundle with CompatDifftestBundle {
  override val bridgeClassName = "difftest.DiffTrapEvent"

  val hasTrap = Bool()
  val cycleCnt = UInt(64.W)
  val instrCnt = UInt(64.W)
  val hasWFI = Bool()
  val code = UInt(64.W)
  val pc = UInt(64.W)
}

class DiffArchIntRegState extends Bundle with CompatDifftestBundle {
  override val bridgeClassName = "difftest.DiffArchIntRegState"

  val value = Vec(32, UInt(64.W))
}

private object RuntimeDifftestBridge {
  private lazy val moduleObject = Try {
    val cls = Class.forName("difftest.DifftestModule$")
    cls.getField("MODULE$").get(null)
  }.toOption

  private lazy val applyMethod = moduleObject.flatMap { obj =>
    obj.getClass.getMethods.find { method =>
      method.getName == "apply" && method.getParameterCount == 3
    }.map(obj -> _)
  }

  def instantiate(gen: CompatDifftestBundle, delay: Int): Option[Data] = {
    val officialGen = instantiateBundle(gen)
    applyMethod.flatMap { case (obj, method) =>
      Try(method.invoke(obj, officialGen, Boolean.box(false), Int.box(delay)).asInstanceOf[Data]).toOption
    }
  }

  private def instantiateBundle(gen: CompatDifftestBundle): Option[AnyRef] = Try {
    val cls = Class.forName(gen.bridgeClassName)
    val ctor = cls.getConstructors.find(_.getParameterCount == gen.bridgeArgs.length).getOrElse {
      throw new NoSuchMethodException(s"No constructor for ${gen.bridgeClassName} with ${gen.bridgeArgs.length} args")
    }
    ctor.newInstance(gen.bridgeArgs: _*)
  }.toOption
}

object DifftestModule {
  def apply[T <: Bundle with CompatDifftestBundle](
    gen: => T,
    dontCare: Boolean = false,
    delay: Int = 0
  )(implicit p: Parameters): T = {
    val prototype = gen
    val compat = Wire(prototype)

    if (dontCare) {
      compat := 0.U.asTypeOf(prototype)
    }

    if (p(SSCoreParamsKey).enableDifftest) {
      RuntimeDifftestBridge.instantiate(prototype, delay).foreach { official =>
        connectData(official, compat)
      }
    }

    compat
  }

  private def connectData(sink: Data, source: Data): Unit = (sink, source) match {
    case (sink_record: Record, source_record: Record) =>
      sink_record.elements.foreach { case (name, sink_field) =>
        connectData(sink_field, source_record.elements(name))
      }
    case (sink_vec: Vec[_], source_vec: Vec[_]) =>
      require(sink_vec.length == source_vec.length, s"Vec length mismatch: ${sink_vec.length} vs ${source_vec.length}")
      sink_vec.zip(source_vec).foreach { case (sink_field, source_field) =>
        connectData(sink_field.asInstanceOf[Data], source_field.asInstanceOf[Data])
      }
    case (_: Element, _: Element) =>
      sink := source
    case _ =>
      throw new IllegalArgumentException(s"Unsupported data connection: ${sink.getClass.getName} <= ${source.getClass.getName}")
  }
}
