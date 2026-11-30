// SPDX-License-Identifier: GPL-2.0-only
// The dispatch unit: the instruction behaviours around one accumulator, and
// the sreg (z, the local bits, the selected unit's global segment). A fault
// latches code, tick and pc and stops fetch.

package qpx

import spinal.core._
import spinal.core.sim._
import spinal.lib._

case class DispatchParam(
  progWords    : Int,            // program memory depth, in instructions
  window       : Int,            // L, must match the delay lines
  channels     : Int,            // C, for the pulse channel range check
  nodes     : Int,            // segments the mirror carries, from the node map
  frameCapable : Seq[Boolean]    // per channel: accepts rz (XY only)
) {
  val pcBits    = log2Up(progWords)
  val depthBits = log2Up(window + 1)
}

// One insertion request toward the delay lines.
case class DispatchInsert(p : DispatchParam) extends Bundle {
  val depth   = UInt(p.depthBits bits)          // 1..L by construction
  val ch      = UInt(Isa.chWidth bits)          // validated < channels
  val data    = Bits(Isa.slotWidth bits)        // sub-opcode | profile | state id | p
}

object DispatchStatus extends SpinalEnum {
  val HALTED, ARMED, RUN, FAULTED = newElement()
}

object DispatchFault {
  val NONE      = Isa.faultNone
  val UNDERRUN  = Isa.faultUnderrun
  val BADOPCODE = Isa.faultBadopcode
  val WRDENIED  = Isa.faultWrdenied
  val NOTREADY  = Isa.faultNotready
  val OVERFLOW  = Isa.faultOverflow
  val BUSY      = Isa.faultBusy
}

class Dispatch(p : DispatchParam) extends Component {
  val io = new Bundle {
    val start     = in Bool()                   // rising edge (re)arms
    val halt      = in Bool()                   // rising edge halts (software)
    val t0        = in UInt(64 bits)            // absolute start tick
    val unitId    = in UInt(Isa.unitWidth bits)
    val timebase  = in UInt(64 bits)
    val fetchPc   = out UInt(p.pcBits bits)
    val fetchEn   = out Bool()
    val ir        = in Bits(32 bits)
    val segOut    = out Bits(Isa.globalBits bits)
    val shadowsIn = in Vec(Bits(Isa.globalBits bits), p.nodes)
    // The participant set of the combined reads; a unit outside it is neutral.
    val unitMask  = in Bits(p.nodes bits)
    val insert    = master(Flow(DispatchInsert(p)))
    // The readback port; readable is a generation-time constant of the channel.
    val read      = new Bundle {
      val ch       = out UInt(Isa.chWidth bits)
      val disc     = out UInt(Isa.rbDiscWidth bits)
      val value    = in Bool()
      val valid    = in Bool()
      val readable = in Bool()
    }
    // The sreg as the predicate sees it, for the judgement at fire time.
    val sreg      = out Bits(1 + Isa.localBits + Isa.globalBits bits)
    // One shot's result: the local bits as `shot` commits them.
    val shotCount = in UInt(32 bits)
    val shotsDone = out UInt(32 bits)
    val commit    = master(Flow(Bits(Isa.localBits bits)))
    // The result queue has no room: a commit faults OVERFLOW.
    val commitFull = in Bool()
    // A waveform fired onto a channel that still plays one (fire tick).
    val busy      = in Bool()
    val status    = out(DispatchStatus())
    // Pulses at an arm and at every committed shot; the channels clear their phase frames.
    val shotBegin = out Bool()
    val selector  = out UInt(Isa.unitWidth bits)
    val faultCode = out UInt(Isa.faultWidth bits)
    val faultTick = out UInt(64 bits)
    val stopPc    = out UInt(p.pcBits bits)
    val runCycles = out UInt(32 bits)
  }

  val status = RegInit(DispatchStatus.HALTED)
  val active = status === DispatchStatus.ARMED || status === DispatchStatus.RUN

  val target = Reg(UInt(64 bits)) init(0)       // the one accumulator
  val pc     = Reg(UInt(p.pcBits bits)) init(0)

  val irValid = RegInit(False)
  val irPc    = Reg(UInt(p.pcBits bits)) init(0)

  val fault     = Reg(UInt(Isa.faultWidth bits)) init(DispatchFault.NONE)
  val faultTick = Reg(UInt(64 bits))  init(0)
  // The pc of the instruction that stopped the engine: taken halt, software HALT or fault.
  val stopPc    = Reg(UInt(p.pcBits bits)) init(0)

  // Cycles since T0 while the engine is live, frozen by halt or fault.
  val runCycles = Reg(UInt(32 bits)) init(0)

  // The state register; z is hardwired 0 and has no storage.
  val selector  = Reg(UInt(Isa.unitWidth bits)) init(0)
  val localBits = Reg(Bits(Isa.localBits bits))  init(0)   // ids 1..31
  val shotsDone = Reg(UInt(32 bits)) init(0)
  val gSeg      = Reg(Bits(Isa.globalBits bits)) init(0)   // the authoritative own segment
  // What EngineSim pokes and watches.
  localBits.simPublic()
  io.insert.valid.simPublic()

  io.segOut := gSeg

  val ownSelected = selector === io.unitId

  when(active && io.timebase > io.t0) { runCycles := runCycles + 1 }

  // Assigned by the decode below; fetch control needs them first.
  val consume  = Bool()
  val redirect = Bool()
  val stopping = Bool()   // halt taken or fault: suppress fetch this cycle

  // One fetch in flight; the BRAM output register holds the instruction across stalls.
  val arrived   = RegInit(False)
  val insnValid = arrived || irValid

  val fetchEn = active && (!insnValid || consume) && !redirect && !stopping
  io.fetchPc := pc
  io.fetchEn := fetchEn
  val ir      = io.ir
  arrived := fetchEn

  when(fetchEn) {
    pc   := pc + 1
    irPc := pc
  }

  when(redirect || stopping) {
    irValid := False
  } elsewhen(arrived && !consume) {
    irValid := True
  } elsewhen(consume) {
    irValid := False
  }

  val op      = ir(Isa.opcodeLsb, Isa.opcodeWidth bits).asUInt
  val stateId = ir(Isa.stateLsb, Isa.stateWidth bits).asUInt
  val pol     = ir(Isa.pBit)

  // Δ is per-opcode: [27:0] for nop, [27:21] for everything else.
  val delta = UInt(Isa.nopDeltaWidth bits)
  when(op === Isa.opNop) {
    delta := ir(0, Isa.nopDeltaWidth bits).asUInt
  } otherwise {
    delta := ir(Isa.deltaLsb, Isa.deltaWidth bits).asUInt.resized
  }

  // Per-opcode middle fields.
  val chField  = ir(Isa.chLsb, Isa.chWidth bits).asUInt
  val brOffset = ir(Isa.midLsb, Isa.midWidth bits).asSInt
  val sbDest   = ir(Isa.destLsb, Isa.destWidth bits).asUInt
  val sbValue  = ir(Isa.valueBit)
  val sbMov    = ir(Isa.movBit)
  val selUnit  = ir(Isa.unitLsb, Isa.unitWidth bits).asUInt
  val rbDisc   = ir(Isa.rbDiscLsb, Isa.rbDiscWidth bits).asUInt
  val rbDest   = ir(Isa.rbDestLsb, Isa.rbDestWidth bits).asUInt

  // Which channels accept rz, padded over the whole channel field so the index is in range.
  val frameCap = Vec((0 until (1 << Isa.chWidth)).map(i =>
    Bool(p.frameCapable.lift(i).getOrElse(false))))

  // target += Δ, committed on consume.
  val candidate = target + delta
  val reached   = io.timebase === candidate
  val past      = io.timebase > candidate
  val diff      = candidate - io.timebase
  val inWindow  = diff <= p.window

  // The sreg view: z, the local bits, then the selected unit's shadow or the masked combination.
  val selWidth = log2Up(p.nodes)
  val selPad   = Vec(Seq.tabulate(1 << selWidth)(u =>
    if (u < p.nodes) io.shadowsIn(u) else B(0, Isa.globalBits bits)))
  val selShadow =
    if (p.nodes == 1) io.shadowsIn(0)
    else selPad(selector.resize(selWidth bits))
  val allShadow = (0 until p.nodes).map(u =>
    io.shadowsIn(u) | B(Isa.globalBits bits, default -> !io.unitMask(u)))
    .reduce(_ & _)
  val anyShadow = (0 until p.nodes).map(u =>
    io.shadowsIn(u) & B(Isa.globalBits bits, default -> io.unitMask(u)))
    .reduce(_ | _)
  val segView =
    Mux(selector === Isa.selAll, allShadow,
    Mux(selector === Isa.selAny, anyShadow,
    Mux(selector < p.nodes, selShadow, B(0, Isa.globalBits bits))))
  val sregView = (segView ## localBits ## B"0").asBits
  val stateBit = sregView(stateId)
  val pred     = stateBit === pol
  io.sreg     := sregView

  // The old value is the committed view: two xors on one global sit D_pub apart.
  val sbCur    = sregView(sbDest)
  val sbData   = Mux(sbMov, Mux(sbValue, sbCur ^ pred, pred), sbValue)

  // Zero-extend the pc before the signed add; the result truncates back to pcBits.
  val brTarget = (irPc.resize(p.pcBits + 2).asSInt +
                  brOffset.resize(p.pcBits + 2)).asUInt
                   .resize(p.pcBits bits)

  consume  := False
  redirect := False
  stopping := False

  io.read.ch        := chField
  io.read.disc      := rbDisc

  io.commit.valid   := False
  io.commit.payload := localBits
  io.shotBegin      := False
  io.insert.valid   := False
  io.insert.depth   := diff(p.depthBits - 1 downto 0)
  io.insert.ch      := chField
  io.insert.data    := op(Isa.subOpWidth - 1 downto 0).asBits ## ir(0, Isa.payloadWidth bits)

  def raise(code : Int) : Unit = {
    status    := DispatchStatus.FAULTED
    fault     := code
    faultTick := io.timebase
    stopPc    := irPc
    stopping  := True
  }

  when(active && insnValid) {
    switch(op) {
      is(Isa.opNop) {
        consume := True
        target  := candidate
      }
      is(Isa.opSel) {
        consume  := True
        target   := candidate
        selector := selUnit
      }
      is(Isa.opPulse) {
        when(stateId >= Isa.gBase || chField >= p.channels) {
          raise(DispatchFault.BADOPCODE)  // ill-formed: global predicate / no such channel
        } elsewhen(reached || past) {
          raise(DispatchFault.UNDERRUN)   // depth < 1 at insertion
        } elsewhen(inWindow) {
          io.insert.valid := True
          consume := True
          target  := candidate
        }
        // else: stalled at the window edge until the depth is L.
      }
      is(Isa.opRz) {
        // A virtual pulse: inserted like a pulse, the channel updates its phase frame.
        when(chField >= p.channels || !frameCap(chField)) {
          raise(DispatchFault.BADOPCODE)  // rz on a channel with no phase frame
        } elsewhen(reached || past) {
          raise(DispatchFault.UNDERRUN)
        } elsewhen(inWindow) {
          io.insert.valid := True
          consume := True
          target  := candidate
        }
      }
      is(Isa.opRzc) {
        // rz under a pulse's predicate, judged by the channel at fire time, hence local-only.
        when(stateId >= Isa.gBase || chField >= p.channels || !frameCap(chField)) {
          raise(DispatchFault.BADOPCODE)
        } elsewhen(reached || past) {
          raise(DispatchFault.UNDERRUN)
        } elsewhen(inWindow) {
          io.insert.valid := True
          consume := True
          target  := candidate
        }
      }
      is(Isa.opBr) {
        when(past) {
          raise(DispatchFault.UNDERRUN)   // t_reach > target
        } elsewhen(reached) {
          consume := True
          target  := candidate
          when(pred) {
            redirect := True
            pc       := brTarget
          }
        }
      }
      is(Isa.opShot) {
        when(past) {
          raise(DispatchFault.UNDERRUN)
        } elsewhen(reached && io.commitFull) {
          raise(DispatchFault.OVERFLOW)
        } elsewhen(reached) {
          consume := True
          target  := candidate
          // The shot's result is the local bits as they stand here; they clear for the next shot.
          io.commit.valid   := True
          io.commit.payload := localBits
          localBits := 0
          io.shotBegin  := True
          shotsDone := shotsDone + 1
          when(shotsDone + 1 < io.shotCount) {
            redirect := True
            pc       := brTarget
          }
        }
      }
      is(Isa.opSetb) {
        when(sbDest === 0) {
          raise(DispatchFault.BADOPCODE)  // z is not writable
        } elsewhen(past) {
          raise(DispatchFault.UNDERRUN)
        } elsewhen(reached) {
          when(sbDest >= Isa.gBase && !ownSelected) {
            raise(DispatchFault.WRDENIED) // foreign segment: unexpressible write
          } otherwise {
            consume := True
            target  := candidate
            when(sbMov || pred) {
              when(sbDest < Isa.gBase) {
                localBits((sbDest - 1).resize(log2Up(Isa.localBits))) := sbData
              } otherwise {
                // The write is the publish: visibility comes back through the mirror.
                gSeg(sbDest(log2Up(Isa.globalBits) - 1 downto 0)) := sbData
              }
            }
          }
        }
      }
      is(Isa.opReadb) {
        when(rbDest === 0 || chField >= p.channels || !io.read.readable) {
          // z is not writable; no such channel; no discriminator there.
          raise(DispatchFault.BADOPCODE)
        } elsewhen(past) {
          raise(DispatchFault.UNDERRUN)
        } elsewhen(reached) {
          // Readiness is judged under the predicate: a readback that does not act is never late.
          when(pred && !io.read.valid) {
            // No result: the capture has not finished, or the tone is not in its mask.
            raise(DispatchFault.NOTREADY)
          } otherwise {
            consume := True
            target  := candidate
            when(pred) {
              localBits((rbDest - 1).resize(log2Up(Isa.localBits))) := io.read.value
            }
          }
        }
      }
      is(Isa.opHalt) {
        when(past) {
          raise(DispatchFault.UNDERRUN)
        } elsewhen(reached) {
          when(pred) {
            status   := DispatchStatus.HALTED
            stopPc   := irPc
            stopping := True
          } otherwise {
            consume := True
            target  := candidate
          }
        }
      }
      default {
        raise(DispatchFault.BADOPCODE)    // undef (op 0) and any unallocated opcode
      }
    }
  }

  when(status === DispatchStatus.ARMED && consume) {
    status := DispatchStatus.RUN
  }

  // After the decode, so busy wins over what the instruction of this cycle sets.
  when(active && io.busy) { raise(DispatchFault.BUSY) }

  // Arm only from HALTED; arming resets the selector to the unit's own id and clears the sreg.
  val startPrev = RegNext(io.start) init(False)
  when(io.start && !startPrev && status === DispatchStatus.HALTED) {
    status    := DispatchStatus.ARMED
    target    := io.t0
    pc        := 0
    irValid   := False
    fault     := DispatchFault.NONE
    selector  := io.unitId
    localBits := 0
    gSeg      := 0
    runCycles := 0
    shotsDone := 0
    io.shotBegin  := True
  }

  val haltPrev = RegNext(io.halt) init(False)
  when(io.halt && !haltPrev) {
    status   := DispatchStatus.HALTED
    fault    := DispatchFault.NONE
    irValid  := False
    stopping := True
    when(active) { stopPc := irPc }
  }

  io.status    := status
  io.selector  := selector
  io.faultCode := fault
  io.faultTick := faultTick
  io.stopPc    := stopPc
  io.runCycles := runCycles
  io.shotsDone := shotsDone
}
