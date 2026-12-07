// SPDX-License-Identifier: GPL-2.0-only
// Assembler CLI (qpx asm): a container of any machine as source text, its
// code as words and its machine's chunks as hexdumps.

package qpx.asm

import java.nio.file.{Files, Paths}

import qpx.qab.Container

object QpxAsm {
  private case class Cli(mode : String = "", in : String = "",
                         numbered : Boolean = false)

  private val cli = {
    val b = scopt.OParser.builder[Cli]
    import b._
    scopt.OParser.sequence(
      programName("qpx asm"),
      cmd("disasm")
        .action((_, c) => c.copy(mode = "disasm"))
        .text("print a .qab as source text, its code as words")
        .children(
          arg[String]("<in.qab>").action((v, c) => c.copy(in = v)),
          opt[Unit]('n', "numbered").action((_, c) => c.copy(numbered = true))
            .text("append each word's pc as a comment")),
      help('h', "help"),
      checkConfig(c => if (c.mode.isEmpty) failure("a command is required")
                       else success)
    )
  }

  def main(args : Array[String]) : Unit =
    try run(args)
    catch {
      case e : java.nio.file.NoSuchFileException =>
        Console.err.println(s"qpx asm: ${e.getFile}: no such file")
        sys.exit(1)
      case e @ (_ : java.io.IOException | _ : IllegalArgumentException) =>
        Console.err.println(
          s"qpx asm: ${e.getMessage.stripPrefix("requirement failed: ")}")
        sys.exit(1)
    }

  private def run(args : Array[String]) : Unit =
    scopt.OParser.parse(cli, args, Cli()) match {
      case Some(c) =>
        val image = Container.read(Files.readAllBytes(Paths.get(c.in)))
        print(Disasm.text(image, new RawMachine(_), c.numbered))
      case None => sys.exit(2)
    }
}
