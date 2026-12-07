// SPDX-License-Identifier: GPL-2.0-only
// The AWG backend interface: what sits at the end of an execution unit's
// channel. The engine fires a committed act and the slot's component
// interprets it against channel-local calibration.

package qpx.awg

import spinal.core._
import spinal.lib._

// The signal-generator path this interface prescribes.
object Awg {
  val profWidth  = 9                        // channel-local calibration entry
  val phaseWidth = 16                       // fraction of a turn
}

// What a channel is told: play a profile, or advance the phase frame.
case class AwgFire() extends Bundle {
  val play  = Bool()
  val prof  = UInt(Awg.profWidth bits)
  val phase = UInt(Awg.phaseWidth bits)
}

// What a channel reports outward: one played pulse and the phase frame it fired with.
case class AwgEvent() extends Bundle {
  val prof  = UInt(Awg.profWidth bits)
  val frame = UInt(Awg.phaseWidth bits)
}

abstract class Backend(slot : Slot, index : Int) extends Component {
  val io = new Bundle {
    val fire  = slave(Flow(AwgFire()))
    val arm   = in Bool()                   // returns the channel to its armed state
    val busy  = out Bool()                  // the channel still plays a waveform
    val event = master(Flow(AwgEvent()))
  }
}

// The generic simulation components: they report each played pulse and synthesize no waveform.
abstract class SimBackend(slot : SimSlot, index : Int) extends Backend(slot, index) {
  // Only a playback is an event; the frame is 0 unless a component tracks one.
  io.event.valid         := io.fire.valid && io.fire.payload.play
  io.event.payload.prof  := io.fire.payload.prof
  io.event.payload.frame := 0

  // The counterpart knows the waveform lengths, so it supplies the level.
  val chain = new Bundle { val busy = in Bool() }
  io.busy := chain.busy
}

object Backend {
  def apply(slot : Slot, index : Int) : Backend = slot match {
    case s : SimXySlot    => new SimXy(s, index)
    case s : SimFluxSlot  => new SimFlux(s, index)
    case s : SimRoOutSlot => new SimRoOut(s, index)
    case s : SimRoInSlot  => new SimRoIn(s, index)
  }
}

