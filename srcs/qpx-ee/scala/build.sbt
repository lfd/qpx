// QPX accelerator: SpinalHDL sources and the Verilog generator. SpinalHDL
// comes from the copy VexiiRiscv pins as a submodule.

val spinalVersion = "dev"

// Overridden by the Makefile.
val spinalHdlPath = sys.env.getOrElse("SPINALHDL_PATH", "../../vexiiriscv/ext/SpinalHDL")

// Everything generated lands under build/, sbt's compile cache included.
val qpxBuildDir = sys.env.getOrElse("QPX_BUILD_DIR", "../../../build/qpx")

// The Scala version SpinalHDL builds itself with, read from its version.conf.
val spinalScalaVersion = {
  val conf = IO.read(new File(spinalHdlPath, "project/version.conf"))
  """compilers\s*=\s*\[\s*"([^"]+)"""".r.findFirstMatchIn(conf)
    .map(_.group(1))
    .getOrElse(sys.error(s"no compilers entry in $spinalHdlPath/project/version.conf"))
}

val scalaMajor = spinalScalaVersion.split("\\.").dropRight(1).mkString(".")

// Nothing here is published and nobody reads the scaladoc.
val noDocs = Seq(
  Compile / doc / sources           := Seq.empty,
  Compile / packageDoc / publishArtifact := false,
  Compile / packageSrc / publishArtifact := false,
)

val scalacWarnings = Seq("-deprecation", "-feature", "-unchecked", "-Xlint", "-Ywarn-unused")

// For the forked `sbt run` and the staged launchers alike.
val javaStack = "-Xss16M"

// The AWG backend interface, the .qab container, the emitters and the assembler's common part are builds of their own in srcs/qpx-platform/scala.
lazy val awgSlot = ProjectRef(file("../../qpx-platform/scala"), "slot")
lazy val awg     = ProjectRef(file("../../qpx-platform/scala"), "hw")
lazy val qab     = ProjectRef(file("../../qpx-platform/scala"), "qab")
lazy val gen     = ProjectRef(file("../../qpx-platform/scala"), "gen")
lazy val asm     = ProjectRef(file("../../qpx-platform/scala"), "asm")

// The encoding and the assembler: plain Scala, no SpinalHDL, no compiler plugin.
lazy val isa = (project in file("isa"))
  .dependsOn(awgSlot, qab, asm)
  .settings(
    noDocs,
    name         := "qpx-isa",
    version      := "0.1.0",
    scalaVersion := spinalScalaVersion,
    target       := file(qpxBuildDir) / "sbt-isa",
    scalacOptions ++= scalacWarnings,
    // The CLI parser and a TOML reader, both plain JVM jars.
    libraryDependencies += "com.github.scopt" %% "scopt" % "4.1.0",
    libraryDependencies += "org.tomlj" % "tomlj" % "1.1.1",
  )

lazy val root = (project in file("."))
  .enablePlugins(JavaAppPackaging)
  .dependsOn(isa, awg, gen, spinalHdlIdslPlugin, spinalHdlSim, spinalHdlCore, spinalHdlLib)
  .settings(
    noDocs,
    name         := "qpx",
    version      := "0.1.0",
    scalaVersion := spinalScalaVersion,
    target       := file(qpxBuildDir) / "sbt",

    scalacOptions ++= scalacWarnings,
    // SpinalHDL's DSL needs its compiler plugin, built by the idslplugin project.
    scalacOptions += s"-Xplugin:${new File(spinalHdlPath).getAbsolutePath}/idslplugin/target/scala-$scalaMajor/spinalhdl-idsl-plugin_$scalaMajor-$spinalVersion.jar",
    scalacOptions += "-Xplugin-require:idsl-plugin",
    scalacOptions += "-language:reflectiveCalls",

    javaOptions += javaStack,

    // The .qas demo programs are the sims' fixtures, bundled as classpath resources.
    Compile / unmanagedResourceDirectories +=
      baseDirectory.value / ".." / ".." / ".." / "configs" / "demo" / "demos",

    // stageTools writes the qpx-ee and qpx launchers over the classpath native-packager stages.
    Universal / stagingDirectory  := file(qpxBuildDir) / "stage",
    // Suppress the plugin's own scripts.
    Compile / discoveredMainClasses := Nil,
    stageTools := {
      val staged = (Universal / stage).value
      val launchers = Seq(
        "qpx-ee" -> Seq(
          "asm"  -> "qpx.Asm",
          "gen"  -> "qpx.QpxEeGen",
          "sim"  -> "qpx.sim.EngineSim",
          "test" -> "qpx.sim.QpxTest",
          "repl" -> "qpx.sim.IsaRepl"),
        "qpx" -> Seq(
          "asm"  -> "qpx.asm.QpxAsm",
          "gen"  -> "qpx.gen.QpxGen"))
      for ((tool, cmds) <- launchers) {
        val f     = staged / "bin" / tool
        val cases = cmds.map { case (cmd, main) => s"$cmd) main=$main ;;" }.mkString("\n")
        // The sim workspace defaults to build/qpx; an existing QPX_BUILD_DIR wins.
        IO.write(f,
          s"""#!/bin/sh
             |here=$$(cd "$$(dirname "$$0")" && pwd)
             |export QPX_BUILD_DIR="$${QPX_BUILD_DIR:-$$here/../..}"
             |case "$${1:-}" in
             |$cases
             |*) echo "usage: $tool {${cmds.map(_._1).mkString("|")}} ..." >&2; exit 2 ;;
             |esac
             |shift
             |exec java $javaStack -cp "$$here/../lib/*" $$main "$$@"
             |""".stripMargin)
        f.setExecutable(true)
        streams.value.log.info(s"launcher staged as $f")
      }
    },
  )

lazy val stageTools = taskKey[Unit]("stage + write the qpx-ee and qpx launchers")

lazy val spinalHdlIdslPlugin = ProjectRef(file(spinalHdlPath), "idslplugin")
lazy val spinalHdlSim        = ProjectRef(file(spinalHdlPath), "sim")
lazy val spinalHdlCore       = ProjectRef(file(spinalHdlPath), "core")
lazy val spinalHdlLib        = ProjectRef(file(spinalHdlPath), "lib")

fork := true

// The interactive stepper (qpx.sim.IsaRepl) reads stdin.
run / connectInput := true
