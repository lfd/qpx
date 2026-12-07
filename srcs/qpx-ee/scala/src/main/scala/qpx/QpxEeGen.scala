// SPDX-License-Identifier: GPL-2.0-only
// Generator CLI (qpx-ee gen): what a build derives from a system: the Verilog,
// the C headers, the Python registries and the device-tree fragment.

package qpx

import spinal.core._
import qpx.awg.Slot
import qpx.gen.{CHeader, PyModule}
import qpx.qab.Format
import java.nio.file.{Files, Paths}

object QpxEeGen {
  // The overlay filling the board's qpx0 node; the __QPX_* placeholders are LiteX's address map.
  def deviceTree(system : Conf) : String =
    s"""/* Generated from ${system.str("name")} by qpx-ee gen. Do not edit. */
       |
       |&qpx0 {
       |    reg = <__QPX_BASE__ __QPX_SIZE__>;
       |    reg-names = "mmio";
       |    interrupts = <__QPX_IRQ__ 2>;
       |    qpx,prog-words = <${system.sub("unit").int("prog_words")}>;
       |};
       |""".stripMargin

  def regsHeader : String =
    new CHeader("QPX_EE_REGS_H",
        "Generated from qpx.Qpx by qpx-ee gen. Do not edit.")
      .defines(Seq("QPX_MAGIC" -> f"0x${Qpx.MAGIC}%08x",
                   "QPX_UNIT_MASK_SIZE" -> f"0x${Qpx.UNIT_MASK_SIZE}%x",
                   "QPX_UNIT_MASK_BITS" -> "(QPX_UNIT_MASK_SIZE * 8)"))
      .defines(Qpx.registers.map { case (n, off) => s"QPX_REG_$n" -> f"0x$off%02x" })
      .defines(Qpx.ctrlBits.map { case (n, b) => s"QPX_CTRL_$n" -> s"(1u << $b)" })
      .defines(Seq("QPX_SNAPSHOT_READY" -> s"(1u << ${Qpx.SNAPSHOT_READY})"))
      .defines(Qpx.irqBits.map  { case (n, b) => s"QPX_IRQ_$n" -> s"(1u << $b)" })
      .defines(Seq("QPX_IRQ_ALL" -> s"((1u << ${Qpx.IRQ_SOURCES}) - 1)"))
      .defines(Qpx.statFields.map { case (n, (lsb, w)) =>
        s"QPX_STAT_$n" -> f"0x${((1L << w) - 1) << lsb}%08xu" })
      .enum("qpx_status", Qpx.statuses.map { case (n, v) => s"QPX_ST_$n" -> v })
      .enum("qpx_fault",  Qpx.faults.map   { case (n, v) => s"QPX_FAULT_$n" -> v })
      .result

  // The slot type ids qpx_ee_layout.h's per-channel table names.
  def slotsHeader : String = {
    val byId = Slot.types.toSeq.sortBy(_._2.id)
    new CHeader("QPX_SLOTS_H",
        "Generated from qpx.awg.Slot by qpx-ee gen. Do not edit.")
      .enum("qpx_slot_type",
        byId.map { case (k, v) => s"QPX_SLOT_${k.toUpperCase}" -> v.id })
      .raw(("static const char *const qpx_slot_names[] = {" +:
        byId.map { case (k, v) => "\t[" + v.id + "] = \"" + k + "\"," } :+
        "};").mkString("\n"))
      .result
  }

  def qabFormatHeader : String =
    new CHeader("QPX_QAB_H",
        "Generated from qpx.qab.Format by qpx-ee gen. Do not edit.")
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

  def qabHeader : String =
    new CHeader("QPX_EE_QAB_H",
        "Generated from qpx.Qab by qpx-ee gen. Do not edit.")
      .raw("#include \"qpx_qab.h\"")
      .defines(Seq("QAB_MACHINE" -> s""""${Qab.machine}""""))
      .enum("qab_ee_section",
        Qab.chunks.map { case (n, v) => s"QAB_SEC_$n" -> v })
      .enum("qab_meta_key",
        Qab.metaKeys.map { case (n, v) => s"QAB_META_$n" -> v })
      .enum("qab_profile_type",
        Qab.profileTypes.map { case (n, v) => s"QAB_PT_${n.toUpperCase}" -> v })
      .raw("""/* PROFILES: a qab_word total_size, then per channel this header and
             | * `size` payload bytes - the records, dense and indexed by profile,
             | * in the device layout below. type (qab_profile_type) selects the
             | * record; its count is size / the record's sizeof. The records are
             | * 8-byte aligned by their own layout, but the chunk stream is only
             | * 4-aligned, so copy a block out before casting - which is what a
             | * loader does on its way to the channel's profile memory. */
             |struct qab_profiles {
             |	qab_word ch;
             |	qab_word type;
             |	qab_word size;
             |};
             |
             |/* Angles are 16-bit fractions of a turn, the unit the phase
             | * frame counts in, so a frame adds to a phase without a
             | * conversion. `turn`, and `swap`/`cphase` as fSim's two, say
             | * what the pulse does: they are for a model, and a loader may
             | * leave them behind. */
             |struct qab_xy_profile {
             |	qab_word wave_id;
             |	qab_half phase;
             |	qab_half turn;
             |	double   amplitude;
             |	double   frequency;
             |};
             |
             |struct qab_flux_profile {
             |	qab_word wave_id;
             |	qab_half swap;
             |	qab_half cphase;
             |	double   amplitude;
             |	double   duration;
             |};
             |
             |struct qab_ro_o_profile {
             |	double frequency;
             |	double gain;
             |};
             |
             |/* PROFILE_NOTES: a qab_word count, then this per entry, padded to 4
             | * bytes. A reader rejoins a note to its profile by (ch, prof). */
             |struct qab_profile_note {
             |	qab_word ch;
             |	qab_word prof;
             |	qab_word len;
             |	char     note[];
             |};""")
      .raw(s"""/* WAVEFORMS: a qab_word count, then dense records binding each
             | * wave_id to its calibration name, NUL-padded. Fields may append,
             | * so the record size is (chunk size - 4) / count, not sizeof. */
             |struct qab_waveform {
             |	qab_word id;
             |	char     name[${Qab.waveNameLen}];
             |};""")
      .result

  // Sorts "a10" after "a2": digit runs compare by value, zero-padded to nine places.
  private def natural(s : String) : String =
    """\d+""".r.replaceAllIn(s, m => {
      val digits = m.matched.dropWhile(_ == '0')
      "0" * (9 - digits.length) + digits
    })

  // The system's qubits and the channels carrying their roles; a qubit's index is its sorted rank.
  def layoutHeader(systemPath : String) : String = {
    import scala.collection.mutable

    val system   = Conf.read(systemPath)
    val path   = Machine.pinned(system, "layout")
    val layout = Machine.layoutOf(system)
    val variants = UnitConfig.variants(system)
    if (variants.isEmpty)
      system.fail("declares no variants of unit")
    val byVariant = variants.map(k => k -> UnitConfig.parse(system, k)).toMap
    val byUnit = (0 until layout.units).map(u => UnitConfig.at(system, u).name)
    val names  = layout.qubits.keys.toSeq.sortBy(natural)
    val index  = names.zipWithIndex.toMap

    // A role in the layout must sit on the slot type the unit config wires there.
    val needs = Map("xy" -> "sim_xy", "z" -> "sim_flux",
                    "ro_o" -> "sim_ro_out", "ro_i" -> "sim_ro_in")
    def fits(ref : ChanRef, what : String, slotType : String) : Unit = {
      if (ref.unit >= byUnit.length)
        Conf.fail(path, s"$what: '$ref', but the system holds " +
          s"${byUnit.length} unit(s)")
      val slots = byVariant(byUnit(ref.unit)).slots
      if (ref.ch >= slots.length)
        Conf.fail(path, s"$what: '$ref', but a ${byUnit(ref.unit)} unit has " +
          s"${slots.length} channel(s)")
      if (slots(ref.ch).typeName != slotType)
        Conf.fail(path, s"$what: '$ref' is a ${slots(ref.ch).typeName} slot, " +
          s"and this role needs $slotType")
    }

    val whole = mutable.Map.empty[(Int, Int), String]
    val toned = mutable.Map.empty[(Int, Int, Int), String]
    def taken(what : String, by : String, ref : ChanRef) : Nothing =
      Conf.fail(path, s"$what and $by both claim $ref")

    def chan(ref : ChanRef, what : String) : Seq[Int] = {
      if (ref.tone.nonEmpty)
        Conf.fail(path, s"$what: '$ref' names a tone, not a whole channel")
      whole.get((ref.unit, ref.ch)).foreach(taken(what, _, ref))
      toned.collectFirst {
        case ((u, c, _), by) if u == ref.unit && c == ref.ch => by
      }.foreach(taken(what, _, ref))
      whole((ref.unit, ref.ch)) = what
      Seq(ref.unit, ref.ch)
    }

    def tone(ref : ChanRef, what : String) : Seq[Int] = {
      val t = ref.tone.getOrElse(
        Conf.fail(path, s"$what: '$ref' needs a tone ('u0.ch6/1')"))
      toned.get((ref.unit, ref.ch, t)).foreach(taken(what, _, ref))
      whole.get((ref.unit, ref.ch)).foreach(taken(what, _, ref))
      toned((ref.unit, ref.ch, t)) = what
      Seq(ref.unit, ref.ch, t)
    }

    def rows(role : String, of : (ChanRef, String) => Seq[Int]) =
      names.flatMap { q =>
        layout.qubits(q).refs.get(role).map { r =>
          fits(r, s"$q.$role", needs(role))
          (of(r, s"$q.$role") :+ index(q), q)
        }
      }

    // Claimed in emission order, so a collision names the earlier row.
    val xy = rows("xy", chan)
    val z  = rows("z", chan)
    val cz = layout.coupling.toSeq
      .sortBy { case ((a, b), _) => (natural(a), natural(b)) }
      .map { case ((a, b), r) =>
        fits(r, s"coupling.$a,$b", "sim_flux")
        (chan(r, s"coupling.$a,$b") ++ Seq(index(a), index(b)), s"$a,$b") }
    val roO = rows("ro_o", tone)
    val roI = rows("ro_i", tone)

    // Rows are spelled, not numbered; the header undefines the spellings at its end.
    val qdef = names.map(q => q -> ("Q_" + q.toUpperCase.replaceAll("\\W", "_")))
    qdef.groupBy(_._2).find(_._2.length > 1).foreach { case (d, qs) =>
      Conf.fail(path, s"qubits ${qs.map(_._1).mkString(", ")} both spell $d")
    }
    val spell = qdef.toMap
    val vspell = variants.map(k =>
      k -> ("K_" + k.toUpperCase.replaceAll("\\W", "_"))).toMap
    // Every channel of every board: the slot tables index all of them.
    val chans = byVariant.values.map(_.slots.length).max
    val tones = (roO ++ roI).map(_._1(2)).foldLeft(-1)(_ max _) + 1

    def table(ty : String, name : String, mac : String,
              body : Seq[(Seq[Int], String)]) : String = {
      val args = body.map(r => Seq("U" + r._1(0), "CH" + r._1(1)) ++
        (if (ty.endsWith("tone")) Seq("T" + r._1(2), spell(r._2))
         else r._1.drop(2).map(q => spell(names(q)))))
      // Right-aligned, the last column unpadded.
      val w = if (args.isEmpty) Seq()
              else args.transpose.map(_.map(_.length).max).dropRight(1) :+ 0
      (s"static const struct $ty $name[] = {" +:
        args.map(a =>
          "\t" + mac + "(" + a.zip(w).map { case (v, n) =>
            " " * (n - v.length) + v }.mkString(", ") + "),")
        :+ "};").mkString("\n")
    }

    new CHeader("QPX_EE_LAYOUT_H",
        s"Generated from $path by qpx-ee gen. Do not edit.")
      .raw("/* The slot ids below name components from this registry. */\n" +
        "#include \"qpx_slots.h\"")
      .defines(Seq(
        "QPX_LAYOUT_NAME"   -> ("\"" + system.str("name") + "\""),
        "QPX_LAYOUT_UNITS"  -> layout.units.toString,
        "QPX_LAYOUT_QUBITS" -> names.length.toString))
      .defines(names.map(q => spell(q) -> index(q).toString))
      .defines(variants.zipWithIndex.map { case (k, i) => vspell(k) -> i.toString })
      .defines((0 until layout.units).map(u => s"U$u" -> u.toString))
      .defines((0 until chans).map(c => s"CH$c" -> c.toString))
      .defines((0 until tones).map(t => s"T$t" -> t.toString))
      // Parameters in caps: a parameter named q would turn '.q =' into '.Q_A0 ='.
      .defines(Seq(
        "DRIVE(U, C, Q)"       -> "{ .unit = U, .ch = C, .q = Q }",
        "BIAS(U, C, Q)"        -> "{ .unit = U, .ch = C, .q = Q }",
        "COUPLER(U, C, Q, Q2)" -> "{ .unit = U, .ch = C, .q = Q, .q2 = Q2 }",
        "PROBE(U, C, T, Q)"    -> "{ .unit = U, .ch = C, .tone = T, .q = Q }",
        "CAPTURE(U, C, T, Q)"  -> "{ .unit = U, .ch = C, .tone = T, .q = Q }"))
      .raw("""/* One qubit's own channel: its drive, its flux bias. */
             |struct qpx_layout_drive {
             |	int unit;
             |	int ch;
             |	int q;
             |};""")
      .raw("""/* The coupler carrying two-qubit gates between q and q2. */
             |struct qpx_layout_coupler {
             |	int unit;
             |	int ch;
             |	int q;
             |	int q2;
             |};""")
      .raw("""/* A tone on a readout channel, and the qubit it carries. The
             | * capture side is what a measurement is read through; the comb
             | * side is here so every channel of the machine is accounted
             | * for, not because the model plays it. */
             |struct qpx_layout_tone {
             |	int unit;
             |	int ch;
             |	int tone;
             |	int q;
             |};""")
      .raw("""/* A variant of board: its channel count, and what each one drives. */
             |struct qpx_layout_variant {
             |	const char *name;
             |	int channels;
             |	const int *slot;
             |};""")
      .raw(variants.map { k =>
        val ss = byVariant(k).slots
        val w  = (ss.length - 1).toString.length
        (s"static const int qpx_slot_$k[] = {" +:
          ss.zipWithIndex.map { case (s, c) =>
            "\t[CH" + c + "]" + " " * (w - c.toString.length) +
              " = QPX_SLOT_" + s.typeName.toUpperCase + "," }
          :+ "};").mkString("\n")
      }.mkString("\n\n"))
      .raw(("static const struct qpx_layout_variant qpx_layout_variants[] = {" +:
        variants.map(k => s"\t[${vspell(k)}] = { " + "\"" + k + "\", " +
          s"${byVariant(k).slots.length}, qpx_slot_$k },")
        :+ "};").mkString("\n"))
      .raw("/* Which variant of board sits in each slot of the system. */\n" +
        ("static const int qpx_unit_variant[QPX_LAYOUT_UNITS] = {" +:
          (0 until layout.units).map(u => s"\t[U$u] = ${vspell(byUnit(u))},")
          :+ "};").mkString("\n"))
      .raw("/* The model's register is indexed by this order and nothing else. */\n" +
        (s"static const char *const qpx_qubit_name[QPX_LAYOUT_QUBITS] = {" +:
          names.map(q => "\t[" + spell(q).padTo(names.map(spell(_).length).max, ' ') +
            "] = \"" + q + "\",") :+ "};").mkString("\n"))
      .raw(table("qpx_layout_drive", "qpx_layout_xy", "DRIVE", xy))
      .raw(table("qpx_layout_drive", "qpx_layout_z", "BIAS", z))
      .raw(table("qpx_layout_coupler", "qpx_layout_cz", "COUPLER", cz))
      .raw(table("qpx_layout_tone", "qpx_layout_ro_o", "PROBE", roO))
      .raw(table("qpx_layout_tone", "qpx_layout_ro_i", "CAPTURE", roI))
      .raw((names.map(spell) ++ variants.map(vspell) ++
            (0 until layout.units).map("U" + _) ++
            (0 until chans).map("CH" + _) ++ (0 until tones).map("T" + _) ++
            Seq("DRIVE", "BIAS", "COUPLER", "PROBE", "CAPTURE"))
        .map("#undef " + _).mkString("\n"))
      .result
  }

  // The same registries for the Python tooling.
  def qabFormatPy : String =
    new PyModule("Generated from qpx.qab.Format by qpx-ee gen. Do not edit.")
      .consts(Seq(
        "QAB_MAGIC"       -> f"0x${Format.systemMagic}%08x",
        "QAB_UNIT_MAGIC"  -> f"0x${Format.unitMagic}%08x",
        "QAB_MACHINE_LEN" -> Format.machineLen.toString))
      .registry("SYS_", "SYS_NAME", Format.systemChunks)
      .registry("SEC_", "SEC_NAME", Format.unitChunks)
      .registry("UT_", "UT_NAME", Format.utKeys)
      .result

  def qabPy : String =
    new PyModule("Generated from qpx.Qab by qpx-ee gen. Do not edit.")
      .raw("from qpx_qab import *  # noqa: F401,F403")
      .consts(Seq("QAB_MACHINE" -> s""""${Qab.machine}""""))
      .extend("SEC_", "SEC_NAME", Qab.chunks)
      .registry("META_", "META_NAME", Qab.metaKeys)
      .registry("PK_", "PK_NAME",
        Qab.profileTypes.map { case (n, v) => n.toUpperCase -> v })
      .result

  private case class Cli(mode : String = "", out : Option[String] = None,
                         system : Option[String] = None)

  private val cli = {
    val b = scopt.OParser.builder[Cli]
    import b._
    scopt.OParser.sequence(
      programName("qpx-ee gen"),
      opt[String]('s', "system").valueName("<system.toml>")
        .action((v, c) => c.copy(system = Some(v)))
        .text("the machine: it pins the unit config and the layout"),
      opt[String]('o', "out").valueName("<path>")
        .action((v, c) => c.copy(out = Some(v)))
        .text("a directory for verilog, cheaders and python, a file for dts"),
      cmd("verilog")
        .action((_, c) => c.copy(mode = "verilog"))
        .text("write one accelerator Verilog per variant of unit"),
      cmd("cheaders")
        .action((_, c) => c.copy(mode = "cheaders"))
        .text("write qpx_ee_regs.h, qpx_qab.h, qpx_ee_qab.h, qpx_slots.h and qpx_ee_layout.h"),
      cmd("python")
        .action((_, c) => c.copy(mode = "python"))
        .text("write qpx_qab.py and qpx_ee_qab.py, the same registries for the host tools"),
      cmd("dts")
        .action((_, c) => c.copy(mode = "dts"))
        .text("write the device-tree fragment for the qpx node"),
      help('h', "help"),
      checkConfig {
        case c if c.mode.isEmpty => failure("a command is required")
        case c if c.out.isEmpty  => failure(s"${c.mode}: -o is required")
        case c if c.mode != "python" && c.system.isEmpty =>
          failure(s"${c.mode}: --system is required")
        case _                   => success
      }
    )
  }

  // One netlist per variant of unit, its modules prefixed with the variant's name.
  private def genVerilog(c : Cli) : Unit = {
    val system  = Conf.read(c.system.get)
    val dir   = Paths.get(c.out.get)
    val tmp   = dir.resolve("gen")
    val variants = UnitConfig.variants(system)
    Files.createDirectories(tmp)

    // Netlists of variants the system does not hold go: the SoC takes the directory, not a list.
    val mine = variants.map(k => s"qpx_$k.v").toSet
    def stale(name : String) : Boolean =
      name.startsWith("qpx_") && name.endsWith(".v") && !mine.contains(name)
    val listed = Files.list(dir)
    try listed.filter(p => stale(p.getFileName.toString))
      .forEach(p => Files.delete(p))
    finally listed.close()

    for (variant <- variants) {
      // inlineRom emits the program BRAM's init inline, not as an external $readmemb file.
      SpinalConfig(targetDirectory = tmp.toString,
                   globalPrefix = s"qpx_${variant}_", inlineRom = true)
        .generateVerilog(new Qpx(UnitConfig.parse(system, variant)))
      val name = s"qpx_$variant.v"
      writeIfChanged(dir.resolve(name),
                     new String(Files.readAllBytes(tmp.resolve(name)), "UTF-8"))
    }
    deleteTree(tmp)
  }

  private def deleteTree(dir : java.nio.file.Path) : Unit = {
    val tree = Files.walk(dir)
    try tree.sorted(java.util.Comparator.reverseOrder())
      .forEach(p => Files.deleteIfExists(p))
    finally tree.close()
  }

  // Skips identical content, so unchanged files keep their mtime.
  private def writeIfChanged(path : java.nio.file.Path, text : String) : Unit = {
    val bytes = text.getBytes("UTF-8")
    if (!Files.exists(path) ||
        !java.util.Arrays.equals(Files.readAllBytes(path), bytes))
      Files.write(path, bytes)
  }

  private def genFiles(c : Cli, files : Seq[(String, String)]) : Unit = {
    val dir = Paths.get(c.out.get)
    Files.createDirectories(dir)
    for ((name, text) <- files) writeIfChanged(dir.resolve(name), text)
  }

  def main(args : Array[String]) : Unit =
    try run(args)
    catch {
      case e @ (_ : ConfigError | _ : java.io.IOException |
                _ : IllegalArgumentException) =>
        Console.err.println(s"qpx-ee gen: ${e.getMessage}")
        sys.exit(1)
    }

  private def run(args : Array[String]) : Unit =
    scopt.OParser.parse(cli, args, Cli()) match {
      case Some(c) if c.mode == "verilog"  => genVerilog(c)
      case Some(c) if c.mode == "cheaders" =>
        genFiles(c, Seq("qpx_ee_regs.h" -> regsHeader,
                        "qpx_qab.h" -> qabFormatHeader,
                        "qpx_ee_qab.h" -> qabHeader,
                        "qpx_slots.h" -> slotsHeader,
                        "qpx_ee_layout.h" -> layoutHeader(c.system.get)))
      case Some(c) if c.mode == "python"   =>
        genFiles(c, Seq("qpx_qab.py" -> qabFormatPy,
                        "qpx_ee_qab.py" -> qabPy))
      case Some(c) if c.mode == "dts"      =>
        val path = Paths.get(c.out.get)
        Option(path.getParent).foreach(Files.createDirectories(_))
        writeIfChanged(path, deviceTree(Conf.read(c.system.get)))
      case _ => sys.exit(2)
    }
}
