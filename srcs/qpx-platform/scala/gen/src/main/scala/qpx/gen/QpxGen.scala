// SPDX-License-Identifier: GPL-2.0-only
// Generator CLI (qpx gen): what the platform defines for every engine, the
// container's format and the slot types, as C headers and a Python module.

package qpx.gen

import qpx.awg.Slot
import qpx.qab.Format
import java.nio.file.{Files, Path, Paths}

object QpxGen {
  // The slot type ids a layout's per-channel table names.
  def slotsHeader : String = {
    val byId = Slot.types.toSeq.sortBy(_._2.id)
    new CHeader("QPX_SLOTS_H",
        "Generated from qpx.awg.Slot by qpx gen. Do not edit.")
      .enum("qpx_slot_type",
        byId.map { case (k, v) => s"QPX_SLOT_${k.toUpperCase}" -> v.id })
      .raw(("static const char *const qpx_slot_names[] = {" +:
        byId.map { case (k, v) => "\t[" + v.id + "] = \"" + k + "\"," } :+
        "};").mkString("\n"))
      .result
  }

  def qabFormatHeader : String =
    new CHeader("QPX_QAB_H",
        "Generated from qpx.qab.Format by qpx gen. Do not edit.")
      .raw("""/* Freestanding consumers define qab_word and qab_half (32- and
             | * 16-bit unsigned) before including this; everyone else gets
             | * the stdint names. */
             |#ifndef qab_word
             |#include <stdint.h>
             |#define qab_word uint32_t
             |#define qab_half uint16_t
             |#endif""")
      .defines(Seq(
        "QAB_MAGIC"       -> f"0x${Format.systemMagic}%08x",
        "QAB_UNIT_MAGIC"  -> f"0x${Format.unitMagic}%08x",
        "QAB_MACHINE_LEN" -> Format.machineLen.toString))
      .enum("qab_system_chunk",
        Format.systemChunks.map { case (n, v) => s"QAB_SYS_$n" -> v })
      .enum("qab_section",
        Format.unitChunks.map { case (n, v) => s"QAB_SEC_$n" -> v })
      .enum("qab_ut_key",
        Format.utKeys.map { case (n, v) => s"QAB_UT_$n" -> v })
      .raw("""/* A unit image opens with this, then chunks until its end. */
             |struct qab_unit_header {
             |	qab_word magic;
             |	char     machine[QAB_MACHINE_LEN];
             |	qab_word unit;
             |};
             |
             |/* A chunk: this header, `size` payload bytes, and padding to the
             | * next 4-byte boundary. Skip an unknown type by its size. */
             |struct qab_chunk {
             |	qab_word type;
             |	qab_word size;
             |};
             |
             |/* SYMTAB: a qab_word count, then this per entry, padded to 4 bytes. */
             |struct qab_sym {
             |	qab_word pc;
             |	qab_word len;
             |	char     name[];
             |};
             |
             |/* UNITTEST and META: a qab_word count, then tagged entries; only
             | * declared keys are present. */
             |struct qab_kv {
             |	qab_word key;
             |	qab_word value;
             |};""")
      .result

  def qabFormatPy : String =
    new PyModule("Generated from qpx.qab.Format by qpx gen. Do not edit.")
      .consts(Seq(
        "QAB_MAGIC"       -> f"0x${Format.systemMagic}%08x",
        "QAB_UNIT_MAGIC"  -> f"0x${Format.unitMagic}%08x",
        "QAB_MACHINE_LEN" -> Format.machineLen.toString))
      .registry("SYS_", "SYS_NAME", Format.systemChunks)
      .registry("SEC_", "SEC_NAME", Format.unitChunks)
      .registry("UT_", "UT_NAME", Format.utKeys)
      .result

  // Skips identical content, so unchanged files keep their mtime.
  def writeIfChanged(path : Path, text : String) : Unit = {
    val bytes = text.getBytes("UTF-8")
    if (!Files.exists(path) ||
        !java.util.Arrays.equals(Files.readAllBytes(path), bytes))
      Files.write(path, bytes)
  }

  def writeFiles(dir : String, files : Seq[(String, String)]) : Unit = {
    val d = Paths.get(dir)
    Files.createDirectories(d)
    for ((name, text) <- files) writeIfChanged(d.resolve(name), text)
  }

  private case class Cli(mode : String = "", out : Option[String] = None)

  private val cli = {
    val b = scopt.OParser.builder[Cli]
    import b._
    scopt.OParser.sequence(
      programName("qpx gen"),
      opt[String]('o', "out").valueName("<dir>")
        .action((v, c) => c.copy(out = Some(v)))
        .text("the directory the files go to"),
      cmd("cheaders")
        .action((_, c) => c.copy(mode = "cheaders"))
        .text("write qpx_qab.h and qpx_slots.h"),
      cmd("python")
        .action((_, c) => c.copy(mode = "python"))
        .text("write qpx_qab.py"),
      help('h', "help"),
      checkConfig {
        case c if c.mode.isEmpty => failure("a command is required")
        case c if c.out.isEmpty  => failure(s"${c.mode}: -o is required")
        case _                   => success
      }
    )
  }

  def main(args : Array[String]) : Unit =
    try run(args)
    catch {
      case e : java.io.IOException =>
        Console.err.println(s"qpx gen: ${e.getMessage}")
        sys.exit(1)
    }

  private def run(args : Array[String]) : Unit =
    scopt.OParser.parse(cli, args, Cli()) match {
      case Some(c) if c.mode == "cheaders" =>
        writeFiles(c.out.get, Seq("qpx_qab.h" -> qabFormatHeader,
                                  "qpx_slots.h" -> slotsHeader))
      case Some(c) if c.mode == "python"   =>
        writeFiles(c.out.get, Seq("qpx_qab.py" -> qabFormatPy))
      case _ => sys.exit(2)
    }
}
