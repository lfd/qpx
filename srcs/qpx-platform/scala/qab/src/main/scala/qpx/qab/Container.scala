// SPDX-License-Identifier: GPL-2.0-only
// The .qab container: the frame, the system chunks and the generic unit
// chunks. A machine's own chunks pass through undecoded.

package qpx.qab

import scala.collection.mutable

object Format {
  val systemMagic = 0x31424151L           // "QAB1"
  val unitMagic   = 0x32424151L           // "QAB2"
  val machineLen  = 8
  val machineBase = 0x80                  // unit chunk types from here are the machine's

  val SYS_UNIT     = 0
  val SYS_UNITTEST = 1
  val SYS_DECODER  = 2
  val systemChunks : Seq[(String, Int)] = Seq(
    "UNIT" -> SYS_UNIT, "UNITTEST" -> SYS_UNITTEST, "DECODER" -> SYS_DECODER)

  val CODE     = 0
  val SYMTAB   = 1
  val UNITTEST = 2
  val META     = 3
  val unitChunks : Seq[(String, Int)] = Seq(
    "CODE" -> CODE, "SYMTAB" -> SYMTAB, "UNITTEST" -> UNITTEST, "META" -> META)

  val UT_STOP_PC = 0
  val UT_PULSES  = 1
  val UT_CYCLES  = 2
  val UT_FAULT   = 3
  val utKeys : Seq[(String, Int)] = Seq(
    "STOP_PC" -> UT_STOP_PC, "PULSES" -> UT_PULSES,
    "CYCLES" -> UT_CYCLES, "FAULT" -> UT_FAULT)
}

case class Chunk(typ : Int, payload : Seq[Byte])

/** The declared expectations of a run; an undeclared field is unchecked. */
case class UnitTest(stopPc : Option[Int]  = None, pulses : Option[Int] = None,
                    cycles : Option[Long] = None, fault : Option[Int] = None,
                    other : Seq[(Int, Long)] = Nil) {
  def isEmpty : Boolean =
    stopPc.isEmpty && pulses.isEmpty && cycles.isEmpty && fault.isEmpty &&
    other.isEmpty
  def entries : Seq[(Int, Long)] =
    stopPc.map(v => Format.UT_STOP_PC -> v.toLong).toSeq ++
    pulses.map(v => Format.UT_PULSES -> v.toLong) ++
    cycles.map(v => Format.UT_CYCLES -> v) ++
    fault.map(v => Format.UT_FAULT -> v.toLong) ++
    other
}

object UnitTest {
  def of(entries : Seq[(Int, Long)]) : UnitTest =
    entries.foldLeft(UnitTest()) { case (ut, (k, v)) => k match {
      case Format.UT_STOP_PC => ut.copy(stopPc = Some(v.toInt))
      case Format.UT_PULSES  => ut.copy(pulses = Some(v.toInt))
      case Format.UT_CYCLES  => ut.copy(cycles = Some(v))
      case Format.UT_FAULT   => ut.copy(fault  = Some(v.toInt))
      case _                 => ut.copy(other = ut.other :+ (k -> v))
    }}
}

/** A map for the decoder on a mirror segment, carried verbatim. */
case class Decoder(segment : Int, model : String, text : String)

/** One unit's program. `chunks` holds the machine's own, type 0x80 and up. */
case class UnitImage(machine : String, unit : Int, code : Seq[Byte],
                     symbols : Map[String, Int] = Map(),
                     unittest : Option[UnitTest] = None,
                     meta : Seq[(Int, Long)] = Nil,
                     chunks : Seq[Chunk] = Nil) {
  def chunk(typ : Int) : Option[Seq[Byte]] =
    chunks.find(_.typ == typ).map(_.payload)
}

case class SystemImage(units : Seq[UnitImage],
                       unittest : Option[UnitTest] = None,
                       decoders : Seq[Decoder] = Nil)

object Container {
  import Format._

  private def kvBytes(entries : Seq[(Int, Long)]) : Buf = {
    val b = new Buf
    b.count(entries) { case (k, v) => b.u32(k).u32(v) }
  }

  private def kvEntries(r : Rd) : Seq[(Int, Long)] =
    r.count {
      val key = r.int()
      key -> r.u32()
    }

  private def symBytes(symbols : Map[String, Int]) : Buf = {
    val b = new Buf
    b.count(symbols.toSeq.sortBy(e => (e._2, e._1))) {
      case (name, pc) => b.u32(pc).str(name)
    }
  }

  private def unitBytes(u : UnitImage) : Buf = {
    val b = new Buf().u32(unitMagic).strN(u.machine, machineLen).u32(u.unit)
    b.chunk(CODE, u.code)
    if (u.symbols.nonEmpty) b.chunk(SYMTAB, symBytes(u.symbols))
    u.unittest.filterNot(_.isEmpty)
      .foreach(ut => b.chunk(UNITTEST, kvBytes(ut.entries)))
    if (u.meta.nonEmpty) b.chunk(META, kvBytes(u.meta))
    for (c <- u.chunks) {
      require(c.typ >= machineBase,
        s"qab: chunk type ${c.typ} is not the machine's to define")
      b.chunk(c.typ, c.payload)
    }
    b
  }

  /** A unit image: what is loaded onto a unit, and what a UNIT chunk holds. */
  def write(u : UnitImage) : Array[Byte] = unitBytes(u).toArray

  def write(s : SystemImage) : Array[Byte] = {
    val b = new Buf().u32(systemMagic)
    for (u <- s.units) b.chunk(SYS_UNIT, unitBytes(u))
    s.unittest.filterNot(_.isEmpty)
      .foreach(ut => b.chunk(SYS_UNITTEST, kvBytes(ut.entries)))
    for (d <- s.decoders)
      b.chunk(SYS_DECODER, new Buf().u32(d.segment).str(d.model).str(d.text))
    b.toArray
  }

  /** The chunks of one stream, in order: (type, payload offset, size). */
  private def walk(bytes : Array[Byte], from : Int, until : Int)
      : Seq[(Int, Int, Int)] = {
    val out = mutable.ArrayBuffer[(Int, Int, Int)]()
    val r   = new Rd(bytes, from)
    while (r.at + 8 <= until) {
      val typ  = r.int()
      val size = r.int()
      require(size >= 0 && size <= until - r.at,
        s"qab: chunk $typ at ${r.at - 8} overruns its stream " +
        "(stale artifact? rebuild)")
      out += ((typ, r.at, size))
      r.at += size
      r.pad()
    }
    out.toSeq
  }

  private val unitHeader = 8 + machineLen

  private def unitAt(bytes : Array[Byte], from : Int, until : Int) : UnitImage = {
    val r = new Rd(bytes, from)
    require(from + unitHeader <= until && r.u32() == unitMagic,
      "qab: not a unit image (stale artifact? rebuild)")
    var u = UnitImage(r.strN(machineLen), r.int(), Nil)
    for ((typ, off, size) <- walk(bytes, from + unitHeader, until)) {
      val c = new Rd(bytes, off)
      typ match {
        case CODE     => u = u.copy(code = bytes.slice(off, off + size).toVector)
        case SYMTAB   =>
          u = u.copy(symbols = c.count {
            val pc = c.int()
            c.str() -> pc
          }.toMap)
        case UNITTEST => u = u.copy(unittest = Some(UnitTest.of(kvEntries(c))))
        case META     => u = u.copy(meta = kvEntries(c))
        case t if t >= machineBase =>
          u = u.copy(chunks = u.chunks :+
            Chunk(t, bytes.slice(off, off + size).toVector))
        case _        =>
      }
    }
    u
  }

  /** Read either image; a unit image answers as a system of one. */
  def read(bytes : Array[Byte]) : SystemImage = {
    require(bytes.length >= 4, "not a qab container")
    val head = new Rd(bytes).u32()

    if (head == unitMagic)
      return SystemImage(Seq(unitAt(bytes, 0, bytes.length)))

    require(head == systemMagic, "not a qab container")
    val top = walk(bytes, 4, bytes.length)
    SystemImage(
      top.collect { case (SYS_UNIT, off, size) => unitAt(bytes, off, off + size) },
      top.collectFirst { case (SYS_UNITTEST, off, _) =>
        UnitTest.of(kvEntries(new Rd(bytes, off))) },
      top.collect { case (SYS_DECODER, off, _) =>
        val r = new Rd(bytes, off)
        Decoder(r.int(), r.str(), r.str()) })
  }
}
