// SPDX-License-Identifier: GPL-2.0-only
// The simulated XY drive: it reports the played pulse and carries the
// channel's phase frame (virtual-Z). A frame advance moves the frame, a pulse
// reports it, and arming clears it.

package qpx.awg

import spinal.core._

class SimXy(slot : SimXySlot, index : Int) extends SimBackend(slot, index) {
  val frame = Reg(UInt(Awg.phaseWidth bits)) init(0)
  when(io.arm) {
    frame := 0
  } elsewhen(io.fire.valid && !io.fire.payload.play) {
    frame := (frame + io.fire.payload.phase).resized
  }
  io.event.payload.frame.allowOverride
  io.event.payload.frame := frame
}
