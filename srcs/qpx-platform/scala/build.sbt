// What every engine shares, a build of its own that an engine depends on by
// ProjectRef. slot and hw are the AWG backend interface. SpinalHDL comes from
// the copy VexiiRiscv pins as a submodule.

val spinalVersion = "dev"
val spinalHdlPath = sys.env.getOrElse("SPINALHDL_PATH", "../../vexiiriscv/ext/SpinalHDL")
val qpxBuildDir   = sys.env.getOrElse("QPX_BUILD_DIR", "../../../build/qpx")

// The Scala version SpinalHDL builds itself with, read from its version.conf.
val spinalScalaVersion = {
  val conf = IO.read(new File(spinalHdlPath, "project/version.conf"))
  """compilers\s*=\s*\[\s*"([^"]+)"""".r.findFirstMatchIn(conf)
    .map(_.group(1))
    .getOrElse(sys.error(s"no compilers entry in $spinalHdlPath/project/version.conf"))
}

val scalaMajor = spinalScalaVersion.split("\\.").dropRight(1).mkString(".")

val noDocs = Seq(
  Compile / doc / sources           := Seq.empty,
  Compile / packageDoc / publishArtifact := false,
  Compile / packageSrc / publishArtifact := false,
)

val scalacWarnings = Seq("-deprecation", "-feature", "-unchecked", "-Xlint", "-Ywarn-unused")

// The slot declarations: pure Scala, without the RTL toolchain.
lazy val slot = (project in file("slot"))
  .settings(
    noDocs,
    name         := "qpx-awg-slot",
    version      := "0.1.0",
    scalaVersion := spinalScalaVersion,
    target       := file(qpxBuildDir) / "sbt-awg-slot",
    scalacOptions ++= scalacWarnings,
  )

// The .qab container: pure Scala.
lazy val qab = (project in file("qab"))
  .settings(
    noDocs,
    name         := "qpx-qab",
    version      := "0.1.0",
    scalaVersion := spinalScalaVersion,
    target       := file(qpxBuildDir) / "sbt-qab",
    scalacOptions ++= scalacWarnings,
  )

// The emitters of the generated headers and modules, and the platform's generator.
lazy val gen = (project in file("gen"))
  .dependsOn(slot, qab)
  .settings(
    noDocs,
    name         := "qpx-gen",
    version      := "0.1.0",
    scalaVersion := spinalScalaVersion,
    target       := file(qpxBuildDir) / "sbt-gen",
    scalacOptions ++= scalacWarnings,
    libraryDependencies += "com.github.scopt" %% "scopt" % "4.1.0",
  )

// What every machine's assembler shares: the source's blocks, the container's text.
lazy val asm = (project in file("asm"))
  .dependsOn(qab)
  .settings(
    noDocs,
    name         := "qpx-asm",
    version      := "0.1.0",
    scalaVersion := spinalScalaVersion,
    target       := file(qpxBuildDir) / "sbt-asm",
    scalacOptions ++= scalacWarnings,
    libraryDependencies += "com.github.scopt" %% "scopt" % "4.1.0",
  )

// The channel port and the generic simulation components.
lazy val hw = (project in file("hw"))
  .dependsOn(slot, spinalHdlIdslPlugin, spinalHdlCore, spinalHdlLib)
  .settings(
    noDocs,
    name         := "qpx-awg",
    version      := "0.1.0",
    scalaVersion := spinalScalaVersion,
    target       := file(qpxBuildDir) / "sbt-awg",
    scalacOptions ++= scalacWarnings,
    scalacOptions += "-language:reflectiveCalls",
    scalacOptions += s"-Xplugin:${new File(spinalHdlPath).getAbsolutePath}/idslplugin/target/scala-$scalaMajor/spinalhdl-idsl-plugin_$scalaMajor-$spinalVersion.jar",
    scalacOptions += "-Xplugin-require:idsl-plugin",
  )

lazy val root = (project in file("."))
  .aggregate(slot, qab, asm, gen, hw)
  .settings(
    noDocs,
    name         := "qpx-platform",
    scalaVersion := spinalScalaVersion,
    target       := file(qpxBuildDir) / "sbt-platform",
    scalacOptions ++= scalacWarnings,
  )

lazy val spinalHdlIdslPlugin = ProjectRef(file(spinalHdlPath), "idslplugin")
lazy val spinalHdlCore       = ProjectRef(file(spinalHdlPath), "core")
lazy val spinalHdlLib        = ProjectRef(file(spinalHdlPath), "lib")
