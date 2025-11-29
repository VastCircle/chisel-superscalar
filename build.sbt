// build.sbt - Chisel Superscalar Processor Project
// 参考 Chipyard 结构

val chisel6Version = "6.5.0"
val chiselTestVersion = "6.0.0"
val chisel3Version = "3.6.1"
val scalaVersionFromChisel = "2.13.12"

// Chisel 6 设置（推荐）
lazy val chisel6Settings = Seq(
  libraryDependencies ++= Seq("org.chipsalliance" %% "chisel" % chisel6Version),
  addCompilerPlugin("org.chipsalliance" % "chisel-plugin" % chisel6Version cross CrossVersion.full)
)

// Chisel 3 设置（兼容旧代码）
lazy val chisel3Settings = Seq(
  libraryDependencies ++= Seq("edu.berkeley.cs" %% "chisel3" % chisel3Version),
  addCompilerPlugin("edu.berkeley.cs" % "chisel3-plugin" % chisel3Version cross CrossVersion.full)
)

// 公共设置
lazy val commonSettings = Seq(
  organization := "edu.berkeley.cs",
  version := "0.1.0",
  scalaVersion := scalaVersionFromChisel,
  scalacOptions ++= Seq(
    "-language:reflectiveCalls",
    "-deprecation",
    "-feature",
    "-Xcheckinit",
    "-unchecked",
    "-Ymacro-annotations"
  ),
  resolvers ++= Seq(
    Resolver.sonatypeRepo("snapshots"),
    Resolver.sonatypeRepo("releases"),
    Resolver.mavenLocal
  ),
  libraryDependencies ++= Seq(
    "com.lihaoyi" %% "sourcecode" % "0.3.1",
    "org.scala-lang" % "scala-reflect" % scalaVersion.value
  )
)

lazy val testSettings = Seq(
  libraryDependencies ++= Seq(
    "org.scalatest" %% "scalatest" % "3.2.+" % "test",
    "edu.berkeley.cs" %% "chiseltest" % chiselTestVersion % "test"
  )
)

// Difftest 项目
lazy val difftest = (project in file("difftest"))
  .settings(
    name := "difftest",
    scalaVersion := "2.13.14",
    Compile / scalaSource := baseDirectory.value / "src" / "main" / "scala",
    libraryDependencies ++= Seq(
      "org.chipsalliance" %% "chisel" % "7.0.0"  // 使用稍旧但兼容的版本
    ),
    addCompilerPlugin("org.chipsalliance" % "chisel-plugin" % "7.0.0" cross CrossVersion.full),
    scalacOptions ++= Seq(
      "-language:reflectiveCalls",
      "-deprecation",
      "-feature",
      "-Xcheckinit",
      "-Ymacro-annotations"
    )
  )

// 根项目
lazy val superscalarRoot = (project in file("."))
  .settings(
    name := "chisel-superscalar"
  )
  .settings(commonSettings)
  .settings(chisel6Settings)  // 使用 Chisel 6
  .settings(testSettings)
  .aggregate(superscalar, difftest)

// 超标量处理器核心
lazy val superscalar = (project in file("src"))
  .dependsOn(difftest)  // 依赖 difftest
  .settings(
    name := "superscalar-core",
    Compile / scalaSource := baseDirectory.value / "main" / "scala",
    Test / scalaSource := baseDirectory.value / "test" / "scala"
  )
  .settings(commonSettings)
  .settings(chisel6Settings)
  .settings(testSettings)

// 如果需要集成 RocketChip，取消注释以下配置
// lazy val rocketChipDir = file("generators/rocket-chip")
// 
// lazy val rocketchip = (project in rocketChipDir / "src")
//   .settings(commonSettings)
//   .settings(chisel6Settings)
//   .settings(
//     Compile / scalaSource := baseDirectory.value / "main" / "scala"
//   )
// 
// lazy val superscalar_with_rocket = (project in file("src"))
//   .dependsOn(rocketchip)
//   .settings(commonSettings)
//   .settings(chisel6Settings)

