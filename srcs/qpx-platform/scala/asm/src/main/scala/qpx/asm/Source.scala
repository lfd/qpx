// SPDX-License-Identifier: GPL-2.0-only
// What every machine's assembly source shares: lines with # comments,
// numbers, the blocks .unit N machine and .decoder N model, each up to .end,
// and the system's .unittest outside them.

package qpx.asm

import scala.collection.mutable

/** An assembly error with a source location already in the message. */
class AsmError(msg : String) extends Exception(msg)

object Source {
  val wordMax = 0xffffffffL

  val labelRe = """^([A-Za-z_][A-Za-z0-9_]*):(.*)$""".r
  private val numRe = """-?(?:0x[0-9a-fA-F]+|0b[01]+|\d+)""".r

  def isNum(t : String) : Boolean = numRe.pattern.matcher(t).matches

  def err(lineNo : Int, msg : String) : Nothing =
    throw new AsmError(s"line $lineNo: $msg")

  def parseNum(t : String, lineNo : Int) : Int = {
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

  def parseWord(t : String, lineNo : Int) : Long = {
    val v =
      try if (t.startsWith("0x"))      java.lang.Long.parseLong(t.drop(2), 16)
          else if (t.startsWith("0b")) java.lang.Long.parseLong(t.drop(2), 2)
          else t.toLong
      catch { case _ : NumberFormatException =>
        err(lineNo, s"'$t' is not a word") }
    if (v < 0 || v > wordMax) err(lineNo, f"word $t out of range (0..0x$wordMax%x)")
    v
  }

  /** A non-empty line of a block, its comment removed and trimmed. */
  case class Line(no : Int, text : String)

  case class UnitBlock(unit : Int, machine : String, head : Int, end : Int,
                       lines : Seq[Line])

  case class DecoderBlock(segment : Int, model : String, head : Int, end : Int,
                          lines : Seq[Line])

  case class Section(head : Int, lines : Seq[Line])

  case class Blocks(units : Seq[UnitBlock], decoders : Seq[DecoderBlock],
                    unittest : Option[Section])

  private class Open(val unit : Boolean, val id : Int, val arg : String,
                     val head : Int) {
    val lines = mutable.ArrayBuffer[Line]()
    def name : String = (if (unit) ".unit " else ".decoder ") + id
  }

  def blocks(src : String) : Blocks = {
    val units = mutable.ArrayBuffer[UnitBlock]()
    val decs  = mutable.ArrayBuffer[DecoderBlock]()
    var open  = Option.empty[Open]
    var ut    = Option.empty[(Int, mutable.ArrayBuffer[Line])]
    var inUt  = false

    def opening(kind : String, idTok : String, arg : String,
                lineNo : Int) : Unit = {
      val id = parseNum(idTok, lineNo)
      if (id < 0) err(lineNo, s"$kind $id is negative")
      open.foreach(o => err(lineNo, s"${o.name}: missing .end"))
      val seen = if (kind == ".unit") units.exists(_.unit == id)
                 else decs.exists(_.segment == id)
      if (seen) err(lineNo, s"duplicate $kind $id")
      open = Some(new Open(kind == ".unit", id, arg, lineNo))
      inUt = false
    }

    for ((raw, i) <- src.split("\n", -1).zipWithIndex) {
      val lineNo = i + 1
      val hash   = raw.indexOf('#')
      val s      = (if (hash >= 0) raw.substring(0, hash) else raw).trim
      if (s.nonEmpty) s.split("\\s+").toList match {
        case ".unit" :: id :: machine :: Nil => opening(".unit", id, machine, lineNo)
        case ".unit" :: _ => err(lineNo, ".unit takes a unit id and a machine")
        case ".decoder" :: seg :: model :: Nil =>
          opening(".decoder", seg, model, lineNo)
        case ".decoder" :: _ => err(lineNo, ".decoder takes a segment and a model")
        case ".end" :: Nil =>
          val o = open.getOrElse(err(lineNo,
            ".end outside a .unit or .decoder block"))
          if (o.unit) units += UnitBlock(o.id, o.arg, o.head, lineNo, o.lines.toSeq)
          else decs += DecoderBlock(o.id, o.arg, o.head, lineNo, o.lines.toSeq)
          open = None
        case ".end" :: _ => err(lineNo, ".end takes no operands")
        case ".unittest" :: Nil if open.isEmpty =>
          if (ut.isDefined) err(lineNo, "duplicate system .unittest")
          ut   = Some(lineNo -> mutable.ArrayBuffer[Line]())
          inUt = true
        case d :: _ if open.exists(!_.unit) && d.startsWith(".") =>
          err(lineNo, s"${open.get.name}: missing .end")
        case d :: _ if open.isEmpty && inUt && !d.startsWith(".") =>
          ut.get._2 += Line(lineNo, s)
        case d :: _ if open.isEmpty =>
          if (d.startsWith(".")) err(lineNo, s"$d outside a .unit block")
          else err(lineNo, "code outside a .unit block")
        case _ => open.get.lines += Line(lineNo, s)
      }
    }

    open.foreach(o => err(o.head, s"${o.name}: missing .end"))
    if (units.isEmpty)
      throw new AsmError("no .unit block: a program must declare its unit")
    Blocks(units.toSeq, decs.toSeq,
           ut.map { case (head, ls) => Section(head, ls.toSeq) })
  }
}
