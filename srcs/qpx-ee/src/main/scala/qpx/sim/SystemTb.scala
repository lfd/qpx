// SPDX-License-Identifier: GPL-2.0-only
// The system under test: n engines on one timebase, their segments crossed
// through the ideal mirror, with the readout and busy pads the suites drive.
// The program memories are single-clock memories the suites preload.

package qpx.sim

import spinal.core._
import spinal.core.sim._
import spinal.lib._
import qpx._
import qpx.awg.Slot

import scala.collection.mutable

class SystemTb(n : Int, p : EngineParam, val dPub : Int) extends Component {
  val io = new Bundle {
    val start     = in Bool()        // system-wide: one arm barrier
    val halt      = in Bool()
    val t0        = in UInt(64 bits)
    val shotCount = in UInt(32 bits) // system-wide, like the arm
    val timebase  = out UInt(64 bits)
    val status    = out Vec(DispatchStatus(), n)
    val faultCode = out Vec(UInt(Isa.faultWidth bits), n)
    val stopPc    = out Vec(UInt(p.dispatchParam.pcBits bits), n)
    val runCycles = out Vec(UInt(32 bits), n)
    val shotsDone = out Vec(UInt(32 bits), n)
    val fire      = Vec.fill(n)(Vec.fill(p.channels)(master(Flow(EnginePulse()))))
    val event     = Vec.fill(n)(Vec.fill(p.channels)(master(Flow(qpx.awg.AwgEvent()))))
    val commit    = Vec.fill(n)(master(Flow(Bits(Isa.localBits bits))))
  }

  val timebase = Reg(UInt(64 bits)) init(0)
  timebase := timebase + 1
  io.timebase := timebase

  val progMems = Seq.fill(n)(Mem(Bits(32 bits), p.progWords))
  progMems.foreach(_.simPublic())

  val engines = Seq.tabulate(n) { u =>
    val e = new Engine(p)
    e.io.start    := io.start
    e.io.halt     := io.halt
    e.io.t0       := io.t0
    e.io.unitId   := u
    e.io.timebase := timebase
    e.io.ir := progMems(u).readSync(e.io.fetchPc, enable = e.io.fetchEn)
    e
  }

  // One ideal link serves the system; segments past n are silent and read zero.
  val link = new IdealLink(p.nodes, dPub)
  for (u <- 0 until p.nodes)
    link.io.segs(u) :=
      (if (u < n) engines(u).io.segOut else B(0, Isa.globalBits bits))

  // The demod stand-in: the suites poke results and validity per unit and capture.
  val roDrive = Seq.fill(n)(p.roIn.map { case (_, t) =>
    val result = Reg(Bits(t bits)) init 0
    val valid  = Reg(Bits(t bits)) init 0
    // Self-held, so they stay real registers a poke can land in.
    Seq(result, valid).foreach { r => r := r; r.simPublic() }
    (result, valid)
  })

  // The busy stand-in: the suites hold a channel's line as the C module would.
  val busyDrive = Seq.fill(n) {
    val busy = Reg(Bits(p.channels bits)) init 0
    busy := busy
    busy.simPublic()
    busy
  }
  for ((e, busy) <- engines.zip(busyDrive)) e.io.busy := busy

  for ((e, drives) <- engines.zip(roDrive)) {
    e.io.shadowsIn := link.io.shadows
    e.io.shadowsIn.simPublic()
    e.io.unitMask   := B((BigInt(1) << n) - 1, p.nodes bits)
    e.io.shotCount  := io.shotCount
    // The result queue belongs to the SoC; commits leave on the flow and never overflow.
    e.io.commitFull := False
    for (((result, valid), i) <- drives.zipWithIndex) {
      e.io.roResult(i) := result
      e.io.roValid(i)  := valid
    }
  }

  for (u <- 0 until n) {
    io.status(u)    := engines(u).io.status
    io.faultCode(u) := engines(u).io.faultCode
    io.stopPc(u)    := engines(u).io.stopPc
    io.runCycles(u) := engines(u).io.runCycles
    io.shotsDone(u) := engines(u).io.shotsDone
    io.commit(u)    << engines(u).io.commit
    for (c <- 0 until p.channels) {
      io.fire(u)(c)  := engines(u).io.fire(c)
      io.event(u)(c) := engines(u).io.event(c)
    }
  }
}

// The driving side of a SystemTb and the recorders a suite reads back; monitor() starts them.
class TbDriver(dut : SystemTb, p : EngineParam, n : Int) {
  val observed  = Seq.fill(n)(mutable.ArrayBuffer[Ev]())
  val committed = Seq.fill(n)(mutable.ArrayBuffer[Int]())

  val frameChannels = p.slots.zipWithIndex.collect {
    case (s, c) if Slot.framesPhase(s) => c
  }.toSet

  def now : Long = dut.io.timebase.toBigInt.toLong

  def loadProgram(u : Int, prog : Seq[Long]) : Unit = {
    require(prog.size <= p.progWords,
      s"unit $u: program of ${prog.size} words exceeds the " +
      s"${p.progWords}-word program memory")
    for (i <- 0 until p.progWords)
      dut.progMems(u).setBigInt(
        i, if (i < prog.size) BigInt(prog(i)) else BigInt(0))
    if (SimUtil.traceOn) {
      println(s"[load] unit $u:")
      for ((w, i) <- prog.zipWithIndex)
        println(f"        $i%2d: ${Isa.disasm(w)}")
    }
  }

  def arm(t0 : Long) : Unit = {
    SimUtil.trace(f"[arm ] tick=$now%-8d T0=$t0")
    dut.io.t0    #= BigInt(t0)
    dut.io.start #= true
    dut.clockDomain.waitSampling(2)
    dut.io.start #= false
    dut.clockDomain.waitSampling()
  }

  // Force HALTED, the only loadable and armable state; it clears a fault.
  def haltCmd() : Unit = {
    dut.io.halt #= true
    dut.clockDomain.waitSampling(2)
    dut.io.halt #= false
    dut.clockDomain.waitSampling(2)
  }

  def waitStatus(u : Int, want : DispatchStatus.E, phase : String) : Unit = {
    var guard = 0
    while (dut.io.status(u).toEnum != want) {
      dut.clockDomain.waitSampling()
      guard += 1
      assert(guard < 100000,
        s"$phase: unit $u stuck at ${dut.io.status(u).toEnum}, wanted $want " +
        s"(fault ${dut.io.faultCode(u).toInt} pc ${dut.io.stopPc(u).toInt})")
    }
  }

  // Every unit halted, and cleanly.
  def waitAllHalted(phase : String) : Unit =
    for (u <- 0 until n) {
      waitStatus(u, DispatchStatus.HALTED, phase)
      assert(dut.io.faultCode(u).toInt == DispatchFault.NONE,
        s"$phase: unit $u faulted ${dut.io.faultCode(u).toInt}")
    }

  // Halt, let the in-flight slots fire and the link's D_pub of history pass, then record afresh.
  def quiesce() : Unit = {
    haltCmd()
    dut.clockDomain.waitSampling((p.window max dut.dPub) + 2)
    observed.foreach(_.clear())
    committed.foreach(_.clear())
  }

  def monitor() : Unit = {
    for (u <- 0 until n; c <- 0 until p.channels) fork {
      while (true) {
        dut.clockDomain.waitSampling()
        if (dut.io.fire(u)(c).valid.toBoolean) {
          val pl = dut.io.fire(u)(c).payload
          val at = if (n == 1) "" else s"u$u "
          pl.subOp.toInt match {
            case Isa.subPulse =>
              // The frame rides on the component's event.
              val frame = if (dut.io.event(u)(c).valid.toBoolean)
                            dut.io.event(u)(c).payload.frame.toInt else 0
              val e = Ev(now, c, pl.prof.toInt, pl.stateId.toInt,
                         pl.pol.toBoolean, frame)
              observed(u) += e
              SimUtil.trace(f"[fire] tick=$now%-8d ${at}ch=$c prof=${e.prof} " +
                f"frame=${e.frame} " +
                f"pred=${Isa.bitName(e.stateId)}==${if (e.pol) 1 else 0}")
            case Isa.subRz =>
              SimUtil.trace(f"[rz]   tick=$now%-8d ${at}ch=$c phase=${pl.phase.toInt}")
            case Isa.subRzc =>
              SimUtil.trace(f"[rzc]  tick=$now%-8d ${at}ch=$c phase=${pl.phase.toInt}")
            case other =>
              assert(false, s"${at}ch$c @$now: unknown sub-opcode $other")
          }
        }
      }
    }
    for (u <- 0 until n) fork {
      while (true) {
        dut.clockDomain.waitSampling()
        if (dut.io.commit(u).valid.toBoolean) {
          val r = dut.io.commit(u).payload.toBigInt.toInt
          committed(u) += r
          SimUtil.trace(f"[shot] tick=$now%-8d result=0x$r%x")
        }
      }
    }
  }
}
