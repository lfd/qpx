// SPDX-License-Identifier: GPL-2.0-only
// The simulated capture end: the results arrive from outside. `valid` is a
// level per tone; reads do not consume it.

package qpx.awg

import spinal.core._

// The counterpart feeds the results, the engine reads them.
abstract class RoCapture(slot : SimSlot, index : Int, tones : Int)
    extends SimBackend(slot, index) {
  val feed = new Bundle {
    val result = in Bits(tones bits)
    val valid  = in Bits(tones bits)
  }
  val read = new Bundle {
    val result = out Bits(tones bits)
    val valid  = out Bits(tones bits)
  }
  read.result := feed.result
  read.valid  := feed.valid
}

class SimRoIn(slot : SimRoInSlot, index : Int)
    extends RoCapture(slot, index, slot.tones)
