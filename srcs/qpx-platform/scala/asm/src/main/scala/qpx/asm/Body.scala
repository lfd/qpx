// SPDX-License-Identifier: GPL-2.0-only
// What every machine's unit block shares: labels in front of the code, and
// the KEY = value sections, .unittest with the container's keys among them.

package qpx.asm

import scala.collection.mutable

import qpx.qab.{Format, UnitTest}
import Source.{err, isNum, labelRe, parseNum}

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

  // One `KEY = value` line of section `sec`, its key one of `keys`.
  def keyValue(s : String, lineNo : Int, sec : String, keys : Set[String],
               into : mutable.Map[String, (String, Int)]) : Unit = {
    val eq    = s.indexOf('=')
    val key   = if (eq < 0) s.trim else s.take(eq).trim
    val value = if (eq < 0) ""     else s.drop(eq + 1).trim
    if (eq < 0 || key.isEmpty || value.isEmpty || key.contains(' '))
      err(lineNo, s"expected 'KEY = value' in $sec")
    if (!keys(key)) err(lineNo, s"unknown $sec key '$key' " +
      s"(${keys.toSeq.sorted.mkString(", ")})")
    if (into.contains(key)) err(lineNo, s"duplicate $sec key '$key'")
    into(key) = (value, lineNo)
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
    UnitTest(stopPc, num("PULSES"), num("CYCLES").map(_.toLong), fault)
  }
}
