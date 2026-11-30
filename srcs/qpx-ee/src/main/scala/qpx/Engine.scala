// SPDX-License-Identifier: GPL-2.0-only
// The engine core: one dispatch unit feeding one delay line per channel.
// Whatever falls off depth 0 is judged against the sreg and handed to the
// channel's backend.

package qpx

import spinal.core._
import spinal.lib._
import qpx.awg._

case class EngineParam(
  slots     : Seq[Slot],  // the channel complement, one component each
  window    : Int,        // L, shared by dispatch and every delay line
  progWords : Int,
  nodes  : Int         // segments the mirror carries, from the node map
) {
  // C: one delay line, one fire port and one backend each.
  val channels = slots.size
  require(channels <= (1 << Isa.chWidth), "channels exceed the channel field")
  require(Isa.profWidth == Awg.profWidth && Isa.phaseWidth == Awg.phaseWidth,
    "the encoding does not fit the AWG interface's prescribed widths")

  val dispatchParam  = DispatchParam(progWords, window, channels, nodes,
                                     slots.map(Slot.framesPhase))
  val delayLineParam = DelayLineParam(window, Isa.slotWidth)
  val channelBits    = log2Up(channels)

  val roIn : Seq[(Int, Int)] = UnitConfig.roIn(slots)
}

// The fired slot, decoded for the observer.
case class EnginePulse() extends Bundle {
  val subOp   = UInt(Isa.subOpWidth bits)     // what the channel is to do
  val prof    = UInt(Isa.profWidth bits)      // pulse: profile, resolved at fire
  val phase   = UInt(Isa.phaseWidth bits)     // rz: frame advance (same payload)
  val stateId = UInt(Isa.stateWidth bits)     // predicate, judged at fire
  val pol     = Bool()
}

class Engine(p : EngineParam) extends Component {
  val io = new Bundle {
    val start     = in Bool()
    val halt      = in Bool()
    val t0        = in UInt(64 bits)
    val unitId    = in UInt(Isa.unitWidth bits)
    val timebase  = in UInt(64 bits)
    // Program BRAM fetch, wired through to the parent.
    val fetchPc   = out UInt(p.dispatchParam.pcBits bits)
    val fetchEn   = out Bool()
    val ir        = in Bits(32 bits)
    // The state mirror: the own segment out, every unit's committed view in.
    val segOut    = out Bits(Isa.globalBits bits)
    val shadowsIn = in Vec(Bits(Isa.globalBits bits), p.nodes)
    val unitMask  = in Bits(p.nodes bits)
    val status    = out(DispatchStatus())
    val selector  = out UInt(Isa.unitWidth bits)
    val faultCode = out UInt(Isa.faultWidth bits)
    val stopPc    = out UInt(p.dispatchParam.pcBits bits)
    val runCycles = out UInt(32 bits)
    // The local sreg, bit 0 = l0: the program's classical result.
    val result    = out Bits(Isa.localBits bits)
    // The shot stream: shots asked for, shots done, and each result as `shot` commits it.
    val shotCount = in UInt(32 bits)
    val shotsDone = out UInt(32 bits)
    val commit    = master(Flow(Bits(Isa.localBits bits)))
    val commitFull = in Bool()
    val fire      = Vec.fill(p.channels)(master(Flow(EnginePulse())))
    // What each channel's backend reports outward.
    val event     = Vec.fill(p.channels)(master(Flow(AwgEvent())))
    // Discriminated results, one port per ro_in channel, driven from outside.
    val roResult  = p.roIn.map { case (_, n) => in Bits(n bits) }
    val roValid   = p.roIn.map { case (_, n) => in Bits(n bits) }
    // Channel occupation, driven from outside like the results.
    val busy      = in Bits(p.channels bits)
  }

  val dispatch = new Dispatch(p.dispatchParam)
  dispatch.io.start    := io.start
  dispatch.io.halt     := io.halt
  dispatch.io.t0       := io.t0
  dispatch.io.unitId   := io.unitId
  dispatch.io.timebase := io.timebase
  io.fetchPc   := dispatch.io.fetchPc
  io.fetchEn   := dispatch.io.fetchEn
  dispatch.io.ir := io.ir
  io.segOut    := dispatch.io.segOut
  dispatch.io.shadowsIn := io.shadowsIn
  dispatch.io.unitMask  := io.unitMask
  io.status    := dispatch.io.status
  io.selector  := dispatch.io.selector
  io.faultCode := dispatch.io.faultCode
  io.stopPc    := dispatch.io.stopPc
  io.runCycles := dispatch.io.runCycles
  io.result    := dispatch.io.sreg(1, Isa.localBits bits)
  dispatch.io.shotCount  := io.shotCount
  dispatch.io.commitFull := io.commitFull
  io.shotsDone := dispatch.io.shotsDone
  io.commit    << dispatch.io.commit

  // The readback mux: dispatch names (ch, disc), the capture slot answers.
  dispatch.io.read.value    := False
  dispatch.io.read.valid    := False
  dispatch.io.read.readable := False

  // Dispatch faults on ch >= C, so the low bits of the channel field identify the line.
  def selects(c : Int) : Bool =
    if (p.channels == 1) True
    else dispatch.io.insert.ch(p.channelBits - 1 downto 0) === c

  val busyHit = Bits(p.channels bits)
  dispatch.io.busy := busyHit.orR

  for ((slot, c) <- p.slots.zipWithIndex) {
    val line = new DelayLine(p.delayLineParam)
    line.io.insert.valid := dispatch.io.insert.valid && selects(c)
    line.io.insert.depth := dispatch.io.insert.depth
    line.io.insert.data  := dispatch.io.insert.data

    // The predicate is judged at the fire tick: the sreg can change between insertion and fire.
    val fired   = line.io.fire.payload
    val subOp   = fired(Isa.subOpLsb, Isa.subOpWidth bits).asUInt
    val stateId = fired(Isa.stateLsb, Isa.stateWidth bits).asUInt
    val pol     = fired(Isa.pBit)
    // rz is never predicated; its low bits are phase, not a predicate.
    val plays   = subOp === Isa.subRz || dispatch.io.sreg(stateId) === pol

    // An rzc phase is the turn's top nine bits, in the profile's position.
    val phase   = Mux(subOp === Isa.subRzc,
      (fired(Isa.rzcPhaseLsb, Isa.rzcPhaseWidth bits) ##
       B(0, Isa.rzcPhaseLsb bits)).asUInt,
      fired(Isa.phaseLsb, Isa.phaseWidth bits).asUInt)

    io.fire(c).valid           := line.io.fire.valid && plays
    io.fire(c).payload.subOp   := subOp
    io.fire(c).payload.prof    := fired(Isa.profLsb, Isa.profWidth bits).asUInt
    io.fire(c).payload.phase   := phase
    io.fire(c).payload.stateId := stateId
    io.fire(c).payload.pol     := pol

    // The fire port is the observer's; the backend is the channel's component.
    val backend = Backend(slot, c)
    backend.io.fire.valid         := line.io.fire.valid && plays
    backend.io.fire.payload.play  := subOp === Isa.subPulse
    backend.io.fire.payload.prof  := fired(Isa.profLsb, Isa.profWidth bits).asUInt
    backend.io.fire.payload.phase := phase
    backend.io.arm := dispatch.io.shotBegin
    io.event(c)    << backend.io.event

    // A frame advance occupies no waveform time and passes.
    busyHit(c) := line.io.fire.valid && plays &&
                  subOp === Isa.subPulse && backend.io.busy

    backend match {
      case s : SimBackend => s.chain.busy := io.busy(c)
      case _              =>
    }

    backend match {
      case ro : RoCapture =>
        val i = p.roIn.indexWhere(_._1 == c)
        val n = p.roIn(i)._2
        ro.feed.result := io.roResult(i)
        ro.feed.valid  := io.roValid(i)
        // A disc past the tone count is unreadable: BADOPCODE in dispatch.
        when(dispatch.io.read.ch === c && dispatch.io.read.disc < n) {
          val d = dispatch.io.read.disc.resize(log2Up(n) max 1)
          dispatch.io.read.readable := True
          dispatch.io.read.value    := ro.read.result(d)
          dispatch.io.read.valid    := ro.read.valid(d)
        }
      case _ =>
    }
  }
}
