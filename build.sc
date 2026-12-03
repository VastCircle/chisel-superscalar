/***************************************************************************************
* Chisel Superscalar Processor - Mill Build Configuration
***************************************************************************************/

import mill._
import mill.scalalib._

// Scala 和 Chisel 版本
val scalaV = "2.13.14"
val chiselV = "6.7.0"

// Difftest 模块
object difftest extends ScalaModule {
  def scalaVersion = "2.13.14"
  def millSourcePath = os.pwd / "difftest"
  
  def scalacPluginIvyDeps = Agg(ivy"org.chipsalliance:::chisel-plugin:$chiselV")
  def scalacOptions = Seq("-Ymacro-annotations", "-language:reflectiveCalls")
  def ivyDeps = Agg(ivy"org.chipsalliance::chisel:$chiselV")
}

// RocketChip 依赖：Macros
object macros extends ScalaModule {
  def scalaVersion = scalaV
  def millSourcePath = os.pwd / "generators" / "rocket-chip" / "macros"
  
  def scalacPluginIvyDeps = Agg(ivy"org.chipsalliance:::chisel-plugin:$chiselV")
  def scalacOptions = Seq("-language:reflectiveCalls", "-Ymacro-annotations")
  def ivyDeps = Agg(
    ivy"org.chipsalliance::chisel:$chiselV",
    ivy"org.scala-lang:scala-reflect:$scalaV"
  )
}

// RocketChip 依赖：CDE (Configuration)
object cde extends ScalaModule {
  def scalaVersion = scalaV
  def millSourcePath = os.pwd / "generators" / "rocket-chip" / "dependencies" / "cde" / "cde"
  
  def scalacOptions = Seq("-language:reflectiveCalls")
  def ivyDeps = Agg(
    ivy"org.scala-lang:scala-reflect:$scalaV"
  )
  
  def artifactName = "cde"
}

// RocketChip 依赖：Hardfloat  
object hardfloat extends ScalaModule {
  def scalaVersion = scalaV
  def millSourcePath = os.pwd / "generators" / "rocket-chip" / "dependencies" / "hardfloat" / "hardfloat"
  
  def scalacPluginIvyDeps = Agg(ivy"org.chipsalliance:::chisel-plugin:$chiselV")
  def scalacOptions = Seq("-language:reflectiveCalls", "-Ymacro-annotations")
  def ivyDeps = Agg(
    ivy"org.chipsalliance::chisel:$chiselV"
  )
  
  def artifactName = "hardfloat"
}

// RocketChip 依赖：Diplomacy
object diplomacy extends ScalaModule {
  def scalaVersion = scalaV
  def millSourcePath = os.pwd / "generators" / "rocket-chip" / "dependencies" / "diplomacy" / "diplomacy"
  
  def moduleDeps = Seq(cde)
  
  def scalacPluginIvyDeps = Agg(ivy"org.chipsalliance:::chisel-plugin:$chiselV")
  def scalacOptions = Seq("-language:reflectiveCalls", "-Ymacro-annotations")
  def ivyDeps = Agg(
    ivy"org.chipsalliance::chisel:$chiselV",
    ivy"org.scala-lang:scala-reflect:$scalaV"
  )
  
  def artifactName = "diplomacy"
}

// RocketChip 主模块
object rocketchip extends ScalaModule {
  def scalaVersion = scalaV
  def millSourcePath = os.pwd / "generators" / "rocket-chip"
  
  def moduleDeps = Seq(macros, cde, hardfloat, diplomacy)
  
  def scalacPluginIvyDeps = Agg(ivy"org.chipsalliance:::chisel-plugin:$chiselV")
  def scalacOptions = Seq(
    "-language:reflectiveCalls",
    "-deprecation",
    "-feature",
    "-Xcheckinit",
    "-Ymacro-annotations"
  )
  
  def ivyDeps = Agg(
    ivy"org.chipsalliance::chisel:$chiselV",
    ivy"org.json4s::json4s-jackson:4.0.5",
    ivy"com.lihaoyi::mainargs:0.5.0"
  )
  
  def sources = T.sources {
    Seq(PathRef(millSourcePath / "src" / "main" / "scala"))
  }
  
  def resources = T.sources {
    Seq(PathRef(millSourcePath / "src" / "main" / "resources"))
  }
}

object utility extends ScalaModule {
  def scalaVersion = scalaV
  def millSourcePath = os.pwd / "Utility"
  def moduleDeps = Seq(rocketchip)
  def scalacPluginIvyDeps = Agg(ivy"org.chipsalliance:::chisel-plugin:$chiselV")
  def scalacOptions = Seq("-Ymacro-annotations", "-language:reflectiveCalls")
  override def ivyDeps = super.ivyDeps() ++ Agg(
    ivy"org.chipsalliance::chisel:$chiselV",
    ivy"com.lihaoyi::sourcecode:0.4.2"
  )
  def sources = T.sources { Seq(PathRef(millSourcePath / "src" / "main" / "scala")) }

  object test extends ScalaTests with TestModule.ScalaTest { override def ivyDeps = Agg(ivy"org.scalatest::scalatest:3.2.7") }

}

object rocketchipblocks extends ScalaModule {
  def scalaVersion = scalaV
  def millSourcePath = os.pwd / "generators" / "chipyard" / "generators" / "rocket-chip-blocks"

  def moduleDeps = Seq(rocketchip)

  def scalacPluginIvyDeps = Agg(ivy"org.chipsalliance:::chisel-plugin:$chiselV")
  def scalacOptions = Seq(
    "-language:reflectiveCalls",
    "-deprecation",
    "-feature",
    "-Xcheckinit",
    "-Ymacro-annotations"
  )

  def ivyDeps = Agg(
    ivy"org.chipsalliance::chisel:$chiselV"
  )

  def sources = T.sources {
    Seq(PathRef(millSourcePath / "src" / "main" / "scala"))
  }

  def resources = T.sources {
    Seq(PathRef(millSourcePath / "src" / "main" / "resources"))
  }
}


// 超标量处理器核心（依赖 difftest 和 rocketchip）
object superscalar extends ScalaModule {
  def scalaVersion = scalaV
  def millSourcePath = os.pwd / "src"
  
  // 像 difftest 一样，直接在 moduleDeps 中添加依赖
  def moduleDeps = Seq(difftest, rocketchip, rocketchipblocks, utility)
  
  def scalacPluginIvyDeps = Agg(ivy"org.chipsalliance:::chisel-plugin:$chiselV")
  def scalacOptions = Seq(
    "-language:reflectiveCalls",
    "-deprecation",
    "-feature",
    "-Xcheckinit",
    "-Ymacro-annotations"
  )
  
  def ivyDeps = Agg(
    ivy"org.chipsalliance::chisel:$chiselV"
  )
  
  def sources = T.sources {
    Seq(PathRef(millSourcePath / "main" / "scala"))
  }
  
  object test extends ScalaTests with TestModule.ScalaTest {
    def ivyDeps = Agg(ivy"edu.berkeley.cs::chiseltest:6.0.0")
    def sources = T.sources {
      Seq(PathRef(superscalar.millSourcePath / "test" / "scala"))
    }
  }

  object performanceTest extends ScalaTests with TestModule.ScalaTest {
    def ivyDeps = Agg(ivy"edu.berkeley.cs::chiseltest:6.0.0")
    def sources = T.sources {
      Seq(PathRef(superscalar.millSourcePath / "test" / "scala" / "superscalar" / "perf"))
    }
  }

  object bpuTest extends ScalaTests with TestModule.ScalaTest {
    def ivyDeps = Agg(ivy"edu.berkeley.cs::chiseltest:6.0.0")
    def sources = T.sources {
      Seq(PathRef(superscalar.millSourcePath / "test" / "scala" / "superscalar" / "frontend" / "BPU"))
    }
  }

  object icacheTest extends ScalaTests with TestModule.ScalaTest {
    def ivyDeps = Agg(ivy"edu.berkeley.cs::chiseltest:6.0.0")
    def sources = T.sources {
      Seq(PathRef(superscalar.millSourcePath / "test" / "scala" / "superscalar" / "frontend" / "icache"))
    }
  }

  object ftqTest extends ScalaTests with TestModule.ScalaTest {
    def ivyDeps = Agg(ivy"edu.berkeley.cs::chiseltest:6.0.0")
    def sources = T.sources {
      Seq("FTQRetirementTest.scala", "FtqCommitTrackerTest.scala")
        .map(name => PathRef(superscalar.millSourcePath / "test" / "scala" / "superscalar" / "frontend" / name))
    }
  }

  object frontendTest extends ScalaTests with TestModule.ScalaTest {
    def ivyDeps = Agg(ivy"edu.berkeley.cs::chiseltest:6.0.0")
    def sources = T.sources {
      val frontendTests = superscalar.millSourcePath / "test" / "scala" / "superscalar" / "frontend"
      Seq("IBufferTest.scala", "IFUTest.scala", "FTQRetirementTest.scala", "FrontendBpuTimingTest.scala",
        "JalPredictionCheckerTest.scala", "IFUJalCorrectionTest.scala", "FTQJalRecoveryTest.scala", "FtqCommitTrackerTest.scala")
        .map(name => PathRef(frontendTests / name))
    }
  }

  // Keep current LSU regression tests independent of legacy backend tests
  // which still refer to removed interfaces.
  object lsuTest extends ScalaTests with TestModule.ScalaTest {
    def ivyDeps = Agg(ivy"edu.berkeley.cs::chiseltest:6.0.0")
    def sources = T.sources {
      Seq(PathRef(superscalar.millSourcePath / "test" / "scala" / "superscalar" / "lsu"))
    }
  }

  object dcacheTest extends ScalaTests with TestModule.ScalaTest {
    def ivyDeps = Agg(ivy"edu.berkeley.cs::chiseltest:6.0.0")
    def sources = T.sources {
      Seq(PathRef(superscalar.millSourcePath / "test" / "scala" / "superscalar" / "lsu" / "dcache"))
    }
  }

  object storeQueueTest extends ScalaTests with TestModule.ScalaTest {
    def ivyDeps = Agg(ivy"edu.berkeley.cs::chiseltest:6.0.0")
    def sources = T.sources {
      Seq(PathRef(superscalar.millSourcePath / "test" / "scala" / "superscalar" / "lsu" / "StoreQueueForwardTest.scala"))
    }
  }

  object loadWaitTest extends ScalaTests with TestModule.ScalaTest {
    def ivyDeps = Agg(ivy"edu.berkeley.cs::chiseltest:6.0.0")
    def sources = T.sources {
      Seq(PathRef(superscalar.millSourcePath / "test" / "scala" / "superscalar" / "lsu" / "LoadStoreWaitTest.scala"))
    }
  }

  object lsuBoundaryTest extends ScalaTests with TestModule.ScalaTest {
    def ivyDeps = Agg(ivy"edu.berkeley.cs::chiseltest:6.0.0")
    def sources = T.sources {
      val tests = superscalar.millSourcePath / "test" / "scala" / "superscalar" / "lsu"
      Seq("StoreQueueForwardTest.scala", "LoadQueueRAWTest.scala",
        "LoadConflictReplayTest.scala", "LoadStoreWaitTest.scala",
        "LSUBoundaryIntegrationTest.scala", "StoreQueueLifecycleTest.scala")
        .map(name => PathRef(tests / name))
    }
  }

  object lsuSystemTest extends ScalaTests with TestModule.ScalaTest {
    def ivyDeps = Agg(ivy"edu.berkeley.cs::chiseltest:6.0.0")
    def sources = T.sources {
      Seq(PathRef(superscalar.millSourcePath / "test" / "scala" / "superscalar" / "lsu" / "LSUSystemIntegrationTest.scala"))
    }
  }

  object mmuBoundaryTest extends ScalaTests with TestModule.ScalaTest {
    def ivyDeps = Agg(ivy"edu.berkeley.cs::chiseltest:6.0.0")
    def sources = T.sources {
      val tests = superscalar.millSourcePath / "test" / "scala" / "superscalar" / "mmu"
      Seq("PmaPmpCheckerTest.scala", "TLBPmpPipelineTest.scala", "SimpleMMUTest.scala")
        .map(name => PathRef(tests / name))
    }
  }

  object bruTest extends ScalaTests with TestModule.ScalaTest {
    def ivyDeps = Agg(ivy"edu.berkeley.cs::chiseltest:6.0.0")
    def sources = T.sources {
      val backendTests = superscalar.millSourcePath / "test" / "scala" / "superscalar" / "backend"
      Seq(
        PathRef(backendTests / "exu" / "BruWritebackStageTest.scala"),
        PathRef(backendTests / "exu" / "BruUnitResultTest.scala")
      )
    }
  }

  object mguTest extends ScalaTests with TestModule.ScalaTest {
    def ivyDeps = Agg(ivy"edu.berkeley.cs::chiseltest:6.0.0")
    def sources = T.sources {
      Seq(PathRef(superscalar.millSourcePath / "test" / "scala" / "superscalar" / "backend" / "exu" / "MguUnitTest.scala"))
    }
  }

  object writebackTest extends ScalaTests with TestModule.ScalaTest {
    def ivyDeps = Agg(ivy"edu.berkeley.cs::chiseltest:6.0.0")
    def sources = T.sources {
      Seq(PathRef(superscalar.millSourcePath / "test" / "scala" / "superscalar" / "backend" / "datapath" / "DataPathWritebackTest.scala"))
    }
  }

  object iqTest extends ScalaTests with TestModule.ScalaTest {
    def ivyDeps = Agg(ivy"edu.berkeley.cs::chiseltest:6.0.0")
    def sources = T.sources {
      Seq(PathRef(superscalar.millSourcePath / "test" / "scala" / "superscalar" / "backend" / "issue"))
    }
  }

  object memReadTest extends ScalaTests with TestModule.ScalaTest {
    def ivyDeps = Agg(ivy"edu.berkeley.cs::chiseltest:6.0.0")
    def sources = T.sources {
      Seq(PathRef(superscalar.millSourcePath / "test" / "scala" / "superscalar" / "backend" / "datapath" / "MemRegisterReadStageTest.scala"))
    }
  }

}

object superscalarGenerator extends ScalaModule {
  def scalaVersion = scalaV
  def millSourcePath = os.pwd / "generators" / "superscalar"

  def moduleDeps = Seq(superscalar)

  def scalacPluginIvyDeps = Agg(ivy"org.chipsalliance:::chisel-plugin:$chiselV")
  def scalacOptions = Seq(
    "-language:reflectiveCalls",
    "-deprecation",
    "-feature",
    "-Xcheckinit",
    "-Ymacro-annotations"
  )

  def ivyDeps = Agg(
    ivy"org.chipsalliance::chisel:$chiselV"
  )

  def sources = T.sources {
    Seq(PathRef(millSourcePath / "src" / "main" / "scala"))
  }
}

// 便捷命令
def compileAll() = T.command {
  println("编译 RocketChip 依赖...")
  macros.compile()
  cde.compile()
  hardfloat.compile()
  diplomacy.compile()
  println("编译 rocketchip...")
  rocketchip.compile()
  println("编译 rocket-chip-blocks...")
  rocketchipblocks.compile()
  println("编译 difftest...")
  difftest.compile()
  println("编译 superscalar...")
  superscalar.compile()
  println("编译 superscalar generator...")
  superscalarGenerator.compile()
  println("✓ 全部编译完成！现在可以在 superscalar 中使用 RocketChip 的类了")
}

def cleanAll() = T.command {
  println("清理构建...")
  os.remove.all(os.pwd / "out")
  if (os.exists(os.pwd / "generated")) {
    os.remove.all(os.pwd / "generated")
  }
  println("✓ 清理完成")
}
