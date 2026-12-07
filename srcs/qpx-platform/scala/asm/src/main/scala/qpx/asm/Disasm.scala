// SPDX-License-Identifier: GPL-2.0-only
// A container as source text: .decoder and .unit blocks, labels, .unittest
// and .meta, and what the machine does not render as .chunk hexdumps.

package qpx.asm

import scala.collection.mutable

import qpx.qab.{SystemImage, UnitImage, UnitTest}

/** What a machine renders of a unit besides its code. */
case class Rendered(sections : Seq[String] = Nil,
                    meta : Seq[(String, String)] = Nil,
                    covered : Set[Int] = Set())

/** A machine's part of the text: its code, its names and its own chunks. */
trait Machine {
  def name : String
  def faults : Seq[(String, Int)] = Nil
  def metaKeys : Seq[(String, Int)] = Nil

  // The code lines; a label stands in front of its pc.
  def code(words : Seq[Long], symbols : Map[String, Int],
           numbered : Boolean) : Seq[String] =
    Disasm.words(words, symbols, numbered)

  // The unit's own sections and .meta entries, and the chunk types they hold.
  def render(u : UnitImage) : Rendered
}

/** A machine nothing is known of: its code as words, its chunks as hexdumps. */
class RawMachine(val name : String) extends Machine {
  def render(u : UnitImage) : Rendered = Rendered()
}

object Disasm {
  // CODE holds little-endian 32-bit words.
  def wordsOf(code : Seq[Byte]) : Seq[Long] =
    code.grouped(4).map(_.zipWithIndex.map { case (b, i) =>
      (b & 0xffL) << (8 * i) }.sum).toSeq

  def labelsAt(symbols : Map[String, Int]) : Map[Int, Seq[String]] =
    symbols.groupBy(_._2).map { case (pc, m) => pc -> m.keys.toSeq.sorted }

  def words(ws : Seq[Long], symbols : Map[String, Int],
            numbered : Boolean) : Seq[String] = {
    val at  = labelsAt(symbols)
    val out = mutable.ArrayBuffer[String]()
    for ((w, i) <- ws.zipWithIndex) {
      at.get(i).foreach(_.foreach(n => out += s"$n:"))
      val line = f"    0x$w%08x"
      out += (if (numbered) f"$line%-28s # pc $i" else line)
    }
    at.get(ws.size).foreach(_.foreach(n => out += s"$n:"))
    out.toSeq
  }

  // A KEY = value section after a blank line; nothing when empty.
  def section(name : String, kv : Seq[(String, String)]) : Seq[String] =
    if (kv.isEmpty) Nil
    else "" +: name +: kv.map { case (k, v) => s"${k.padTo(7, ' ')} = $v" }

  // STOP_PC by its label, FAULT by its name, where there is one.
  def unittest(ut : UnitTest, symbols : Map[String, Int],
               faults : Seq[(String, Int)]) : Seq[(String, String)] = {
    val at = labelsAt(symbols)
    def pcName(pc : Int) = at.get(pc).flatMap(_.headOption).getOrElse(pc.toString)
    ut.stopPc.map(v => "STOP_PC" -> pcName(v)).toSeq ++
    ut.pulses.map(v => "PULSES" -> v.toString) ++
    ut.cycles.map(v => "CYCLES" -> v.toString) ++
    ut.fault.map(f => "FAULT" ->
      faults.find(_._2 == f).map(_._1).getOrElse(f.toString)) ++
    ut.other.map { case (k, v) => f"0x$k%x" -> v.toString }
  }

  def meta(entries : Seq[(Int, Long)],
           keys : Seq[(String, Int)]) : Seq[(String, String)] =
    entries.map { case (k, v) =>
      keys.find(_._2 == k).map(_._1).getOrElse(f"0x$k%x") -> v.toString }

  def hexdump(bytes : Seq[Byte]) : Seq[String] = {
    def hex(s : Seq[Byte]) = s.map(b => f"${b & 0xff}%02x").mkString(" ")
    bytes.grouped(16).zipWithIndex.map { case (row, i) =>
      val (lo, hi) = row.splitAt(8)
      f"    ${i * 16}%04x  ${hex(lo)}" + (if (hi.nonEmpty) "  " + hex(hi) else "")
    }.toSeq
  }

  def unit(u : UnitImage, m : Machine, numbered : Boolean) : String = {
    val r     = m.render(u)
    val rest  = u.chunks.filterNot(c => r.covered(c.typ))
    val lines = m.code(wordsOf(u.code), u.symbols, numbered) ++ r.sections ++
      section(".unittest",
              u.unittest.toSeq.flatMap(unittest(_, u.symbols, m.faults))) ++
      section(".meta", meta(u.meta, m.metaKeys) ++ r.meta) ++
      rest.flatMap(c => "" +: f".chunk 0x${c.typ}%x" +: hexdump(c.payload))
    (s".unit ${u.unit} ${u.machine}" +: lines :+ ".end").mkString("\n")
  }

  def text(s : SystemImage, machine : String => Machine,
           numbered : Boolean = false) : String =
    (s.unittest.filterNot(_.isEmpty).map(ut =>
       section(".unittest", unittest(ut, Map(), Nil)).tail.mkString("\n")).toSeq ++
     s.decoders.map(d => s".decoder ${d.segment} ${d.model}\n${d.text}\n.end") ++
     s.units.map(u => unit(u, machine(u.machine), numbered))).mkString("\n\n") + "\n"
}
