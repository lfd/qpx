// SPDX-License-Identifier: GPL-2.0-only
// Shared simulation plumbing: where the suites find their machine, and the
// --trace, --wave and --wave-name flags of the sim binaries. The machine is
// the demo bundle, whose slot map the fixtures are written against.

package qpx.sim

import java.nio.file.{Files, Path, Paths}
import spinal.core.sim._
import qpx.{Conf, Machine, UnitConfig}

object SimUtil {
  // The default build.sbt carries, so a bare `sbt runMain` lands where the staged launchers do.
  val buildDir = sys.env.getOrElse("QPX_BUILD_DIR", "../../build/qpx")

  var traceOn  = false
  var waveOn   = false
  var waveName : Option[String] = None

  // The bundle beside the build dir; normalised first, since the launcher's path holds "..".
  val bundle : Path =
    Paths.get(buildDir).toAbsolutePath.normalize.getParent.getParent
      .resolve("configs").resolve("demo")

  private def path(name : String) = bundle.resolve(name).toString

  // The unit the suites elaborate: the board at position 0.
  lazy val unit : UnitConfig = UnitConfig.at(Conf.read(path("system.toml")), 0)

  // The system it sits in: the wiring the .qgs fixtures lower against, D_pub and D_ro.
  lazy val machine : Machine = Machine.read(path("system.toml"))

  private case class Cli(trace : Boolean = false, wave : Boolean = false,
                         waveName : Option[String] = None)

  def parse(args : Array[String], prog : String = "qpx-ee sim") : Unit = {
    val b = scopt.OParser.builder[Cli]
    import b._
    val cli = scopt.OParser.sequence(
      programName(prog),
      opt[Unit]("trace").action((_, c) => c.copy(trace = true))
        .text("print the architectural trace"),
      opt[Unit]("wave").action((_, c) => c.copy(wave = true))
        .text("dump an FST for gtkwave"),
      opt[String]("wave-name").valueName("<name>")
        .action((v, c) => c.copy(wave = true, waveName = Some(v)))
        .text("label the dump's workspace (implies --wave)"),
      help('h', "help"),
      note(s"\nThe machine is the demo bundle, read from\n$bundle")
    )
    scopt.OParser.parse(cli, args, Cli()) match {
      case Some(c) =>
        traceOn  = c.trace
        waveOn   = c.wave
        waveName = c.waveName
      case None => sys.exit(2)
    }
    if (!Files.isRegularFile(bundle.resolve("system.toml"))) {
      println(s"$prog: no machine at $bundle; set QPX_BUILD_DIR or run from srcs/qpx-ee")
      sys.exit(2)
    }
    try unit
    catch { case e : qpx.ConfigError => println(s"$prog: ${e.getMessage}"); sys.exit(2) }
  }

  def cfg : SpinalSimConfig = {
    var c = SimConfig.workspacePath(buildDir + "/simWorkspace")
      .addSimulatorFlag("-Wno-UNOPTPUBLIC")
    if (waveOn) c = c.withFstWave
    waveName.foreach(n => c = c.workspaceName(n))
    c
  }

  def trace(line : => String) : Unit = if (traceOn) println(line)
}
