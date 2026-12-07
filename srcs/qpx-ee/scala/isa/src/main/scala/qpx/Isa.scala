// SPDX-License-Identifier: GPL-2.0-only
// The QPX instruction encoding, shared by the assembler and the RTL.
//
// 32 bits: the opcode and the predicate sit at fixed positions, the middle
// belongs to the opcode. Δ is 7 bits, except for nop, where it spans [27:0].
//
//    31    28 27    21 20            7 6          1 0
//   ┌────────┬────────┬───────────────┬────────────┬───┐
//   │ opcode │   Δ    │  per-opcode   │  state id  │ p │
//   │   4    │   7    │      14       │     6      │ 1 │
//   └────────┴────────┴───────────────┴────────────┴───┘
//
// Every instruction: target += Δ; then, per opcode, act iff
// state[state_id] == p. State id 0 is the hardwired zero `z`, so
// "unconditional" is (z, p=0), and the all-zeros word decodes as undef.
// Ids 1..31 are l0..l30, ids 32..63 the selected unit's global segment
// g0..g31. Pulse predicates are local-only.

package qpx

object Isa {
  // Field geometry, LSB-first.
  val pBit       = 0
  val stateLsb   = 1
  val stateWidth = 6
  val midLsb     = stateLsb + stateWidth          // 7
  val midWidth   = 14
  val deltaLsb   = midLsb + midWidth              // 21
  val deltaWidth = 7
  val opcodeLsb  = deltaLsb + deltaWidth          // 28
  val opcodeWidth = 4

  val deltaMax    = (1 << deltaWidth) - 1         // 127
  val nopDeltaWidth = deltaLsb + deltaWidth       // 28, [27:0]
  val nopDeltaMax = (1 << nopDeltaWidth) - 1      // 268435455

  // pulse: channel [20:16], profile [15:7].
  val profLsb   = midLsb                          // 7
  val profWidth = 9
  val chLsb     = profLsb + profWidth             // 16
  val chWidth   = 5
  val chMax     = (1 << chWidth) - 1              // 31
  val profMax   = (1 << profWidth) - 1            // 511

  // A delay-line slot: payload [15:0] plus the sub-opcode, the opcode without its enqueue bit.
  val payloadWidth = chLsb                        // 16
  val subOpWidth   = opcodeWidth - 1              // 3
  val subOpMask    = (1 << subOpWidth) - 1        // 7
  val subOpLsb     = payloadWidth                 // 16
  val slotWidth    = payloadWidth + subOpWidth    // 19

  def entersDelayLine(op : Int) : Boolean = (op >> subOpWidth) != 0

  // br: signed offset [20:7].
  val brOffsetMin = -(1 << (midWidth - 1))        // -8192
  val brOffsetMax = (1 << (midWidth - 1)) - 1     //  8191

  // setb: dest [20:15], value [14], mov mode [13].
  val valueBit = 14
  val movBit   = 13
  val destLsb  = valueBit + 1                     // 15
  val destWidth = 6

  // readback: channel [20:16], disc [15:12], dest [11:7]; the dest is local-only.
  val rbDestLsb   = midLsb                        // 7
  val rbDestWidth = 5
  val rbDiscLsb   = rbDestLsb + rbDestWidth       // 12
  val rbDiscWidth = 4
  val rbDiscMax   = (1 << rbDiscWidth) - 1        // 15

  // sel: unit id [15:0] (the payload half-word position).
  val unitLsb   = 0
  val unitWidth = 16
  val unitMax   = (1 << unitWidth) - 1            // 65535
  // The participant mask names what sel can address: one bit per unit id.
  val unitMaskBits = 1 << unitWidth
  // Reserved selectors: a global read is the AND (all) or OR (any) over the participant mask.
  val selAll = unitMax
  val selAny = unitMax - 1

  // rz: channel [20:16], phase [15:0]; never predicated, like sel.
  val phaseLsb   = 0
  val phaseWidth = 16
  val phaseMax   = (1 << phaseWidth) - 1          // 65535

  // rzc: channel [20:16], phase [15:7], the turn's top nine bits; predicate [6:0].
  val rzcPhaseLsb   = profLsb                     // 7
  val rzcPhaseWidth = profWidth                   // 9
  val rzcPhaseMax   = (1 << rzcPhaseWidth) - 1    // 511

  // State-bit ids. z is 0; lN is 1+N; gN is 32+N.
  val stateMax   = (1 << stateWidth) - 1          // 63
  val stateZ     = 0
  val localBits  = 31                             // l0..l30, ids 1..31
  val globalBits = 32                             // g0..g31, ids 32..63
  val gBase      = 32
  def lId(n : Int) : Int = { require(n >= 0 && n < localBits,  s"l$n out of range"); 1 + n }
  def gId(n : Int) : Int = { require(n >= 0 && n < globalBits, s"g$n out of range"); gBase + n }
  // gs, the sync bit, is the segment's top bit; user globals are g0..g30.
  val stateGs = gBase + globalBits - 1
  def isLocal(id : Int) : Boolean = id < gBase

  /** The architectural spelling of a state id: z, lN or gN. */
  def bitName(id : Int) : String = {
    require(id >= 0 && id <= stateMax, s"state id $id out of range")
    if (id == 0) "z"
    else if (id < gBase) s"l${id - 1}"
    else if (id == stateGs) "gs"
    else s"g${id - gBase}"
  }

  // Fault codes; the RTL's DispatchFault aliases these.
  val faultWidth     = 3
  val faultNone      = 0
  val faultUnderrun  = 1
  val faultBadopcode = 2
  val faultWrdenied  = 3
  val faultNotready  = 4
  val faultOverflow  = 5
  val faultBusy      = 6
  val faultNames : Seq[(String, Int)] = Seq(
    "none" -> faultNone, "underrun" -> faultUnderrun,
    "badopcode" -> faultBadopcode, "wrdenied" -> faultWrdenied,
    "notready" -> faultNotready, "overflow" -> faultOverflow,
    "busy" -> faultBusy)

  // Opcodes; the MSB marks the ones that enter a delay line.
  val opUndef = 0
  val opHalt  = 1
  val opNop   = 2
  val opBr    = 3
  val opSetb  = 4
  val opSel   = 5
  val opReadb = 6
  val opShot  = 7
  val opPulse = 8
  val opRz    = 9
  val opRzc   = 10

  val subPulse = opPulse & subOpMask              // 0
  val subRz    = opRz & subOpMask                 // 1
  val subRzc   = opRzc & subOpMask                // 2

  require(Seq(opPulse, opRz, opRzc).forall(entersDelayLine),
    "pulse, rz and rzc must carry the enqueue bit")
  require(Seq(subPulse, subRz, subRzc).distinct.size == 3,
    "pulse, rz and rzc must have distinct sub-opcodes")
  require(Seq(opUndef, opHalt, opNop, opBr, opSetb, opSel, opReadb, opShot)
            .forall(!entersDelayLine(_)),
    "a dispatch-only opcode must not carry the enqueue bit")
  require(gBase == 1 + localBits, "the global ids must follow the local ids")
  require(destWidth == stateWidth, "a setb dest must hold any state id")
  require(faultNames.forall(_._2 < (1 << faultWidth)),
    "a fault code must fit the fault field")

  private def checkDelta(delta : Int) : Unit =
    require(delta >= 0 && delta <= deltaMax,
      s"delta $delta exceeds the ${deltaWidth}-bit field (0..$deltaMax); " +
      "put the wait on a nop")

  private def checkPred(state : Int, p : Boolean) : Unit = {
    require(state >= 0 && state <= stateMax, s"state id $state out of range")
    require(!(state == stateZ && p),
      "z, p=1 never executes (id 0 reads constant 0); dead encoding")
  }

  private def word(op : Int, delta : Int, mid : Int,
                   state : Int, p : Boolean) : Long =
    (op.toLong    << opcodeLsb) |
    (delta.toLong << deltaLsb)  |
    (mid.toLong   << midLsb)    |
    (state.toLong << stateLsb)  |
    (if (p) 1L else 0L)

  /** Stop fetch (iff the predicate holds). Unconditional by default. */
  def halt(delta : Int = 0, state : Int = 0, p : Boolean = false) : Long = {
    checkDelta(delta); checkPred(state, p)
    word(opHalt, delta, 0, state, p)
  }

  // The wait instruction: its Δ spans [27:0], with no payload and no predicate.
  def nop(delta : Int) : Long = {
    require(delta >= 0 && delta <= nopDeltaMax,
      s"delta $delta exceeds nop's ${nopDeltaWidth}-bit field (0..$nopDeltaMax)")
    (opNop.toLong << opcodeLsb) | delta.toLong
  }

  // Relative branch, taken iff the predicate holds; `offset` counts instructions from the branch.
  def br(delta : Int, offset : Int,
         state : Int = 0, p : Boolean = false) : Long = {
    checkDelta(delta); checkPred(state, p)
    require(offset >= brOffsetMin && offset <= brOffsetMax,
      s"branch offset $offset out of range ($brOffsetMin..$brOffsetMax)")
    word(opBr, delta, offset & ((1 << midWidth) - 1), state, p)
  }

  // Inserts into channel `ch`'s delay line; the predicate is local-only and judged at fire time.
  def pulse(delta : Int, ch : Int, prof : Int,
            state : Int = 0, p : Boolean = false) : Long = {
    checkDelta(delta); checkPred(state, p)
    require(ch >= 0 && ch <= chMax, s"channel $ch out of range (0..$chMax)")
    require(prof >= 0 && prof <= profMax,
      s"profile $prof out of range (0..$profMax)")
    require(isLocal(state),
      s"pulse predicates are local-only (z/lN); ${bitName(state)} is global " +
      "(stage it into a local bit first)")
    word(opPulse, delta, (ch << (chLsb - midLsb)) | prof, state, p)
  }

  // Writes `value` to state bit `dest` iff the predicate holds; an own-global dest is the publish.
  def setb(delta : Int, dest : Int, value : Boolean,
           state : Int = 0, p : Boolean = false) : Long = {
    checkDelta(delta); checkPred(state, p)
    require(dest > 0 && dest <= stateMax,
      if (dest == 0) "z is hardwired and not a legal setb destination"
      else s"setb dest $dest out of range")
    val mid = (dest << (destLsb - midLsb)) | (if (value) 1 << (valueBit - midLsb) else 0)
    word(opSetb, delta, mid, state, p)
  }

  // dest := (src == p), or dest ^= (src == p) with `xor`; the source sits in the predicate field.
  def mov(delta : Int, dest : Int, src : Int,
          xor : Boolean = false, p : Boolean = true) : Long = {
    checkDelta(delta)
    require(src > 0 && src <= stateMax,
      if (src == stateZ) "z as a mov source is set/clear spelled the long way"
      else s"mov source $src out of range")
    require(dest > 0 && dest <= stateMax,
      if (dest == 0) "z is hardwired and not a legal mov destination"
      else s"mov dest $dest out of range")
    val mid = (dest << (destLsb - midLsb)) | (1 << (movBit - midLsb)) |
              (if (xor) 1 << (valueBit - midLsb) else 0)
    word(opSetb, delta, mid, src, p)
  }

  // Reads discriminator `disc` of readout channel `ch` into local bit `dest` iff the predicate holds.
  def readback(delta : Int, ch : Int, disc : Int, dest : Int,
               state : Int = 0, p : Boolean = false) : Long = {
    checkDelta(delta); checkPred(state, p)
    require(ch >= 0 && ch <= chMax, s"channel $ch out of range (0..$chMax)")
    require(disc >= 0 && disc <= rbDiscMax,
      s"discriminator $disc out of range (0..$rbDiscMax)")
    require(dest > 0 && dest < gBase,
      if (dest == 0) "z is hardwired and not a legal readback destination"
      else s"readback dest ${bitName(dest)} is global; results are local-only")
    word(opReadb, delta,
         (ch << (chLsb - midLsb)) | (disc << (rbDiscLsb - midLsb)) |
         (dest << (rbDestLsb - midLsb)), state, p)
  }

  // Selects whose global segment the gN names mean; never predicated.
  def sel(delta : Int, unit : Int) : Long = {
    checkDelta(delta)
    require(unit >= 0 && unit <= unitMax, s"unit id $unit out of range (0..$unitMax)")
    (opSel.toLong << opcodeLsb) | (delta.toLong << deltaLsb) | unit.toLong
  }

  // Commits the local sreg as the shot's result, then branches back while shots remain; never predicated.
  def shot(delta : Int, offset : Int) : Long = {
    checkDelta(delta)
    require(offset >= brOffsetMin && offset <= brOffsetMax,
      s"shot offset $offset out of range ($brOffsetMin..$brOffsetMax)")
    word(opShot, delta, offset & ((1 << midWidth) - 1), 0, false)
  }

  def rz(delta : Int, ch : Int, phase : Int) : Long = {
    checkDelta(delta)
    require(ch >= 0 && ch <= chMax, s"channel $ch out of range (0..$chMax)")
    require(phase >= 0 && phase <= phaseMax, s"phase $phase out of range (0..$phaseMax)")
    (opRz.toLong << opcodeLsb) | (delta.toLong << deltaLsb) |
      (ch.toLong << chLsb) | phase.toLong
  }

  // Advances channel `ch`'s phase frame iff the local predicate holds, judged at fire time.
  def rzc(delta : Int, ch : Int, phase : Int, state : Int, p : Boolean) : Long = {
    checkDelta(delta); checkPred(state, p)
    require(ch >= 0 && ch <= chMax, s"channel $ch out of range (0..$chMax)")
    require(phase >= 0 && phase <= rzcPhaseMax,
      s"phase $phase out of range (0..$rzcPhaseMax)")
    require(state != stateZ, "the unconditional frame advance is rz")
    require(isLocal(state),
      s"rzc predicates are local-only (lN); ${bitName(state)} is global " +
      "(stage it into a local bit first)")
    word(opRzc, delta, (ch << (chLsb - midLsb)) | phase, state, p)
  }

  // The illegal opcode and the all-zeros word; reaching it raises BADOPCODE.
  def undef(delta : Int = 0) : Long = {
    checkDelta(delta)
    (opUndef.toLong << opcodeLsb) | (delta.toLong << deltaLsb)
  }

  /* Reading a word back: the simulation scoreboards and the disassembler. */
  def opcodeOf(w : Long) : Int = ((w >> opcodeLsb) & ((1 << opcodeWidth) - 1)).toInt

  /** Δ, per-opcode: [27:0] for nop, [27:21] for everything else. */
  def deltaOf(w : Long) : Int =
    if (opcodeOf(w) == opNop) (w & nopDeltaMax).toInt
    else ((w >> deltaLsb) & deltaMax).toInt

  def stateOf(w : Long) : Int = ((w >> stateLsb) & stateMax).toInt
  def pOf(w : Long) : Boolean = (w & 1L) != 0

  def chOf(w : Long) : Int    = ((w >> chLsb) & chMax).toInt
  def profOf(w : Long) : Int  = ((w >> profLsb) & profMax).toInt
  def destOf(w : Long) : Int  = ((w >> destLsb) & stateMax).toInt
  def rbDiscOf(w : Long) : Int = ((w >> rbDiscLsb) & rbDiscMax).toInt
  def rbDestOf(w : Long) : Int =
    ((w >> rbDestLsb) & ((1 << rbDestWidth) - 1)).toInt
  def valueOf(w : Long) : Boolean = ((w >> valueBit) & 1L) != 0
  def movOf(w : Long) : Boolean   = ((w >> movBit) & 1L) != 0
  def unitOf(w : Long) : Int  = ((w >> unitLsb) & unitMax).toInt
  def phaseOf(w : Long) : Int = ((w >> phaseLsb) & phaseMax).toInt
  def rzcPhaseOf(w : Long) : Int = ((w >> rzcPhaseLsb) & rzcPhaseMax).toInt

  /** Signed view of the 14-bit middle, for br. */
  def brOffsetOf(w : Long) : Int = {
    val raw = ((w >> midLsb) & ((1 << midWidth) - 1)).toInt
    if (raw > brOffsetMax) raw - (1 << midWidth) else raw
  }

  // One instruction in the assembly grammar, the inverse of Asm's parser; `brTarget` renders a branch target.
  def disasm(w : Long,
             brTarget : Int => String = o => (if (o >= 0) "+" else "") + o)
      : String = {
    val d   = deltaOf(w)
    val id  = stateOf(w)
    val sfx = if (id == 0) "" else if (pOf(w)) "nz" else "z"  // plain when z
    val bit = if (id == 0) "" else s" ${bitName(id)}"
    opcodeOf(w) match {
      case `opNop`   => s"$d nop"
      case `opPulse` => s"$d pulse$sfx$bit ${chOf(w)} ${profOf(w)}"
      case `opBr`    => s"$d br$sfx$bit ${brTarget(brOffsetOf(w))}"
      case `opHalt`  => s"$d halt$sfx$bit"
      case `opSetb` if movOf(w) =>
        val m = if (valueOf(w)) "xor" else "mov"
        val n = if (pOf(w)) "" else "n"
        s"$d $m$n ${bitName(destOf(w))} ${bitName(id)}"
      case `opSetb`  =>
        val m = if (valueOf(w)) "set" else "clear"
        s"$d $m$sfx$bit ${bitName(destOf(w))}"
      case `opReadb` =>
        s"$d readback$sfx$bit ${chOf(w)} ${rbDiscOf(w)} ${bitName(rbDestOf(w))}"
      case `opSel`   => unitOf(w) match {
        case u if u == selAll => s"$d sel all"
        case u if u == selAny => s"$d sel any"
        case u                => s"$d sel $u"
      }
      case `opShot`  => s"$d shot ${brTarget(brOffsetOf(w))}"
      case `opRz`    => s"$d rz ${chOf(w)} ${phaseOf(w)}"
      case `opRzc`   => s"$d rz$sfx$bit ${chOf(w)} ${rzcPhaseOf(w)}"
      case `opUndef` => s"$d undef"
      case o         => s"$d op$o$bit"
    }
  }
}
