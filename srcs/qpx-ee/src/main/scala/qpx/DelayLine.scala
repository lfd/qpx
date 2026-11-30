// SPDX-License-Identifier: GPL-2.0-only
// Per-channel delay line: a shift register toward the DAC. An event inserted
// at depth d fires d ticks later; the slot index is the remaining ticks, so
// slots hold payload only.

package qpx

import spinal.core._
import spinal.lib._

case class DelayLineParam(
  depth        : Int,   // L, the lookahead window in ticks
  payloadWidth : Int
) {
  // Encodes 0..L; 0 is illegal and the assertion catches it.
  val depthBits = log2Up(depth + 1)
}

case class DelayLineInsert(p : DelayLineParam) extends Bundle {
  val depth = UInt(p.depthBits bits)   // ticks until fire, 1..L
  val data  = Bits(p.payloadWidth bits)
}

class DelayLine(p : DelayLineParam) extends Component {
  val io = new Bundle {
    val insert = slave(Flow(DelayLineInsert(p)))
    val fire   = master(Flow(Bits(p.payloadWidth bits)))
  }

  // slots(i) fires in i+1 ticks; slots(0) is firing right now.
  val valids   = Vec.fill(p.depth)(RegInit(False))
  val payloads = Vec.fill(p.depth)(Reg(Bits(p.payloadWidth bits)) init(0))

  for (i <- 0 until p.depth) {
    if (i == p.depth - 1) {
      valids(i) := False
    } else {
      valids(i)   := valids(i + 1)
      payloads(i) := payloads(i + 1)
    }
  }

  // Insert wins over the shift on its slot (last assignment).
  val insIdx = (io.insert.depth - 1).resize(log2Up(p.depth) bits)
  when(io.insert.valid) {
    valids(insIdx)   := True
    payloads(insIdx) := io.insert.data
  }

  io.fire.valid   := valids(0)
  io.fire.payload := payloads(0)

  // Depth 0 is an underrun that escaped dispatch.
  assert(
    assertion = !(io.insert.valid && io.insert.depth === 0),
    message   = "delay line: insert at depth 0 (underrun escaped dispatch)",
    severity  = FAILURE
  )
  assert(
    assertion = !(io.insert.valid && io.insert.depth > p.depth),
    message   = "delay line: insert beyond L",
    severity  = FAILURE
  )

  // Collision: a live event one position above shifts into the slot being written.
  val shiftedIn = io.insert.depth =/= p.depth &&
                  valids(io.insert.depth.resize(log2Up(p.depth) bits))
  assert(
    assertion = !(io.insert.valid && shiftedIn),
    message   = "delay line: two events on one fire tick (same-channel overlap)",
    severity  = FAILURE
  )
}
