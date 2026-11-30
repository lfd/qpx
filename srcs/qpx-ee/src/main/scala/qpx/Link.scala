// SPDX-License-Identifier: GPL-2.0-only
// The ideal link: every unit's segment delayed onto every unit's committed
// view. A write at tick T reads new on every unit at exactly T+dPub, the
// writer included; one instance serves a whole system.

package qpx

import spinal.core._
import spinal.lib._

class IdealLink(nodes : Int, dPub : Int) extends Component {
  require(dPub >= 2, "dPub must cover the commit pipeline (>= 2)")

  val io = new Bundle {
    val segs    = in  Vec(Bits(Isa.globalBits bits), nodes)
    val shadows = out Vec(Bits(Isa.globalBits bits), nodes)
  }

  for (u <- 0 until nodes)
    io.shadows(u) := Delay(io.segs(u), dPub - 1,
                           init = B(0, Isa.globalBits bits))
}
