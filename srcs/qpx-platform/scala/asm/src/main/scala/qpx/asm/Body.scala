// SPDX-License-Identifier: GPL-2.0-only
// What every machine's unit block shares: labels in front of the code, and
// the KEY = value sections, .unittest with the container's keys among them,
// and the .chunk hexdumps.

package qpx.asm

import scala.collection.mutable

import qpx.qab.{Format, UnitTest}
import Source.{err, isNum, labelRe, parseNum, parseWord}

object Body {
  val unittestKeys : Set[String] = Format.utKeys.map(_._1).toSet

  // Leading labels each name `at`, the index of what follows; returns the rest of the line.
  def labels(line : String, lineNo : Int, at : Int,
             into : mutable.Map[String, Int]) : String = {
    var s    = line
    var more = true
    while (more) s match {
      case labelRe(name, rest) =>
        if (into.contains(name)) err(lineNo, s"duplicate label '$name'")
        into(name) = at
        s = rest.trim
      case _ => more = false
    }
    s
  }

  // One `KEY = value` line of section `sec`, its key one of `keys` or, if `numeric`, a number.
  def keyValue(s : String, lineNo : Int, sec : String, keys : Set[String],
               into : mutable.Map[String, (String, Int)],
               numeric : Boolean = false) : Unit = {
    val eq    = s.indexOf('=')
    val key   = if (eq < 0) s.trim else s.take(eq).trim
    val value = if (eq < 0) ""     else s.drop(eq + 1).trim
    if (eq < 0 || key.isEmpty || value.isEmpty || key.contains(' '))
      err(lineNo, s"expected 'KEY = value' in $sec")
    if (!keys(key) && !(numeric && isNum(key)))
      err(lineNo, s"unknown $sec key '$key' " +
      s"(${keys.toSeq.sorted.mkString(", ")})")
    if (into.contains(key)) err(lineNo, s"duplicate $sec key '$key'")
    into(key) = (value, lineNo)
  }

  // The type of a `.chunk TYPE` directive; the machine defines it.
  def chunkType(toks : List[String], lineNo : Int) : Int = toks match {
    case _ :: t :: Nil =>
      val typ = parseNum(t, lineNo)
      if (typ < Format.machineBase) err(lineNo,
        f".chunk 0x$typ%x is not the machine's to define " +
        f"(0x${Format.machineBase}%x and up)")
      typ
    case _ => err(lineNo, ".chunk takes a type")
  }

  // One hexdump row of a .chunk, its offset where `into` ends, appended to `into`.
  def hexRow(s : String, lineNo : Int, into : mutable.ArrayBuffer[Byte]) : Unit = {
    val toks = s.split("\\s+").toList
    val off  = try Integer.parseInt(toks.head, 16)
               catch { case _ : NumberFormatException =>
                 err(lineNo, s"'${toks.head}' is not an offset") }
    if (off != into.size) err(lineNo, f"offset 0x$off%x, expected 0x${into.size}%x")
    if (toks.tail.size > 16) err(lineNo, "more than 16 bytes in a row")
    for (t <- toks.tail) {
      if (!t.matches("[0-9a-fA-F]{2}")) err(lineNo, s"'$t' is not a byte")
      into += Integer.parseInt(t, 16).toByte
    }
  }

  // STOP_PC takes a label or a number, FAULT a name of `faults` or a number.
  def unittest(raw : collection.Map[String, (String, Int)],
               labels : collection.Map[String, Int],
               faults : Seq[(String, Int)]) : UnitTest = {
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
      faults.toMap.getOrElse(v,
        if (isNum(v)) value("FAULT", v, ln)
        else err(ln, s"FAULT: unknown fault '$v' " +
          s"(${faults.map(_._1).mkString(", ")})"))
    }
    val other = mutable.LinkedHashMap[Int, Long]()
    for ((k, (v, ln)) <- raw if isNum(k)) {
      val key = parseNum(k, ln)
      if (key < 0) err(ln, s".unittest key $k is negative")
      Format.utKeys.find(_._2 == key).foreach(n =>
        err(ln, s".unittest key $k is ${n._1}"))
      if (other.contains(key)) err(ln, s"duplicate .unittest key '$k'")
      other(key) = parseWord(v, ln)
    }
    UnitTest(stopPc, num("PULSES"), num("CYCLES").map(_.toLong), fault,
             other.toSeq)
  }
}
