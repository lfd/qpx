// SPDX-License-Identifier: GPL-2.0-only
// The QPX assembler and disassembler: a text layer over Isa.
// Grammar: [label:] [delta] mnemonic [operands] # comment
// Not an App: the sims call Asm.assemble at elaboration; the CLI is `main`.

package qpx

import java.nio.charset.StandardCharsets.UTF_8
import java.nio.file.{Files, Paths}
import scala.collection.mutable
import scala.util.control.NonFatal

/** An assembly error with a source location already in the message. */
class AsmError(msg : String) extends Exception(msg)

// One profile-table entry, as a .profile row `ch prof type fields...` carries it.
sealed trait Profile {
  def ch : Int
  def prof : Int
  def note : Option[String]
  def typeName : String
  def fields : Seq[String]
}

case class XyProfile(ch : Int, prof : Int, waveform : String,
                     amplitude : Double, frequency : Double, phase : Double,
                     turn : Double, note : Option[String] = None)
    extends Profile {
  val typeName = "xy"
  def fields = Seq(waveform, Profile.fmt(amplitude), Profile.fmt(frequency),
                   Profile.fmt(phase), Profile.fmt(turn))
}

// One tone of a readout comb: the profile index is the tone.
case class RoOutProfile(ch : Int, prof : Int, frequency : Double, gain : Double,
                        note : Option[String] = None) extends Profile {
  val typeName = "ro_o"
  def fields = Seq(Profile.fmt(frequency), Profile.fmt(gain))
}

// A coupler flux pulse: baseband, so no carrier.
case class FluxProfile(ch : Int, prof : Int, waveform : String,
                       amplitude : Double, duration : Double,
                       swap : Double, cphase : Double,
                       note : Option[String] = None) extends Profile {
  val typeName = "flux"
  def fields = Seq(waveform, Profile.fmt(amplitude), Profile.fmt(duration),
                   Profile.fmt(swap), Profile.fmt(cphase))
}

object Profile {
  def fmt(v : Double) : String = v.toString.toLowerCase
}

// The result of assembling: one image per .unit block.
case class Assembled(units : Seq[Qab.Image],
                     decoders : Seq[Qab.Decoder] = Nil) {
  def only : Qab.Image                 = container.only
  def unit(id : Int) : Assembled       = Assembled(units.filter(_.unit == id))
  def words : Seq[Long]                = only.words
  def symbols : Map[String, Int]       = only.symbols
  def unittest : Option[Qab.UnitTest]  = only.unittest
  def meta : Option[Qab.Meta]          = only.meta

  def container : Qab.Container = Qab.Container(units, None, decoders)
}

object Asm {

  private val labelRe = """^([A-Za-z_][A-Za-z0-9_]*):(.*)$""".r
  private val numRe   = """-?(?:0x[0-9a-fA-F]+|0b[01]+|\d+)""".r
  private val localRe  = """^l(\d+)$""".r
  private val globalRe = """^g(\d+)$""".r

  private def isNum(t : String) : Boolean = numRe.pattern.matcher(t).matches

  // The index of a local bit from its digits, None if out of range.
  private def localBit(digits : String) : Option[Int] =
    scala.util.Try(digits.toInt).toOption.filter(_ < Isa.localBits)

  private def err(lineNo : Int, msg : String) : Nothing =
    throw new AsmError(s"line $lineNo: $msg")

  private def parseNum(t : String, lineNo : Int) : Int = {
    val neg  = t.startsWith("-")
    val body = if (neg) t.drop(1) else t
    val mag =
      try if (body.startsWith("0x"))      Integer.parseInt(body.drop(2), 16)
          else if (body.startsWith("0b")) Integer.parseInt(body.drop(2), 2)
          else body.toInt
      catch { case _ : NumberFormatException =>
        err(lineNo, s"'$t' is not a number") }
    if (neg) -mag else mag
  }

  private def parseDbl(t : String, lineNo : Int) : Double =
    try t.toDouble catch { case _ : NumberFormatException =>
      err(lineNo, s"'$t' is not a number") }

  // Folds a constant angle expression over numbers, PI, + - * / and parens.
  private def evalConst(src : String, lineNo : Int) : Double = {
    def bad : Nothing = err(lineNo, s"bad angle '$src'")
    val toks = mutable.ArrayBuffer[String]()
    var i = 0
    while (i < src.length) {
      val c = src(i)
      if (c == ' ') i += 1
      else if ("+-*/()".indexOf(c) >= 0) { toks += c.toString; i += 1 }
      else if (c.isLetter) { val s = i; while (i < src.length && src(i).isLetter) i += 1; toks += src.substring(s, i) }
      else if (c.isDigit || c == '.') { val s = i; while (i < src.length && (src(i).isDigit || src(i) == '.')) i += 1; toks += src.substring(s, i) }
      else bad
    }
    var p = 0
    def peek = if (p < toks.size) toks(p) else ""
    def eat() = { val t = peek; p += 1; t }
    def atom() : Double = peek match {
      case "("         => eat(); val v = expr(); if (eat() != ")") bad; v
      case "PI" | "pi" => eat(); Math.PI
      case t if t.nonEmpty && (t(0).isDigit || t(0) == '.') =>
        eat(); try t.toDouble catch { case NonFatal(_) => bad }
      case _           => bad
    }
    def factor() : Double = peek match {
      case "-" => eat(); -factor()
      case "+" => eat(); factor()
      case _   => atom()
    }
    def term() : Double = {
      var v = factor()
      while (peek == "*" || peek == "/")
        if (eat() == "*") v *= factor()
        else { val d = factor(); if (d == 0) bad; v /= d }
      v
    }
    def expr() : Double = {
      var v = term()
      while (peek == "+" || peek == "-")
        if (eat() == "+") v += term() else v -= term()
      v
    }
    val v = expr()
    if (p != toks.size) bad
    v
  }

  // A .qgs angle in deg or rad as a fraction of a turn, 0..max.
  private def anglePhase(unit : String, expr : String, lineNo : Int,
                         max : Int = Isa.phaseMax) : Int = {
    val turns = evalConst(expr, lineNo) / (if (unit == "rad") 2 * Math.PI else 360.0)
    val n = max + 1
    Math.floorMod(Math.round(turns * n), n.toLong).toInt
  }

  // A state-bit name: z, gs, lN or gN.
  private def parseState(t : String, lineNo : Int) : Int = t match {
    case "z"         => Isa.stateZ
    case "gs"        => Isa.stateGs
    case localRe(n)  =>
      val i = parseNum(n, lineNo)
      if (i >= Isa.localBits) err(lineNo,
        s"l$i out of range (l0..l${Isa.localBits - 1})")
      Isa.lId(i)
    case globalRe(n) =>
      val i = parseNum(n, lineNo)
      if (i == Isa.globalBits - 1) err(lineNo,
        s"g$i is the reserved sync bit: write gs")
      if (i >= Isa.globalBits) err(lineNo,
        s"g$i out of range (g0..g${Isa.globalBits - 2})")
      Isa.gId(i)
    case _ => err(lineNo,
      s"expected a state bit like 'z', 'l3', 'g0' or 'gs', got '$t'")
  }

  private case class Raw(index : Int, lineNo : Int, delta : Int,
                         mnem : String, ops : List[String], text : String)

  // The gate the generated reset flips an excited qubit back with.
  private val resetGate = "x180"

  // The index of base's first operand (1 if predicated), -1 for another mnemonic.
  private def opsAt(mnem : String, base : String) : Int =
    if (mnem == base) 0
    else if (mnem == base + "z" || mnem == base + "nz") 1
    else -1

  // The key/value sections and their legal keys.
  private val kvSections : Map[String, Set[String]] = Map(
    ".unittest" -> Qab.utKeys.map(_._1).toSet,
    ".meta"     -> Set("UNIT_ID", "UNIT_MASK"))

  // One .unit block under construction; labels are per unit.
  private class UnitBuf(val unit : Int, val startLine : Int) {
    var endLine = Option.empty[Int]
    val labels = mutable.LinkedHashMap[String, Int]()
    val raws   = mutable.ArrayBuffer[Raw]()
    // Raw key/value declarations per section, resolved after the label pass.
    val kvRaw  = mutable.Map[String, mutable.LinkedHashMap[String, (String, Int)]]()
    val profs  = mutable.ArrayBuffer[Profile]()
    val waves  = mutable.ArrayBuffer[String]()   // row index = wave id
    val results = mutable.LinkedHashMap[Int, String]()
    var profileLine = Option.empty[Int]  // the .profile directive's line
    var wavesLine   = Option.empty[Int]  // the .waveforms directive's line
    var resultLine  = Option.empty[Int]  // the .result directive's line
    var firstKv     = Option.empty[Int]  // first kv-section directive's line
    // What lowering rewrote on which line, for the text emission.
    val rewrites = mutable.ArrayBuffer[(Int, String, String)]()
  }

  /* A decoder's body while it is being read: its lines, before the join. */
  private class DecBuf(val segment : Int, val model : String, val line : Int) {
    val lines = mutable.ArrayBuffer[String]()
  }

  private case class Parsed(blocks : Seq[UnitBuf], decoders : Seq[DecBuf])

  private def parse(src : String) : Parsed = {
    val blocks  = mutable.ArrayBuffer[UnitBuf]()
    val decs    = mutable.ArrayBuffer[DecBuf]()
    var cur     = Option.empty[UnitBuf]
    var section = Option.empty[String]   // inside which declaration section

    for ((lineRaw, i) <- src.split("\n", -1).zipWithIndex) {
      val lineNo = i + 1
      val hash   = lineRaw.indexOf('#')
      var s      = (if (hash >= 0) lineRaw.substring(0, hash) else lineRaw).trim

      // .unit opens a block; a declaration section belongs to the block it sits in.
      if (s.startsWith(".")) {
        if (section.contains(".decoder") && s.split("\\s+").head != ".end")
          err(lineNo, s".decoder ${decs.last.segment}: missing .end")
        s.split("\\s+").toList match {
          case ".unit" :: id :: machine :: Nil =>
            val unit = parseNum(id, lineNo)
            if (unit < 0 || unit > Isa.unitMax) err(lineNo,
              s".unit $unit out of range (0..${Isa.unitMax})")
            if (machine != Qab.machine) err(lineNo,
              s".unit $unit is for machine '$machine', not '${Qab.machine}'")
            cur.foreach(b => err(lineNo, s".unit ${b.unit}: missing .end"))
            if (blocks.exists(_.unit == unit)) err(lineNo,
              s"duplicate .unit $unit")
            val blk = new UnitBuf(unit, lineNo)
            blocks += blk
            cur = Some(blk); section = None
          case ".unit" :: _ =>
            err(lineNo, ".unit takes a unit id and a machine")
          case ".end" :: Nil =>
            cur match {
              case Some(blk) => blk.endLine = Some(lineNo)
              case None if section.contains(".decoder") => ()
              case None => err(lineNo, ".end outside a .unit or .decoder block")
            }
            cur = None; section = None
          case ".end" :: _ =>
            err(lineNo, ".end takes no operands")
          case ".profile" :: Nil =>
            val blk = cur.getOrElse(err(lineNo,
              ".profile outside a .unit block"))
            if (blk.profileLine.isDefined) err(lineNo,
              s"duplicate section .profile in .unit ${blk.unit}")
            blk.profileLine = Some(lineNo)
            section = Some(".profile")
          case ".waveforms" :: Nil =>
            val blk = cur.getOrElse(err(lineNo,
              ".waveforms outside a .unit block"))
            if (blk.wavesLine.isDefined) err(lineNo,
              s"duplicate section .waveforms in .unit ${blk.unit}")
            blk.wavesLine = Some(lineNo)
            section = Some(".waveforms")
          case ".result" :: Nil =>
            val blk = cur.getOrElse(err(lineNo,
              ".result outside a .unit block"))
            if (blk.resultLine.isDefined) err(lineNo,
              s"duplicate section .result in .unit ${blk.unit}")
            blk.resultLine = Some(lineNo)
            section = Some(".result")
          // A decoder is the system's, not a unit's; its body travels verbatim.
          case ".decoder" :: seg :: model :: Nil =>
            val segment = parseNum(seg, lineNo)
            cur.foreach(b => err(lineNo, s".unit ${b.unit}: missing .end"))
            if (blocks.nonEmpty) err(lineNo,
              ".decoder belongs above the first .unit: it is the system's")
            if (segment < 0 || segment > Isa.unitMax) err(lineNo,
              s".decoder $segment out of range (0..${Isa.unitMax})")
            if (decs.exists(_.segment == segment)) err(lineNo,
              s"duplicate .decoder $segment")
            decs += new DecBuf(segment, model, lineNo)
            section = Some(".decoder")
          case ".decoder" :: _ =>
            err(lineNo, ".decoder takes a segment and a model")
          case d :: Nil if kvSections.contains(d) =>
            val blk = cur.getOrElse(err(lineNo, s"$d outside a .unit block"))
            if (blk.kvRaw.contains(d)) err(lineNo,
              s"duplicate section $d in .unit ${blk.unit}")
            blk.kvRaw(d) = mutable.LinkedHashMap()
            if (blk.firstKv.isEmpty) blk.firstKv = Some(lineNo)
            section = Some(d)
          case d :: _ => err(lineNo, s"unknown directive '$d'")
          case Nil    => ()
        }
        s = ""
      }

      if (s.nonEmpty && section.contains(".profile")) {
        val blk  = cur.get
        // A trailing quoted note is data and may hold spaces and commas, so it is split off first.
        val q0   = s.indexOf('"')
        val q1   = if (q0 >= 0) s.indexOf('"', q0 + 1) else -1
        if (q0 >= 0 && q1 < 0) err(lineNo, "unterminated note string")
        if (q0 >= 0 && s.substring(q1 + 1).trim.nonEmpty) err(lineNo,
          s"text after the note '${s.substring(q1 + 1).trim}'")
        val note = if (q0 >= 0) Some(s.substring(q0 + 1, q1)) else None
        val data = if (q0 >= 0) s.substring(0, q0) else s
        val toks = data.split("[\\s,]+").filter(_.nonEmpty)
        if (toks.length < 3) err(lineNo, "expected 'ch prof type fields...'")
        val ch   = parseNum(toks(0), lineNo)
        val prof = parseNum(toks(1), lineNo)
        if (ch < 0 || ch > Isa.chMax) err(lineNo,
          s"channel $ch out of range (0..${Isa.chMax})")
        if (prof < 0 || prof > Isa.profMax) err(lineNo,
          s"profile $prof out of range (0..${Isa.profMax})")
        if (blk.profs.exists(p => p.ch == ch && p.prof == prof))
          err(lineNo, s"duplicate profile $ch/$prof")
        def arity(n : Int, shape : String) : Unit =
          if (toks.length != 3 + n) err(lineNo, s"${toks(2)} takes '$shape'")
        val row : Profile = toks(2) match {
          case "xy" =>
            arity(5, "waveform amplitude frequency phase turn")
            XyProfile(ch, prof, toks(3), parseDbl(toks(4), lineNo),
              parseDbl(toks(5), lineNo), parseDbl(toks(6), lineNo),
              parseDbl(toks(7), lineNo), note)
          case "ro_o" =>
            arity(2, "frequency gain")
            RoOutProfile(ch, prof, parseDbl(toks(3), lineNo),
              parseDbl(toks(4), lineNo), note)
          case "flux" =>
            arity(5, "waveform amplitude duration swap cphase")
            FluxProfile(ch, prof, toks(3), parseDbl(toks(4), lineNo),
              parseDbl(toks(5), lineNo), parseDbl(toks(6), lineNo),
              parseDbl(toks(7), lineNo), note)
          case k => err(lineNo, "unknown profile type " +
            s"'$k' (${Qab.profileTypes.map(_._1).mkString(", ")})")
        }
        blk.profs.find(p => p.ch == ch && p.typeName != row.typeName)
          .foreach(p => err(lineNo,
            s"channel $ch holds ${p.typeName} profiles, not ${row.typeName}"))
        blk.profs += row
      } else if (s.nonEmpty && section.contains(".result")) {
        val blk  = cur.get
        val toks = s.split("\\s+").filter(_.nonEmpty)
        if (toks.length != 2) err(lineNo, "expected 'lN name'")
        val bit = toks(0) match {
          case localRe(n) if localBit(n).isDefined => n.toInt
          case t => err(lineNo,
            s"'$t' is not a local bit (l0..l${Isa.localBits - 1})")
        }
        if (blk.results.contains(bit)) err(lineNo,
          s"duplicate result bit l$bit")
        blk.results(bit) = toks(1)
      } else if (s.nonEmpty && section.contains(".waveforms")) {
        val blk  = cur.get
        val toks = s.split("[\\s,]+").filter(_.nonEmpty)
        if (toks.length != 1) err(lineNo, "expected one waveform name per row")
        if (blk.waves.contains(toks(0)))
          err(lineNo, s"duplicate waveform '${toks(0)}'")
        if (toks(0).getBytes(UTF_8).length >= Qab.waveNameLen)
          err(lineNo, s"waveform '${toks(0)}' does not fit " +
            s"${Qab.waveNameLen - 1} chars")
        blk.waves += toks(0)
      } else if (s.nonEmpty && section.contains(".decoder")) {
        decs.last.lines += s
      } else if (s.nonEmpty && section.isDefined) {
        val blk  = cur.get
        val sec  = section.get
        val keys = kvSections(sec)
        val eq   = s.indexOf('=')
        val key   = if (eq < 0) s.trim else s.take(eq).trim
        val value = if (eq < 0) ""     else s.drop(eq + 1).trim
        if (eq < 0 || key.isEmpty || value.isEmpty || key.contains(' '))
          err(lineNo, s"expected 'KEY = value' in $sec")
        if (!keys(key)) err(lineNo, s"unknown $sec key '$key' " +
          s"(${keys.toSeq.sorted.mkString(", ")})")
        if (blk.kvRaw(sec).contains(key))
          err(lineNo, s"duplicate $sec key '$key'")
        blk.kvRaw(sec)(key) = (value, lineNo)
      } else if (s.nonEmpty) {
        val blk = cur.getOrElse(err(lineNo, "code outside a .unit block"))

        // Leading labels each name the index of the instruction that follows.
        var more = true
        while (more) s match {
          case labelRe(name, rest) =>
            if (blk.labels.contains(name))
              err(lineNo, s"duplicate label '$name'")
            blk.labels(name) = blk.raws.size
            s = rest.trim
          case _ => more = false
        }

        if (s.nonEmpty) {
          val toks = s.split("[\\s,]+").iterator.filter(_.nonEmpty).toList
          val (delta, rest) =
            if (isNum(toks.head)) (parseNum(toks.head, lineNo), toks.tail)
            else                  (0, toks)
          rest match {
            case Nil => err(lineNo, "delta with no instruction")
            case mnem :: ops =>
              blk.raws += Raw(blk.raws.size, lineNo, delta, mnem, ops, s)
          }
        }
      }
    }

    cur.foreach(b => err(b.startLine, s".unit ${b.unit}: missing .end"))
    if (section.contains(".decoder"))
      err(decs.last.line, s".decoder ${decs.last.segment}: missing .end")
    if (blocks.isEmpty)
      throw new AsmError("no .unit block: a program must declare its unit")

    Parsed(blocks.toSeq, decs.toSeq)
  }

  // A unit's text as the block a source holds it in.
  def unitBlock(unit : Int, body : String) : String =
    s".unit $unit ${Qab.machine}\n${body.stripPrefix("\n").stripSuffix("\n")}\n.end\n"

  def assemble(src : String) : Assembled = {
    val parsed = parse(src)
    val blocks = parsed.blocks

    // Symbolic operands and probe, measure and shalt are .qgs forms.
    for (blk <- blocks; r <- blk.raws) {
      if (Seq("probe", "measure", "shalt").exists(opsAt(r.mnem, _) >= 0))
        err(r.lineNo, s"${r.mnem} is a .qgs form; qpx-ee asm lower resolves it")
      for (op <- r.ops if op.contains('.')) err(r.lineNo,
        s"'$op' is a .qgs form; qpx-ee asm lower resolves it")
    }

    // A declared waveform table is authoritative for its unit's profiles.
    for (blk <- blocks if blk.wavesLine.isDefined; p <- blk.profs) {
      val wf = p match {
        case x : XyProfile   => Some(x.waveform)
        case f : FluxProfile => Some(f.waveform)
        case _               => None
      }
      for (w <- wf if !blk.waves.contains(w))
        err(blk.profileLine.getOrElse(blk.startLine),
          s"profile waveform '$w' is not in .waveforms")
    }

    // A sel of an undeclared participant only warns: it may run no program.
    if (blocks.size > 1) {
      // A declared decoder is a participant too.
      val ids = blocks.map(_.unit).toSet ++ parsed.decoders.map(_.segment)
      for (blk <- blocks; r <- blk.raws if r.mnem == "sel";
           op <- r.ops.headOption if isNum(op)) {
        val u = parseNum(op, r.lineNo)
        if (!ids(u)) Console.err.println(
          s"qpx-ee asm: line ${r.lineNo}: sel $u names no unit of this program " +
          s"(${ids.toSeq.sorted.mkString(", ")}); a participant that runs no " +
          s"program is legitimate, a typo is not")
      }
    }

    val unitSet = blocks.map(_.unit).toSet
    Assembled(blocks.map { blk =>
      Qab.Image(blk.unit,
        blk.raws.map(r => encode(r, blk.labels)).toSeq,
        blk.labels.toMap,
        blk.kvRaw.get(".unittest").map(resolveUnittest(_, blk.labels)),
        blk.kvRaw.get(".meta").map(resolveMeta(_, unitSet)),
        blk.profs.sortBy(p => (p.ch, p.prof)).toSeq,
        blk.results.toSeq.sortBy(_._1),
        blk.waves.toSeq)
    }, parsed.decoders.map(d =>
      Qab.Decoder(d.segment, d.model, d.lines.mkString("\n"))))
  }

  // Lowers a .qgs source to .qas text that assembles with no machine.
  def lower(src : String, machine : Machine) : String = {
    // Pass one checks the author's text, so diagnostics carry its line numbers.
    val blocks = parse(src).blocks
    lowerChecks(blocks, machine)
    blocks.foreach(resolve(_, machine))
    if (machine.dRo <= 0 && blocks.nonEmpty)
      throw new AsmError("the generated reset needs the system's d_ro: pass --system")

    val active  = activeUnits(blocks)
    val barrier = active.size > 1
    val period  = gridPeriod(blocks.filter(b => active.contains(b.unit)),
                             machine, barrier)
    val gap     = roundUp(machine.window + 4, period)

    // Each reset is padded to the longest, so every unit reaches the barrier on one residue.
    val resets = blocks.map(b =>
      b.unit -> prologue(b, machine, resettable(b.unit, machine))).toMap
    val longest = resets.values.map(_._2).max

    val lines   = src.split("\n", -1)
    val heads   = blocks.map(b => b.startLine -> b.unit).toMap
    val patched = mutable.ArrayBuffer[String]()
    for ((line, i) <- lines.zipWithIndex) {
      patched += line
      heads.get(i + 1).foreach { u =>
        val (text, len) = resets(u)
        patched ++= text
        if (barrier && active.contains(u))
          patched ++= barrierLines(u, period, longest - len + 4, "prologue")
        patched += f"    $gap%-4d nop"
        patched += "__body:"
      }
    }
    lowerPatched(spillDeltas(patched.mkString("\n")), machine)
  }

  private def roundUp(n : Int, to : Int) : Int = ((n + to - 1) / to) * to

  // The largest delta the instruction's field holds.
  private def deltaField(mnem : String) : Int =
    if (mnem == "nop") Isa.nopDeltaMax else Isa.deltaMax

  // Moves a delta above its instruction's field onto a nop in front; labels stay with the nop.
  private def spillDeltas(src : String) : String = {
    val out = mutable.ArrayBuffer[String]()
    for ((line, i) <- src.split("\n", -1).zipWithIndex) {
      val code  = line.takeWhile(_ != '#')
      val lead  = code.takeWhile(_.isWhitespace)
      var rest  = code.trim
      var marks = ""
      var more  = true
      while (more) rest match {
        case labelRe(name, tail) => marks += s"$name: "; rest = tail.trim
        case _                   => more = false
      }
      val toks = rest.split("[\\s,]+").iterator.filter(_.nonEmpty).toList
      toks match {
        case d :: mnem :: _ if isNum(d) &&
                               parseNum(d, i + 1) > deltaField(mnem) =>
          val wait = parseNum(d, i + 1)
          if (wait > Isa.nopDeltaMax)
            err(i + 1, s"delta $wait exceeds nop's field (0..${Isa.nopDeltaMax})")
          out += f"$lead$marks$wait%-4d nop"
          out += lead + "0    " + rest.stripPrefix(d).trim +
                 line.drop(code.length)
        case _ => out += line
      }
    }
    out.mkString("\n")
  }

  // A unit is active iff it holds any instruction besides nop and halt.
  private def activeUnits(blocks : Seq[UnitBuf]) : Seq[Int] =
    blocks.filter(_.raws.exists(r => r.mnem != "nop" && r.mnem != "halt"))
      .map(_.unit).sorted

  // The barrier grid: the largest divisor of d_pub all paths of all active units agree on.
  private def gridPeriod(active : Seq[UnitBuf], machine : Machine,
                         barrier : Boolean) : Int =
    if (!barrier) 1
    else {
      if (machine.dPub <= 0) throw new AsmError(
        "a multi-unit program needs the system's d_pub: pass --system")
      (machine.dPub to 1 by -1).find(p =>
        machine.dPub % p == 0 && p <= Isa.deltaMax &&
        active.forall(b => residues(b, p).isDefined)).getOrElse {
          val units = active.filter(b => residues(b, 1).isEmpty).map(_.unit)
          throw new AsmError(s".unit ${units.mkString(", ")}: " +
            "a branch target is outside the unit's program")
        }
    }

  // What a .qgs may not say.
  private def lowerChecks(blocks : Seq[UnitBuf], machine : Machine) : Unit = {
    for (blk <- blocks; l <- blk.profileLine) err(l,
      ".profile is generated by lowering, not written")
    for (blk <- blocks; l <- blk.wavesLine) err(l,
      ".waveforms is generated by lowering, not written")
    for (blk <- blocks; l <- blk.resultLine) err(l,
      ".result is generated by lowering, not written")
    for (blk <- blocks if blk.kvRaw.contains(".meta")) throw new AsmError(
      s".unit ${blk.unit}: .meta is generated by lowering, not written")
    for (blk <- blocks if blk.unit >= machine.layout.units) throw new AsmError(
      s".unit ${blk.unit} is outside the machine's ${machine.layout.units} units")
    // Segments, not boards: the domain holds more than the system has.
    for (blk <- blocks; r <- blk.raws if r.mnem == "sel";
         op <- r.ops.headOption if isNum(op)
         if parseNum(op, r.lineNo) >= machine.nodes) err(r.lineNo,
      s"sel ${parseNum(op, r.lineNo)} is outside the coherence domain's " +
      s"${machine.nodes} segments")
    for (blk <- blocks; r <- blk.raws
         if opsAt(r.mnem, "halt") >= 0 || r.mnem == "shot") err(r.lineNo,
      s"${r.mnem} is not written in a .qgs - the ending is generated; " +
      "shalt leaves early")
    for (blk <- blocks; l <- blk.labels.keys if l.startsWith("__"))
      throw new AsmError(
        s".unit ${blk.unit}: label '$l' is reserved for generated code")
    for (blk <- blocks; r <- blk.raws if r.delta < 0) err(r.lineNo,
      s"delta ${r.delta} is negative")
    for (blk <- blocks; r <- blk.raws
         if r.mnem == "br" || r.mnem == "brz" || r.mnem == "brnz") {
      val n = if (r.mnem == "br") 1 else 2
      if (r.ops.size != n) err(r.lineNo,
        s"${r.mnem} takes $n operand(s), got ${r.ops.size}")
      val t = r.ops.last
      val signed = (t.startsWith("+") && isNum(t.drop(1))) ||
                   (t.startsWith("-") && isNum(t))
      // A target in the generated namespace resolves at assembly.
      if (!blk.labels.contains(t) && !signed && !t.startsWith("__")) {
        if (isNum(t)) err(r.lineNo,
          s"branch target '$t' has no sign; write +$t for a " +
          "relative offset, or use a label")
        err(r.lineNo, s"unknown label '$t'")
      }
    }
  }

  // The patched text is lowering's own output; it is only resolved here.
  private def lowerPatched(src : String, machine : Machine) : String = {
    val blocks = parse(src).blocks
    blocks.foreach(resolve(_, machine))

    val active = activeUnits(blocks)
    val mask = if (active.isEmpty) "0" else active.map("u" + _).mkString(" | ")

    val multi = active.size > 1
    val period = gridPeriod(blocks.filter(b => active.contains(b.unit)),
                            machine, multi)

    val epilogues = blocks.map { blk =>
      val barrier = multi && active.contains(blk.unit)
      val (eFt, exits) =
        if (barrier) residues(blk, period).get
        else (0, blk.raws.zipWithIndex.collect {
          case (r, i) if opsAt(r.mnem, "shalt") >= 0 => i -> 0 }.toMap)
      blk.unit -> epilogue(blk, barrier, period, eFt, exits)
    }.toMap

    // A unit the source leaves out gets a lone halt.
    val idle = (0 until machine.layout.units).filterNot(blocks.map(_.unit).toSet)
    emit(src, blocks, mask, epilogues) + idle.map(u => "\n\n" + unitBlock(u,
      s"    halt            # idle board: defined to halt\n" +
      s".meta\nUNIT_MASK = $mask")).mkString
  }

  // Residues mod P of the fall-through end and of each shalt; None if paths disagree.
  private def residues(blk : UnitBuf, P : Int)
      : Option[(Int, Map[Int, Int])] = {
    val n     = blk.raws.size
    val in    = Array.fill(n + 1)(-1)
    val exits = mutable.Map[Int, Int]()
    val work  = mutable.Queue[Int]()
    var bad   = false

    def meet(i : Int, r : Int) : Unit =
      if (i < 0 || i > n) bad = true
      else if (in(i) < 0) { in(i) = r; work += i }
      else if (in(i) != r) bad = true

    def targetOf(r : Raw) : Int = r.ops.lastOption match {
      case Some(t) if blk.labels.contains(t) => blk.labels(t)
      case Some(t) if t.startsWith("+") && isNum(t.drop(1)) =>
        r.index + parseNum(t.drop(1), r.lineNo)
      case Some(t) if t.startsWith("-") && isNum(t) =>
        r.index + parseNum(t, r.lineNo)
      case _ => bad = true; 0
    }

    meet(0, 0)
    while (work.nonEmpty && !bad) {
      val i = work.dequeue()
      if (i < n) {
        val r  = blk.raws(i)
        val pt = (in(i) + r.delta) % P
        r.mnem match {
          case "shalt"          => exits(i) = pt
          case "shaltz" | "shaltnz" =>
            exits(i) = pt; meet(i + 1, pt)
          case "br"             => meet(targetOf(r), pt)
          case "brz" | "brnz" | "shot" =>
            meet(targetOf(r), pt); meet(i + 1, pt)
          case _                => meet(i + 1, pt)
        }
      }
    }
    if (bad) None
    else Some((if (in(n) < 0) 0 else in(n), exits.toMap))
  }

  // The unit's qubits that have both readout lines and the reset gate, spectators included.
  private def resettable(unit : Int, m : Machine) : Seq[String] = {
    val pulse = m.calib.gates.get(resetGate).map(_.pulse)
    m.layout.qubits.filter(_._2.unit == unit).keys.toSeq
      .filter(q => m.layout.qubits(q).refs.contains("ro_i") &&
                   m.layout.qubits(q).refs.contains("ro_o"))
      .filter(q => pulse.exists(p =>
        m.calib.qubits.get(q).exists(_.xy.contains(p))))
      .sortBy { q =>
        val r = m.layout.qubits(q).refs("ro_i"); (r.ch, r.tone.getOrElse(0)) }
  }

  // The generated active reset of the given qubits; returns the lines and their total delta.
  private def prologue(blk : UnitBuf, m : Machine,
                       qubits : Seq[String]) : (Seq[String], Int) = {
    val used = blk.raws.flatMap(_.ops).collect {
      case localRe(n) if localBit(n).isDefined => n.toInt }.toSet
    val bits = (Isa.localBits - 1 to 0 by -1).filterNot(used).take(qubits.size)
    if (bits.size < qubits.size) throw new AsmError(
      s".unit ${blk.unit}: ${qubits.size} qubits to reset, " +
      s"only ${bits.size} locals free")

    val lines = mutable.ArrayBuffer[String]("__start:")
    var total = 0
    def add(delta : Int, text : String) : Unit = {
      lines += f"    $delta%-4d $text"; total += delta
    }

    // One comb per readout channel; one D_ro covers all captures.
    val groups = qubits.groupBy(q => m.layout.qubits(q).refs("ro_o").ch)
      .toSeq.sortBy(_._1)
    for (((_, qs), i) <- groups.zipWithIndex) {
      val names = qs.sortBy(q => m.layout.qubits(q).refs("ro_o").tone.getOrElse(0))
        .mkString("|")
      add(if (i == 0) 4 else 0, s"probe $names")
      add(0, s"measure $names")
    }
    for ((q, b) <- qubits.zip(bits))
      add(if (q == qubits.head) m.dRo + 4 else 1, s"readback $q l$b")
    for ((q, b) <- qubits.zip(bits))
      add(if (q == qubits.head) 8 else 0, s"pulsenz l$b $q.xy $resetGate")
    for (b <- bits) add(4, s"clear l$b")
    (lines.toSeq, total)
  }

  // The two-phase barrier on gs; the entry pad puts the unit on the common grid residue.
  private def barrierLines(unit : Int, period : Int, pad : Int,
                           tag : String) : Seq[String] = Seq(
    s"    $pad sel $unit",
    "    1  set gs",
    "    2  sel all",
    s"__${tag}_a:",
    s"    $period brz gs __${tag}_a",
    s"    4  sel $unit",
    "    2  clear gs",
    "    2  sel any",
    s"__${tag}_d:",
    s"    $period brnz gs __${tag}_d",
    s"    4  sel $unit")

  // The generated ending: the shot loop, the stop barrier, the halt and a pad stub per shalt.
  private def epilogue(blk : UnitBuf, barrier : Boolean, period : Int,
                       eFt : Int, exits : Map[Int, Int]) : Seq[String] = {
    def pad(target : Int, from : Int) : Int = {
      if (!barrier) 1
      else {
        val p = ((target - from) % period + period) % period
        if (p == 0) period else p
      }
    }
    val stubs = exits.toSeq.sortBy(_._1).zipWithIndex.flatMap {
      case ((i, e), k) =>
        val r   = blk.raws(i)
        // A shalt becomes the branch to its pad stub under the same predicate.
        val brm = "br" + r.mnem.drop("shalt".length)
        val ops  = (r.ops :+ s"__pad$k").mkString(" ")
        val from = r.text.substring(r.text.indexOf(r.mnem))
        blk.rewrites += ((r.lineNo, from, s"$brm $ops"))
        Seq(s"__pad$k:", s"    ${pad(eFt, e)} br __epilogue")
    }
    // The stop barrier is on the shot's fall-through, so it runs once a batch.
    val body = Seq("__epilogue:", s"    ${pad(0, eFt)} shot __start") ++
      (if (barrier) barrierLines(blk.unit, period, 4, "epilogue") else Nil) ++
      Seq("__halt:", s"    ${if (barrier) 8 else 1}  halt")
    body ++ stubs
  }

  private def resolve(blk : UnitBuf, m : Machine) : Unit = {
    // A profile index named by hand is reserved on its channel.
    val reserved = mutable.Map[Int, mutable.Set[Int]]()
    val byVal    = mutable.LinkedHashMap[(Int, String, Seq[String]), Int]()
    val next     = mutable.Map[Int, Int]().withDefaultValue(0)
    for (p <- blk.profs) {
      byVal((p.ch, p.typeName, p.fields)) = p.prof
      next(p.ch) = next(p.ch) max (p.prof + 1)
    }

    def wiring(lineNo : Int, qubit : String) : QubitWiring =
      m.layout.qubits.getOrElse(qubit,
        err(lineNo, s"unknown qubit '$qubit' in the layout"))

    def line(lineNo : Int, qubit : String, role : String) : ChanRef = {
      val qw = wiring(lineNo, qubit)
      val ref = qw.refs.getOrElse(role, err(lineNo,
        s"$qubit has no '$role' line " +
        s"(${qw.refs.keys.toSeq.sorted.mkString(", ")})"))
      if (ref.unit != blk.unit)
        err(lineNo, s"$qubit.$role is $ref, not unit ${blk.unit}'s")
      ref
    }

    def alloc(lineNo : Int, build : Int => Profile) : Int = {
      val probe = build(0)
      byVal.getOrElseUpdate((probe.ch, probe.typeName, probe.fields), {
        var p = next(probe.ch)
        val res = reserved.getOrElse(probe.ch, mutable.Set.empty[Int])
        while (res(p)) p += 1
        if (p > Isa.profMax) err(lineNo,
          s"channel ${probe.ch} profile memory full (${Isa.profMax + 1} entries)")
        next(probe.ch) = p + 1
        blk.profs += build(p)
        p
      })
    }

    // Sites resolve after the channel pass, when every hand-named index is reserved.
    trait Site
    case class GateSite(i : Int, k : Int, ch : Int, qubit : String, role : String) extends Site
    // A probe or measure over a comb: its channel, (qubit, tone) pairs and tone mask.
    case class RoSite(i : Int, k : Int, base : String, role : String, ch : Int,
                      tones : Seq[(String, Int)], mask : Int) extends Site
    case class CzSite(i : Int, k : Int, ch : Int, edge : (String, String)) extends Site
    val sites = mutable.ArrayBuffer[Site]()

    for (i <- blk.raws.indices) {
      val r = blk.raws(i)
      val k  = opsAt(r.mnem, "pulse")
      val mk = opsAt(r.mnem, "measure")
      if (k >= 0 && r.ops.size >= k + 2) {
        val chTok = r.ops(k)
        val prTok = r.ops(k + 1)
        var ch    = -1
        if (chTok.contains('.')) {
          val parts = chTok.split('.')
          if (parts.length != 2) err(r.lineNo,
            s"'$chTok': expected qubit.role or qubit.qubit, like q0.xy or q0.q1")
          val (a, b) = (parts(0), parts(1))
          if (Layout.roles(b)) {
            val ref = line(r.lineNo, a, b)
            ch = ref.ch
            if (!isNum(prTok)) sites += GateSite(i, k, ch, a, b)
          } else if (m.layout.qubits.contains(b)) {
            val e   = Machine.edge(a, b)
            val ref = m.layout.coupling.getOrElse(e,
              err(r.lineNo, s"no coupler for ($a, $b) in the layout"))
            if (ref.unit != blk.unit)
              err(r.lineNo, s"($a, $b) is $ref, not unit ${blk.unit}'s")
            ch = ref.ch
            if (!isNum(prTok)) sites += CzSite(i, k, ch, e)
          } else err(r.lineNo,
            s"'$b' is neither a role (${Layout.roles.toSeq.sorted.mkString(", ")}) " +
            "nor a qubit")
          blk.raws(i) = r.copy(ops = r.ops.updated(k, ch.toString))
          blk.rewrites += ((r.lineNo, chTok, ch.toString))
        } else if (isNum(chTok)) {
          ch = parseNum(chTok, r.lineNo)
          if (!isNum(prTok)) err(r.lineNo,
            s"gate '$prTok' needs a qubit channel like q0.xy, not a raw index")
        }
        if (ch >= 0 && isNum(prTok))
          reserved.getOrElseUpdate(ch, mutable.Set()) += parseNum(prTok, r.lineNo)
      } else if (opsAt(r.mnem, "probe") >= 0 || mk >= 0) {
        // probe (ro_o) and measure (ro_i) lower to one pulse whose profile field is the tone mask.
        val (base, role, op) = if (mk >= 0) ("measure", "ro_i", mk)
                               else ("probe", "ro_o", opsAt(r.mnem, "probe"))
        val items = r.ops.drop(op).flatMap(_.split('|')).map(_.trim).filter(_.nonEmpty)
        if (items.isEmpty) err(r.lineNo, s"${r.mnem} names no qubit")
        // A bare q0 takes the mnemonic's role; a qualified q0.ro_i must match.
        val qs = items.map { t =>
          if (!t.contains('.')) t
          else {
            val parts = t.split('.')
            if (parts.length != 2 || parts(1) != role) err(r.lineNo,
              s"${r.mnem} reads $role: write q0 or q0.$role, not '$t'")
            parts(0)
          }
        }
        if (qs.distinct.size != qs.size)
          err(r.lineNo, s"${r.mnem} names a qubit twice")
        val refs = qs.map(q => q -> line(r.lineNo, q, role))
        val chs  = refs.map(_._2.ch).distinct
        if (chs.size != 1) err(r.lineNo,
          "one comb, one channel: " +
          refs.map { case (q, c) => s"$q is $c" }.mkString(", "))
        val tones = refs.map { case (q, c) => q -> c.tone.getOrElse(
          err(r.lineNo, s"$q.$role names no tone")) }
        if (tones.map(_._2).distinct.size != tones.size)
          err(r.lineNo, "two qubits share a tone; the layout is inconsistent")
        val mask = tones.map(t => 1 << t._2).reduce(_ | _)
        sites += RoSite(i, op, base, role, chs.head, tones, mask)
      } else if (opsAt(r.mnem, "rz") >= 0 && {
                   val k = opsAt(r.mnem, "rz")
                   r.ops.size > k && (r.ops(k).contains('.') ||
                                      m.layout.qubits.contains(r.ops(k))) }) {
        // rz q0[.xy] [deg|rad] <angle>: a frame advance on the qubit's xy line.
        val k   = opsAt(r.mnem, "rz")
        val tok = r.ops(k)
        val (qubit, role) =
          if (tok.contains('.')) { val p = tok.split('.')
            if (p.length != 2) err(r.lineNo, s"'$tok': expected qubit.xy")
            (p(0), p(1)) }
          else (tok, "xy")
        if (role != "xy") err(r.lineNo,
          s"${r.mnem} is the xy frame: $qubit.xy, not .$role")
        val ref  = line(r.lineNo, qubit, "xy")
        val rest = r.ops.drop(k + 1)
        val (unit, angle) =
          if (rest.headOption.contains("deg"))      ("deg", rest.drop(1).mkString(" "))
          else if (rest.headOption.contains("rad")) ("rad", rest.drop(1).mkString(" "))
          else                                      ("deg", rest.mkString(" "))
        if (angle.isEmpty) err(r.lineNo,
          s"${r.mnem} takes ${if (k == 0) "" else "<bit> "}q0.xy [deg|rad] <angle>")
        val max  = if (r.mnem == "rz") Isa.phaseMax else Isa.rzcPhaseMax
        val raw  = anglePhase(unit, angle, r.lineNo, max)
        val ops  = r.ops.take(k) ++ List(ref.ch.toString, raw.toString)
        val from = r.text.substring(r.text.indexOf(r.mnem))
        blk.raws(i) = r.copy(ops = ops)
        blk.rewrites += ((r.lineNo, from, (r.mnem +: ops).mkString(" ")))
      } else {
        // readback q1 l1 [result]: the qubit's ro_i line names channel and discriminator.
        val rk  = opsAt(r.mnem, "readback")
        val tok = if (rk >= 0) r.ops.lift(rk) else None
        tok.filter(_.contains('.')).foreach(t => err(r.lineNo,
          s"readback names a qubit, not a line: write ${t.split('.')(0)}"))
        val isResult = rk >= 0 && r.ops.lastOption.contains("result")
        if (isResult && !tok.exists(m.layout.qubits.contains))
          err(r.lineNo, "result declares whose answer a bit holds, " +
            "so the readback must name a qubit")
        for (t <- tok if m.layout.qubits.contains(t)) {
          val ref  = line(r.lineNo, t, "ro_i")
          val disc = ref.tone.getOrElse(
            err(r.lineNo, s"$t.ro_i names no tone"))
          val kept = if (isResult) r.ops.init else r.ops
          val ops  = kept.take(rk) ++
            List(ref.ch.toString, disc.toString) ++ kept.drop(rk + 1)
          blk.raws(i) = r.copy(ops = ops)
          blk.rewrites += ((r.lineNo, t, s"${ref.ch} $disc"))
          if (isResult) {
            blk.rewrites += ((r.lineNo, "result", ""))
            kept.drop(rk + 1).headOption.collect {
              case localRe(n) if localBit(n).isDefined =>
                // The result map is a bijection between local bits and qubits.
                blk.results.get(n.toInt).filter(_ != t).foreach(other => err(
                  r.lineNo, s"l$n is declared the result of $other and $t"))
                blk.results.find(e => e._2 == t && e._1 != n.toInt).foreach(e =>
                  err(r.lineNo, s"$t's result is declared in l${e._1} and l$n"))
                blk.results(n.toInt) = t
            }
          }
        }
      }
    }

    for (site <- sites) site match {
      case st : GateSite =>
        val r    = blk.raws(st.i)
        val gate = r.ops(st.k + 1)
        if (st.role != "xy") err(r.lineNo,
          s"only xy gates have a profile format yet ('$gate' on ${st.qubit}.${st.role})")
        val qc = m.calib.qubits.getOrElse(st.qubit,
          err(r.lineNo, s"no calibration for '${st.qubit}'"))
        val gd = m.calib.gates.getOrElse(gate, err(r.lineNo,
          s"the calibration defines no gate '$gate'"))
        val pu = m.calib.pulses(gd.pulse)
        val amp = qc.xy.getOrElse(gd.pulse, err(r.lineNo,
          s"${st.qubit} has no amplitude for '${gd.pulse}', which '$gate' plays" +
          (if (qc.xy.isEmpty) ""
           else s" (${qc.xy.keys.toSeq.sorted.mkString(", ")})")))
        val turn = pu.turn.getOrElse(err(r.lineNo,
          s"'$gate' plays '${gd.pulse}', which phases a pair rather than " +
          s"turning ${st.qubit}"))
        val prof = alloc(r.lineNo, p => XyProfile(st.ch, p, pu.waveform,
          amp, qc.frequency, gd.phase, turn,
          Some(s"${st.qubit}.${st.role} $gate")))
        blk.raws(st.i) = r.copy(ops = r.ops.updated(st.k + 1, prof.toString))
        blk.rewrites += ((r.lineNo, gate, prof.toString))

      case st : RoSite =>
        val r = blk.raws(st.i)
        // A probe seeds each resonator's row at its tone; a measure emits no rows.
        if (st.role == "ro_o") for ((qubit, tone) <- st.tones) {
          val qc = m.calib.qubits.getOrElse(qubit,
            err(r.lineNo, s"no calibration for '$qubit'"))
          val gain = qc.roGain.getOrElse(err(r.lineNo,
            s"$qubit has no readout gain ([$qubit.ro] gain)"))
          if (!blk.profs.exists(p => p.ch == st.ch && p.prof == tone))
            blk.profs += RoOutProfile(st.ch, tone, qc.resonator, gain,
              Some(s"$qubit resonator"))
        }
        val keep = r.mnem.drop(st.base.length)
        val mask = "0b" + st.mask.toBinaryString
        val ops  = r.ops.take(st.k) ++ List(st.ch.toString, mask)
        blk.raws(st.i) = r.copy(mnem = "pulse" + keep, ops = ops)
        val from = r.text.substring(r.text.indexOf(r.mnem))
        blk.rewrites += ((r.lineNo, from, (("pulse" + keep) +: ops).mkString(" ")))

      case st : CzSite =>
        val r    = blk.raws(st.i)
        val gate = r.ops(st.k + 1)
        val (a, b) = st.edge
        val gd = m.calib.gates.getOrElse(gate, err(r.lineNo,
          s"the calibration defines no gate '$gate'"))
        val pu = m.calib.pulses(gd.pulse)
        val amp = m.calib.couplings.get(st.edge).flatMap(_.get(gd.pulse))
          .getOrElse(err(r.lineNo,
            s"($a, $b) has no amplitude for '${gd.pulse}', which '$gate' plays"))
        val wf = m.calib.waveforms(pu.waveform)
        val fs = pu.fsim.getOrElse(err(r.lineNo,
          s"'$gate' plays '${gd.pulse}', which turns one qubit rather than " +
          s"acting on ($a, $b)"))
        val prof = alloc(r.lineNo, p => FluxProfile(st.ch, p, pu.waveform,
          amp, wf.duration, fs.swap, fs.cphase, Some(s"$gate $a,$b")))
        blk.raws(st.i) = r.copy(ops = r.ops.updated(st.k + 1, prof.toString))
        blk.rewrites += ((r.lineNo, gate, prof.toString))
    }
  }

  // The waveform table a profile set implies, row index = wave id, in Qab's order.
  private def renderWaveforms(profs : Seq[Profile]) : Seq[String] =
    profs.collect {
      case p : XyProfile   => p.waveform
      case p : FluxProfile => p.waveform
    }.distinct.sorted.map("  " + _)

  private def renderProfiles(profs : Seq[Profile]) : Seq[String] = {
    val head = Seq("ch", "prof", "type")
    val rows = profs.sortBy(p => (p.ch, p.prof)).map(p =>
      (Seq(p.ch.toString, p.prof.toString, p.typeName), p.fields, p.note))
    val width = head.indices.map(c =>
      (head(c).length +: rows.map(_._1(c).length)).max)
    def pad(cells : Seq[String], pre : String) =
      pre + cells.zip(width).map { case (s, w) => s.padTo(w, ' ') }.mkString("  ")
    val bodies = rows.map { case (cells, fs, _) =>
      pad(cells, "  ") + "  " + fs.mkString("  ") }
    val stop = (bodies.map(_.length) :+ 0).max + 2
    val lines = rows.zip(bodies).map { case ((_, _, note), b) =>
      note.fold(b)(n => b.padTo(stop, ' ') + "\"" + n + "\"").replaceAll("\\s+$", "") }
    pad(head, "# ") +: lines
  }

  private def renderMask(mask : BigInt) : String =
    if (mask == 0) "0"
    else (0 until mask.bitLength).filter(mask.testBit)
      .map("u" + _).mkString(" | ")

  private def renderResults(results : collection.Map[Int, String]) : Seq[String] = {
    val rows = results.toSeq.sortBy(_._1)
    val w    = rows.map(r => s"l${r._1}".length).max
    rows.map { case (bit, name) => s"  ${s"l$bit".padTo(w, ' ')}  $name" }
  }

  // Replaces one whole token, padded so the rest of the line keeps its columns.
  private def replaceTok(line : String, from : String, to : String) : String = {
    val m = java.util.regex.Pattern
      .compile("(?<=^|[\\s,])" + java.util.regex.Pattern.quote(from) +
               "(?=$|[\\s,#])")
      .matcher(line)
    if (!m.find()) return line
    val pad = " " * ((from.length - to.length) max 0)
    (line.substring(0, m.start) + to + pad + line.substring(m.end))
      .replaceAll("\\s+$", "")
  }

  private def emit(src : String, blocks : Seq[UnitBuf], mask : String,
                   epilogues : Map[Int, Seq[String]]) : String = {
    val lines  = src.split("\n", -1)
    val byLine = blocks.flatMap(_.rewrites).groupBy(_._1)

    // Generated text, keyed by the 1-based line it precedes.
    val inserts = mutable.Map[Int, Seq[String]]()
    for (blk <- blocks) {
      val end  = blk.endLine.get - 1
      val code = epilogues.getOrElse(blk.unit, Seq.empty) :+ ""
      val wav  = renderWaveforms(blk.profs.toSeq) match {
        case Nil   => Seq.empty[String]
        case names => ".waveforms" +: names :+ ""
      }
      val prof = if (blk.profs.isEmpty) Seq.empty[String]
                 else ".profile" +: renderProfiles(blk.profs.toSeq) :+ ""
      val res  = if (blk.results.isEmpty) Seq.empty[String]
                 else ".result" +: renderResults(blk.results) :+ ""
      val text = code ++ wav ++ prof ++ res ++ Seq(".meta", s"UNIT_MASK = $mask")
      blk.firstKv match {
        case Some(l) => inserts(l) = text :+ ""
        case None =>
          var last = end
          while (last > blk.startLine && lines(last - 1).trim.isEmpty) last -= 1
          inserts(last + 1) = "" +: text
      }
    }

    val out = mutable.ArrayBuffer[String]()
    for (i <- 1 to lines.length) {
      inserts.get(i).foreach(out ++= _)
      out += byLine.get(i).fold(lines(i - 1))(_.foldLeft(lines(i - 1)) {
        case (acc, (_, f, t)) => replaceTok(acc, f, t) })
    }
    inserts.get(lines.length + 1).foreach(out ++= _)
    out.mkString("\n")
  }

  // STOP_PC takes a label or a number, FAULT a fault name or a number.
  private def resolveUnittest(raw : collection.Map[String, (String, Int)],
                              labels : collection.Map[String, Int])
      : Qab.UnitTest = {
    def value(key : String, v : String, ln : Int) : Int = {
      val n = parseNum(v, ln)
      if (n < 0) err(ln, s"$key $n is negative")
      n
    }
    def num(key : String) : Option[Int] =
      raw.get(key).map { case (v, ln) => value(key, v, ln) }
    val stopPc = raw.get("STOP_PC").map { case (v, ln) =>
      labels.getOrElse(v,
        if (isNum(v)) value("STOP_PC", v, ln)
        else err(ln, s"STOP_PC: unknown label '$v'"))
    }
    val fault = raw.get("FAULT").map { case (v, ln) =>
      Isa.faultNames.toMap.getOrElse(v,
        if (isNum(v)) value("FAULT", v, ln)
        else err(ln, s"FAULT: unknown fault '$v' " +
          s"(${Isa.faultNames.map(_._1).mkString(", ")})"))
    }
    Qab.UnitTest(stopPc, num("PULSES"), num("CYCLES").map(_.toLong), fault)
  }

  // UNIT_MASK is `u0 | u1 | ...` or a bare number.
  private def parseMask(v : String, ln : Int, units : Set[Int]) : BigInt =
    v.split('|').map(_.trim).map {
      case t if t.startsWith("u") && t.length > 1 &&
                t.drop(1).forall(_.isDigit) =>
        val u = parseNum(t.drop(1), ln)
        if (u >= Isa.unitMaskBits) err(ln,
          s"$t past the mask's ${Isa.unitMaskBits} units")
        if (units.size > 1 && !units(u)) err(ln,
          s"$t is not a unit of this program " +
          s"(${units.toSeq.sorted.mkString(", ")})")
        BigInt(1) << u
      case t if t.startsWith("0x") =>
        try BigInt(t.drop(2), 16)
        catch { case _ : NumberFormatException =>
          err(ln, s"'$t' is not a number") }
      case t if t.nonEmpty && t.forall(_.isDigit) => BigInt(t)
      case t => err(ln, s"'$t' is neither a unit (u0, u1, ...) nor a number")
    }.foldLeft(BigInt(0))(_ | _)

  private def resolveMeta(raw : collection.Map[String, (String, Int)],
                          units : Set[Int]) : Qab.Meta = {
    val unitId = raw.get("UNIT_ID").map { case (v, ln) =>
      val id = parseNum(v, ln)
      if (id < 0 || id > Isa.unitMax)
        err(ln, s"UNIT_ID $id out of range (0..${Isa.unitMax})")
      id
    }
    val mask = raw.get("UNIT_MASK").map { case (v, ln) =>
      parseMask(v, ln, units) }
    Qab.Meta(unitId, mask)
  }

  def assembleFile(path : String) : Assembled =
    assemble(new String(Files.readAllBytes(Paths.get(path)), UTF_8))

  // Gives an IllegalArgumentException from Isa the source line.
  private def guard[T](lineNo : Int)(f : => T) : T =
    try f catch { case e : IllegalArgumentException =>
      err(lineNo, e.getMessage) }

  private def encode(r : Raw, labels : collection.Map[String, Int]) : Long = {
    def need(n : Int) : Unit =
      if (r.ops.size != n) err(r.lineNo,
        s"${r.mnem} takes $n operand(s), got ${r.ops.size}")
    def bit(k : Int) : Int = parseState(r.ops(k), r.lineNo)
    def num(k : Int) : Int = parseNum(r.ops(k), r.lineNo)
    // A branch target is a label or an explicitly signed relative offset.
    def tgt(k : Int) : Int = {
      val t = r.ops(k)
      if (labels.contains(t)) labels(t) - r.index
      else if (t.startsWith("+") && isNum(t.drop(1))) parseNum(t.drop(1), r.lineNo)
      else if (t.startsWith("-") && isNum(t))         parseNum(t, r.lineNo)
      else if (isNum(t)) err(r.lineNo,
        s"branch target '$t' has no sign; write +$t for a " +
        "relative offset, or use a label")
      else err(r.lineNo, s"unknown label '$t'")
    }

    guard(r.lineNo) {
      r.mnem match {
        case "nop"     => need(0); Isa.nop(r.delta)
        case "pulse"   => need(2); Isa.pulse(r.delta, num(0), num(1))
        case "pulsez"  => need(3); Isa.pulse(r.delta, num(1), num(2), state = bit(0), p = false)
        case "pulsenz" => need(3); Isa.pulse(r.delta, num(1), num(2), state = bit(0), p = true)
        case "shot"    => need(1); Isa.shot(r.delta, tgt(0))
        case "br"      => need(1); Isa.br(r.delta, tgt(0))
        case "brz"     => need(2); Isa.br(r.delta, tgt(1), state = bit(0), p = false)
        case "brnz"    => need(2); Isa.br(r.delta, tgt(1), state = bit(0), p = true)
        case "halt"    => need(0); Isa.halt(r.delta)
        case "haltz"   => need(1); Isa.halt(r.delta, state = bit(0), p = false)
        case "haltnz"  => need(1); Isa.halt(r.delta, state = bit(0), p = true)
        case "set"     => need(1); Isa.setb(r.delta, bit(0), value = true)
        case "setz"    => need(2); Isa.setb(r.delta, bit(1), value = true,  state = bit(0), p = false)
        case "setnz"   => need(2); Isa.setb(r.delta, bit(1), value = true,  state = bit(0), p = true)
        case "clear"   => need(1); Isa.setb(r.delta, bit(0), value = false)
        case "clearz"  => need(2); Isa.setb(r.delta, bit(1), value = false, state = bit(0), p = false)
        case "clearnz" => need(2); Isa.setb(r.delta, bit(1), value = false, state = bit(0), p = true)
        case "readback"   => need(3); Isa.readback(r.delta, num(0), num(1), bit(2))
        case "readbackz"  => need(4)
          Isa.readback(r.delta, num(1), num(2), bit(3), state = bit(0), p = false)
        case "readbacknz" => need(4)
          Isa.readback(r.delta, num(1), num(2), bit(3), state = bit(0), p = true)
        case "sel"     => need(1); r.ops(0) match {
          case "all" => Isa.sel(r.delta, Isa.selAll)
          case "any" => Isa.sel(r.delta, Isa.selAny)
          case _     => Isa.sel(r.delta, num(0))
        }
        case "mov"     => need(2); Isa.mov(r.delta, bit(0), bit(1))
        case "movn"    => need(2); Isa.mov(r.delta, bit(0), bit(1), p = false)
        case "xor"     => need(2); Isa.mov(r.delta, bit(0), bit(1), xor = true)
        case "xorn"    => need(2); Isa.mov(r.delta, bit(0), bit(1), xor = true, p = false)
        case "rz"      => need(2); Isa.rz(r.delta, num(0), num(1))
        case "rzz"     => need(3); Isa.rzc(r.delta, num(1), num(2), state = bit(0), p = false)
        case "rznz"    => need(3); Isa.rzc(r.delta, num(1), num(2), state = bit(0), p = true)
        case "undef"   => need(0); Isa.undef(r.delta)
        case "publish" => err(r.lineNo,
          "publish is retired: writing a global bit is " +
          "the publish (set/clear gN)")
        case m         => err(r.lineNo, s"unknown mnemonic '$m'")
      }
    }
  }

  /** Program listing in the grammar; the inverse of the parser. */
  def disasm(words : Seq[Long]) : String =
    words.map(w => Isa.disasm(w)).mkString("\n")

  // A unit's full listing; `numbered` appends each pc as a comment.
  def disasm(words : Seq[Long], symbols : Map[String, Int],
             unittest : Option[Qab.UnitTest] = None,
             meta : Option[Qab.Meta] = None,
             profiles : Seq[Profile] = Nil,
             results : Seq[(Int, String)] = Nil,
             waves : Seq[String] = Nil,
             numbered : Boolean = false) : String = {
    val byPc = symbols.groupBy(_._2).map { case (pc, m) =>
      pc -> m.keys.toSeq.sorted }
    val indent = if (symbols.isEmpty) "" else "    "
    val sb = new StringBuilder
    for ((w, i) <- words.zipWithIndex) {
      byPc.get(i).foreach(_.foreach(n => sb ++= s"$n:\n"))
      val line = indent + Isa.disasm(w, o => {
        val t = i + o
        byPc.get(t).flatMap(_.headOption)
          .getOrElse((if (o >= 0) "+" else "") + o)
      })
      sb ++= (if (numbered) f"$line%-28s # pc $i" else line)
      sb ++= "\n"
    }
    byPc.get(words.size).foreach(_.foreach(n => sb ++= s"$n:\n"))
    val base = sb.toString.stripSuffix("\n")

    def block(name : String, kv : Seq[(String, String)]) : String =
      if (kv.isEmpty) ""
      else s"\n\n$name\n" +
        kv.map { case (k, v) => s"${k.padTo(7, ' ')} = $v" }.mkString("\n")

    def pcName(pc : Int) =
      byPc.get(pc).flatMap(_.headOption).getOrElse(pc.toString)
    val utKv = unittest.toSeq.flatMap { ut =>
      ut.stopPc.map(v => "STOP_PC" -> pcName(v)).toSeq ++
      ut.pulses.map(v => "PULSES" -> v.toString) ++
      ut.cycles.map(v => "CYCLES" -> v.toString) ++
      ut.fault.map(f => "FAULT" ->
        Isa.faultNames.find(_._2 == f).map(_._1).getOrElse(f.toString))
    }
    val metaKv = meta.toSeq.flatMap(m =>
      m.unitId.map(v => "UNIT_ID" -> v.toString).toSeq ++
      m.unitMask.map(v => "UNIT_MASK" -> renderMask(v)))

    val wavesBlock =
      if (waves.isEmpty) ""
      else "\n\n.waveforms\n" + waves.map("  " + _).mkString("\n")
    val profileBlock =
      if (profiles.isEmpty) ""
      else "\n\n.profile\n" + renderProfiles(profiles).mkString("\n")
    val resultBlock =
      if (results.isEmpty) ""
      else "\n\n.result\n" + renderResults(results.toMap).mkString("\n")

    base + wavesBlock + profileBlock + resultBlock +
      block(".unittest", utKv) + block(".meta", metaKv)
  }

  private case class Cli(mode : String = "", in : String = "",
                         out : String = "", numbered : Boolean = false,
                         system : String = "")

  private val cli = {
    val b = scopt.OParser.builder[Cli]
    import b._
    scopt.OParser.sequence(
      programName("qpx-ee asm"),
      cmd("assemble")
        .action((_, c) => c.copy(mode = "assemble"))
        .text("assemble a .qas source to a .qab binary")
        .children(
          arg[String]("<in.qas>").action((v, c) => c.copy(in = v)),
          opt[String]('o', "out").required().valueName("<out.qab>")
            .action((v, c) => c.copy(out = v))),
      cmd("lower")
        .action((_, c) => c.copy(mode = "lower"))
        .text("lower a .qgs to .qas: resolve gates against the machine and " +
              "generate the .profile table")
        .children(
          arg[String]("<in.qgs>").action((v, c) => c.copy(in = v)),
          opt[String]('r', "system").required().valueName("<system.toml>")
            .action((v, c) => c.copy(system = v))
            .text("the machine: it pins the wiring and the calibration " +
                  "every gate is resolved against, and its d_pub sizes " +
                  "the generated stop barrier"),
          opt[String]('o', "out").valueName("<out.qas>")
            .action((v, c) => c.copy(out = v))
            .text("write here instead of stdout")),
      cmd("disasm")
        .action((_, c) => c.copy(mode = "disasm"))
        .text("print a .qab back in the assembly grammar, labels recovered")
        .children(
          arg[String]("<in.qab>").action((v, c) => c.copy(in = v)),
          opt[Unit]('n', "numbered").action((_, c) => c.copy(numbered = true))
            .text("append each line's pc as a comment")),
      help('h', "help"),
      checkConfig(c => if (c.mode.isEmpty) failure("a command is required")
                       else success)
    )
  }

  def main(args : Array[String]) : Unit =
    try run(args)
    catch {
      case e : java.nio.file.NoSuchFileException =>
        Console.err.println(s"qpx-ee asm: ${e.getFile}: no such file")
        sys.exit(1)
      case e @ (_ : AsmError | _ : ConfigError | _ : java.io.IOException |
                _ : IllegalArgumentException) =>
        Console.err.println(
          s"qpx-ee asm: ${e.getMessage.stripPrefix("requirement failed: ")}")
        sys.exit(1)
    }

  private def run(args : Array[String]) : Unit =
    scopt.OParser.parse(cli, args, Cli()) match {
      case Some(c) if c.mode == "assemble" =>
        val a = assembleFile(c.in)
        Files.write(Paths.get(c.out), Qab.write(a.container))
        val each = a.units.map(u => s"unit ${u.unit}: ${u.words.size}")
        println(s"assembled ${c.in} -> ${c.out} " +
          s"(${a.units.size} unit(s), instructions ${each.mkString(", ")})")
      case Some(c) if c.mode == "lower" =>
        val src = new String(Files.readAllBytes(Paths.get(c.in)), UTF_8)
        val txt = lower(src, Machine.read(c.system))
        if (c.out.isEmpty) print(txt)
        else {
          Files.write(Paths.get(c.out), txt.getBytes(UTF_8))
          println(s"lowered ${c.in} -> ${c.out}")
        }
      case Some(c) =>
        val container = Qab.read(Files.readAllBytes(Paths.get(c.in)))
        val decs = container.decoders.map(d =>
          s".decoder ${d.segment} ${d.model}\n${d.text}\n.end")
        println((decs ++ container.units.map(u =>
          unitBlock(u.unit, disasm(u.words, u.symbols, u.unittest, u.meta,
                    u.profiles, u.results, u.waves, c.numbered))
            .stripSuffix("\n"))).mkString("\n\n"))
      case None =>
        sys.exit(2)
    }
}
