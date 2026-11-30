// SPDX-License-Identifier: GPL-2.0-only
// The golden model: the instruction semantics in plain Scala, steppable. The
// sreg is modelled as timed commits: a local write commits at target+1, a
// global one at target+dPub, and a read at tick t sees the last commit <= t.

package qpx.sim

import qpx.Isa
import scala.collection.mutable

// One pulse: fires at `tick` on channel `ch` with profile `prof`, predicate (stateId, pol) and phase frame `frame`.
case class Ev(tick : Long, ch : Int, prof : Int, stateId : Int, pol : Boolean,
              frame : Int = 0)

// The system's global segments: commits keyed by (owner unit, bit), visible everywhere from origin+dPub.
class GoldenMirror(val dPub : Int) {
  private val commits =
    mutable.Map[(Int, Int), mutable.ArrayBuffer[(Long, Boolean)]]()

  def publish(unit : Int, bit : Int, value : Boolean, origin : Long) : Unit =
    commits.getOrElseUpdate((unit, bit), mutable.ArrayBuffer()) +=
      ((origin + dPub, value))

  def valueAt(unit : Int, bit : Int, tick : Long) : Boolean =
    commits.get((unit, bit))
      .flatMap(_.filter(_._1 <= tick).sortBy(_._1).lastOption)
      .exists(_._2)
}

class Golden(prog : Seq[Long], t0 : Long,
             dPub : Int, dRo : Int, channels : Int,
             unitId : Int = 0,
             sharedMirror : Option[GoldenMirror] = None,
             roIn : Map[Int, Int] = Map(),     // readout channel -> tone count
             frameChannels : Set[Int] = Set(), // channels carrying a phase frame (XY)
             unitMask : BigInt = 0,            // participants of sel all/any
             shotCount : Int = 1) {            // shots this arm runs
  // A standalone model owns a private mirror, where foreign segments read 0.
  val mirror = sharedMirror.getOrElse(new GoldenMirror(dPub))

  var pc       = 0
  var target   = t0
  var selector = unitId
  var halted   = false
  var faulted  = false
  var faultMsg = ""
  var steps    = 0
  var shotsDone = 0
  val events   = mutable.ArrayBuffer[Ev]()
  // One entry per committed shot, in order: the local sreg as `shot` found it.
  val shots    = mutable.ArrayBuffer[Int]()

  // Commit history per state id: (tick, value), append-only.
  private val commits = mutable.Map[Int, mutable.ArrayBuffer[(Long, Boolean)]]()

  // Per-channel phase frame, advanced by rz and cleared by shot.
  private val frames = mutable.Map[Int, Int]().withDefaultValue(0)

  // External stimulus for a local bit: `id` reads `value` from `tick` on.
  def poke(id : Int, value : Boolean, tick : Long = Long.MinValue) : Unit = {
    require(Isa.isLocal(id), s"poke targets local bits; publish ${Isa.bitName(id)} via the mirror")
    commits.getOrElseUpdate(id, mutable.ArrayBuffer()) += ((tick, value))
  }

  // A discriminator result: (ch, disc) reads `value`, valid from `validFrom` on.
  private val results = mutable.Map[(Int, Int), (Boolean, Long)]()

  def setResult(ch : Int, disc : Int, value : Boolean,
                validFrom : Long = Long.MinValue) : Unit =
    results((ch, disc)) = (value, validFrom)

  private def participants : Seq[Int] =
    (0 until unitMask.bitLength).filter(unitMask.testBit)

  private def valueAt(tick : Long, id : Int) : Boolean =
    if (id == Isa.stateZ) false
    else if (id >= Isa.gBase) {
      val bit = id - Isa.gBase
      if (selector == Isa.selAll)
        participants.forall(u => mirror.valueAt(u, bit, tick))
      else if (selector == Isa.selAny)
        participants.exists(u => mirror.valueAt(u, bit, tick))
      else mirror.valueAt(selector, bit, tick)
    }
    else commits.get(id)
      .flatMap(_.filter(_._1 <= tick).sortBy(_._1).lastOption)
      .exists(_._2)

  def done : Boolean = halted || faulted

  // The next instruction's schedule point, MaxValue when stopped; a system steps its earliest model first.
  def nextTick : Long =
    if (done) Long.MaxValue
    else target + Isa.deltaOf(if (pc >= 0 && pc < prog.size) prog(pc) else 0L)

  private def fault(msg : String) : String = {
    faulted = true; faultMsg = msg; s"$msg -> FAULT"
  }

  // Execute one instruction and return a trace line; an out-of-range pc reads the all-zeros word, undef.
  def step() : String = {
    if (done) return "(stopped)"
    steps += 1
    val atPc = pc
    val w  = if (pc >= 0 && pc < prog.size) prog(pc) else 0L
    val id = Isa.stateOf(w)
    val pl = Isa.pOf(w)
    target += Isa.deltaOf(w)
    def pred = valueAt(target, id) == pl
    val action = Isa.opcodeOf(w) match {
      case Isa.opNop   =>
        pc += 1; ""
      case Isa.opPulse =>
        val ch = Isa.chOf(w)
        if (!Isa.isLocal(id))  fault(s"pulse with global predicate ${Isa.bitName(id)}")
        else if (ch >= channels) fault(s"pulse channel $ch >= C=$channels")
        else {
          // Judged at the fire tick; a pulse that does not play produces no event.
          val plays = valueAt(target, id) == pl
          if (plays) {
            events += Ev(target, ch, Isa.profOf(w), id, pl, frames(ch))
            // A fire on a capture is the arm: every tone reads again D_ro later.
            if (roIn.contains(ch))
              for (d <- 0 until roIn(ch))
                results((ch, d)) = (true, target + dRo)
          }
          pc += 1; if (plays) s"fire @$target" else s"@$target: predicate false"
        }
      case Isa.opBr    =>
        val taken = pred
        pc = if (taken) pc + Isa.brOffsetOf(w) else pc + 1
        s"eval @$target: ${if (taken) s"taken -> pc=$pc" else "not taken"}"
      case Isa.opHalt  =>
        if (pred) { halted = true; s"eval @$target: stop" }
        else      { pc += 1;      s"eval @$target: fall through" }
      case Isa.opSetb  =>
        val dest = Isa.destOf(w)
        if (dest == Isa.stateZ) fault("setb to z")
        else if (dest >= Isa.gBase && selector != unitId)
          fault(s"write to ${Isa.bitName(dest)} with foreign selector $selector (WRDENIED)")
        else {
          val mov = Isa.movOf(w)
          val act = mov || pred
          val v   = if (!mov) Isa.valueOf(w)
                    else if (Isa.valueOf(w)) valueAt(target, dest) ^ pred
                    else pred
          val commitTick = target + (if (dest >= Isa.gBase) mirror.dPub else 1)
          if (act) {
            if (dest >= Isa.gBase)
              mirror.publish(unitId, dest - Isa.gBase, v, target)
            else
              poke(dest, v, commitTick)
          }
          pc += 1
          s"eval @$target: ${if (act) s"${Isa.bitName(dest)} commits @$commitTick" else "not taken"}"
        }
      case Isa.opReadb =>
        val ch   = Isa.chOf(w)
        val disc = Isa.rbDiscOf(w)
        val dest = Isa.rbDestOf(w)
        if (dest == Isa.stateZ)      fault("readback to z")
        else if (ch >= channels)     fault(s"readback channel $ch >= C=$channels")
        else if (!roIn.contains(ch))  fault(s"readback on ch$ch, which holds no results")
        else if (disc >= roIn(ch))    fault(s"readback disc $disc >= ${roIn(ch)} on ch$ch")
        else {
          // Readiness is judged under the predicate: a readback that does not act is never late.
          val act = pred
          val res = results.get((ch, disc)).filter(target >= _._2)
          if (act && res.isEmpty)
            fault(s"readback ch$ch disc$disc at $target: not ready (NOTREADY)")
          else {
            res.foreach { case (v, _) => if (act) poke(dest, v, target + 1) }
            pc += 1
            if (act) s"eval @$target: ${Isa.bitName(dest)} = " +
                     s"${if (res.get._1) 1 else 0} @${target + 1}"
            else     s"eval @$target: not taken"
          }
        }
      case Isa.opSel   =>
        selector = Isa.unitOf(w)
        pc += 1; s"selector=$selector"
      case Isa.opShot  =>
        // The shot's result is the locals at this schedule point; they and the frames then clear.
        var word = 0
        for (n <- 0 until Isa.localBits)
          if (valueAt(target, Isa.lId(n))) word |= 1 << n
        shots += word
        for (n <- 0 until Isa.localBits) poke(Isa.lId(n), false, target + 1)
        frames.clear()
        shotsDone += 1
        val more = shotsDone < shotCount
        pc += (if (more) Isa.brOffsetOf(w) else 1)
        f"shot $shotsDone: result 0x$word%x" +
          (if (more) s" -> pc=$pc" else ", batch done")
      case Isa.opRz    =>
        val ch = Isa.chOf(w)
        if (ch >= channels || !frameChannels.contains(ch))
          fault(s"rz on ch$ch, which carries no phase frame")
        else {
          frames(ch) = (frames(ch) + Isa.phaseOf(w)) & Isa.phaseMax
          pc += 1; s"frame[$ch] = ${frames(ch)}"
        }
      case Isa.opRzc   =>
        val ch = Isa.chOf(w)
        if (!Isa.isLocal(id)) fault(s"rzc with global predicate ${Isa.bitName(id)}")
        else if (ch >= channels || !frameChannels.contains(ch))
          fault(s"rzc on ch$ch, which carries no phase frame")
        else {
          // Judged at the fire tick, like the channel does.
          val plays = valueAt(target, id) == pl
          if (plays)
            frames(ch) = (frames(ch) +
              (Isa.rzcPhaseOf(w) << Isa.rzcPhaseLsb)) & Isa.phaseMax
          pc += 1
          if (plays) s"frame[$ch] = ${frames(ch)}" else s"@$target: predicate false"
        }
      case o           =>
        fault(s"bad opcode $o")
    }
    f"pc=$atPc%-3d ${Isa.disasm(w)}%-32s target=$target%-8d $action"
  }

  // Run to halt or fault; returns (events, halted cleanly).
  def run(maxSteps : Int = 10000) : (Seq[Ev], Boolean) = {
    while (!done && steps < maxSteps) step()
    if (!done) throw new IllegalStateException(s"golden model: no halt within $maxSteps steps")
    (events.toSeq, halted)
  }
}
