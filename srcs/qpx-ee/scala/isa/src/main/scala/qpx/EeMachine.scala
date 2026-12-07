// SPDX-License-Identifier: GPL-2.0-only
// The engine as a machine of the platform's disassembler: its code and its own chunks.

package qpx

import qpx.asm.Rendered
import qpx.qab.UnitImage

object EeMachine extends qpx.asm.Machine {
  val name = Qab.machine
  override val faults   = Isa.faultNames
  override val metaKeys = Qab.metaKeys

  override def code(words : Seq[Long], symbols : Map[String, Int],
                    numbered : Boolean) : Seq[String] =
    Asm.codeLines(words, symbols, numbered)

  override def render(u : UnitImage) : Rendered = {
    val img = Qab.imageOf(u)
    Rendered(Asm.sectionLines(img.profiles, img.results, img.waves),
             img.meta.flatMap(_.unitMask).map(m => "UNIT_MASK" -> Asm.renderMask(m)).toSeq,
             Qab.chunks.map(_._2).toSet)
  }
}
