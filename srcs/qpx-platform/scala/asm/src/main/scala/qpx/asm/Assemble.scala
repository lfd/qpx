// SPDX-License-Identifier: GPL-2.0-only
// A source of the raw machine as a container: code as words, .unittest,
// .meta with numeric keys and .chunk hexdumps, the inverse of Disasm.

package qpx.asm

import scala.collection.mutable

import qpx.qab.{Chunk, Decoder, SystemImage, UnitImage}
import Source.{err, isNum, parseNum, parseWord}

object Assemble {
  private def bytesOf(words : Seq[Long]) : Seq[Byte] =
    words.flatMap(w => (0 until 4).map(i => ((w >> (8 * i)) & 0xff).toByte))

  def image(src : String) : SystemImage = {
    val blocks = Source.blocks(src)
    val ut     = blocks.unittest.map { sec =>
      val raw = mutable.LinkedHashMap[String, (String, Int)]()
      for (Source.Line(lineNo, s) <- sec.lines)
        Body.keyValue(s, lineNo, ".unittest", Body.unittestKeys, raw, true)
      Body.unittest(raw, Map(), Nil)
    }
    SystemImage(blocks.units.map(unit), ut.filterNot(_.isEmpty),
      blocks.decoders.map(d =>
        Decoder(d.segment, d.model, d.lines.map(_.text).mkString("\n"))))
  }

  private def unit(b : Source.UnitBlock) : UnitImage = {
    val words  = mutable.ArrayBuffer[Long]()
    val labels = mutable.LinkedHashMap[String, Int]()
    val ut     = mutable.LinkedHashMap[String, (String, Int)]()
    val meta   = mutable.LinkedHashMap[Int, Long]()
    val chunks = mutable.ArrayBuffer[Chunk]()
    val seen   = mutable.Set[String]()
    var section = Option.empty[String]
    var chunk   = Option.empty[(Int, mutable.ArrayBuffer[Byte])]

    def close() : Unit = chunk.foreach { case (t, bs) =>
      chunks += Chunk(t, bs.toVector); chunk = None }

    for (Source.Line(lineNo, s) <- b.lines) {
      if (s.startsWith(".")) {
        close()
        s.split("\\s+").toList match {
          case (d @ (".unittest" | ".meta")) :: Nil =>
            if (seen(d)) err(lineNo, s"duplicate section $d in .unit ${b.unit}")
            seen += d
            section = Some(d)
          case toks @ (".chunk" :: _) =>
            chunk   = Some(Body.chunkType(toks, lineNo) -> mutable.ArrayBuffer[Byte]())
            section = Some(".chunk")
          case d :: _ => err(lineNo, s"unknown directive '$d'")
          case Nil    => ()
        }
      } else section match {
        case None =>
          val rest = Body.labels(s, lineNo, words.size, labels)
          if (rest.nonEmpty) rest.split("\\s+") match {
            case Array(w) => words += parseWord(w, lineNo)
            case _        => err(lineNo, "expected one word per line")
          }
        case Some(".unittest") =>
          Body.keyValue(s, lineNo, ".unittest", Body.unittestKeys, ut, true)
        case Some(".meta") =>
          val eq = s.indexOf('=')
          val k  = if (eq < 0) "" else s.take(eq).trim
          val v  = if (eq < 0) "" else s.drop(eq + 1).trim
          if (!isNum(k) || v.isEmpty) err(lineNo, "expected 'KEY = value' in .meta")
          val key = parseNum(k, lineNo)
          if (meta.contains(key)) err(lineNo, s"duplicate .meta key '$k'")
          meta(key) = parseWord(v, lineNo)
        case Some(_) =>
          Body.hexRow(s, lineNo, chunk.get._2)
      }
    }
    close()

    UnitImage(b.machine, b.unit, bytesOf(words.toSeq), labels.toMap,
              if (ut.isEmpty) None else Some(Body.unittest(ut, labels, Nil)),
              meta.toSeq, chunks.toSeq)
  }
}
