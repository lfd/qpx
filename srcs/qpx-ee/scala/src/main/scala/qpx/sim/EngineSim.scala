// SPDX-License-Identifier: GPL-2.0-only
// Whole-engine test: a program in, fire events out, matched tick for tick
// against the golden model (Golden.scala). It runs on SystemTb with one unit;
// the phases share one compiled model, reloaded and re-armed for each.

package qpx.sim

import spinal.core._
import spinal.core.sim._
import qpx._
import qpx.awg.SimRoInSlot

object EngineSim {
  def main(args : Array[String]) : Unit = {
    SimUtil.parse(args, "qpx-ee sim"); run()
  }

  private lazy val u = SimUtil.unit
  private lazy val p = EngineParam(u.slots, window = u.window,
                                   progWords = u.progWords,
                                   nodes = u.nodes)

  // The suite answers every capture itself, on every tone of the capture slot.
  private lazy val roTones = u.slots.collectFirst {
    case s : SimRoInSlot => s.tones
  }.getOrElse(sys.error(
    s"${SimUtil.bundle}: no sim_ro_in slot; the readback phases need one"))
  private lazy val dPub = SimUtil.machine.dPub
  private lazy val dRo  = SimUtil.machine.dRo
  val unitId = 0

  def run() : Unit = SimUtil.cfg
    .compile(new SystemTb(1, p, dPub))
    .doSim("qpx") { dut =>
      dut.clockDomain.forkStimulus(period = 10)
      SimTimeout(3000000)

      println(s"EngineSim: channels=${p.channels} L=${p.window} " +
        s"progWords=${p.progWords} dPub=${dPub} | slot=${Isa.slotWidth} bits")

      dut.io.start    #= false
      dut.io.halt     #= false
      dut.io.t0       #= 0
      dut.io.shotCount #= 1

      val drv = new TbDriver(dut, p, 1)
      import drv.{arm, haltCmd, loadProgram, now, quiesce}
      drv.monitor()
      val observed  = drv.observed(0)
      val committed = drv.committed(0)
      val frameChannels = drv.frameChannels

      def golden(prog : Seq[Long], t0 : Long, shots : Int = 1) : Golden =
        new Golden(prog, t0, dPub = dPub, dRo = dRo, channels = p.channels,
                   unitId = unitId, roIn = p.roIn.toMap,
                   frameChannels = frameChannels,
                   unitMask = BigInt(1) << unitId, shotCount = shots)

      // The capture stand-in: an arm invalidates every tone, D_ro ticks on they all read 1.
      def ro(i : Int) = dut.roDrive(0)(i)
      def roPoke(result : BigInt, valid : BigInt) : Unit =
        for (i <- p.roIn.indices) { ro(i)._1 #= result; ro(i)._2 #= valid }
      var roReadyAt = -1L
      def resetRo() : Unit = { roReadyAt = -1L; roPoke(0, 0) }
      fork {
        while (true) {
          dut.clockDomain.waitSampling()
          if (p.roIn.exists { case (c, _) => dut.io.fire(0)(c).valid.toBoolean }) {
            for (i <- p.roIn.indices) ro(i)._2 #= 0
            roReadyAt = now + dRo
          }
          if (roReadyAt >= 0 && now >= roReadyAt) {
            val all = (BigInt(1) << roTones) - 1
            roPoke(all, all)
            roReadyAt = -1L
          }
        }
      }

      // Poke local bit lN in the RTL sreg; ids 1..31 are register bits 0..30.
      def pokeLocal(n : Int, value : Boolean) : Unit = {
        val cur = dut.engines(0).dispatch.localBits.toBigInt
        dut.engines(0).dispatch.localBits #=
          (if (value) cur | (BigInt(1) << n) else cur & ~(BigInt(1) << n))
      }

      def key(e : Ev) = (e.tick, e.ch, e.prof)

      def eventsDiff(got : Seq[Ev], exp : Seq[Ev]) : String = {
        val n = got.size max exp.size
        def fmt(o : Option[Ev]) =
          o.map(e => s"ch${e.ch} @${e.tick} prof=${e.prof} " +
            s"pred=${Isa.bitName(e.stateId)}==${if (e.pol) 1 else 0} " +
            s"frame=${e.frame}").getOrElse("(none)")
        (0 until n).map { i =>
          val gs = fmt(got.lift(i)); val es = fmt(exp.lift(i))
          val m  = if (got.lift(i) == exp.lift(i)) "  " else "!!"
          f" $m rtl: $gs%-48s golden: $es"
        }.mkString("\n")
      }

      def checkEvents(phase : String, want0 : Seq[Ev]) : Unit = {
        dut.clockDomain.waitSampling(2)   // let the monitors drain
        val got  = observed.sortBy(key).toSeq
        val want = want0.sortBy(key)
        if (SimUtil.traceOn && (got.nonEmpty || want.nonEmpty))
          println(eventsDiff(got, want))
        assert(got == want, s"$phase: fire events mismatch\n${eventsDiff(got, want)}")
        println(s"EngineSim: phase $phase ok (${got.size} fires across ${p.channels} channels)")
      }

      def checkStopPc(phase : String, want : Int) : Unit = {
        val got = dut.io.stopPc(0).toInt
        assert(got == want, s"$phase: stop pc $got, expected $want")
      }

      // A clean run's cycle counter reads the golden model's final target minus T0.
      def checkRunCycles(phase : String, g : Golden, t0 : Long) : Unit = {
        val got = dut.io.runCycles(0).toLong
        val want = g.target - t0
        assert(got == want, s"$phase: run cycles $got, expected $want")
      }

      // The .unittest declaration must agree with the golden model.
      def checkDeclared(phase : String, a : Assembled,
                        g : Golden, t0 : Long, pulses : Int) : Unit =
        a.unittest.foreach { ut =>
          ut.fault.foreach(f => assert(f == DispatchFault.NONE,
            s"$phase: declared fault $f, but the run halts cleanly"))
          ut.stopPc.foreach(v => assert(v == g.pc,
            s"$phase: declared stop pc $v, golden ${g.pc}"))
          ut.pulses.foreach(v => assert(v == pulses,
            s"$phase: declared pulses $v, golden $pulses"))
          ut.cycles.foreach(v => assert(v == g.target - t0,
            s"$phase: declared cycles $v, golden ${g.target - t0}"))
        }

      def runPhase(phase : String, a : Assembled, margin : Long = 30,
                   expectFault : Option[Int] = None,
                   stopAt : Option[Int] = None, shots : Int = 1) : Unit = {
        quiesce()
        resetRo()
        dut.io.shotCount #= shots
        a.meta.flatMap(_.unitId).foreach(v => assert(v == unitId,
          s"$phase: program declares unit id $v, testbench runs as $unitId"))
        loadProgram(0, a.words)
        val t0 = now + margin
        arm(t0)
        expectFault match {
          case Some(code) =>
            drv.waitStatus(0, DispatchStatus.FAULTED, phase)
            val got = dut.io.faultCode(0).toInt
            assert(got == code, s"$phase: fault code $got, expected $code")
            stopAt.foreach(checkStopPc(phase, _))
            a.unittest.foreach { ut =>
              ut.fault.foreach(f => assert(f == got,
                s"$phase: declared fault $f, RTL faulted $got"))
              ut.stopPc.foreach(checkStopPc(phase, _))
            }
            // In-flight slots drain and fire; the demo declares how many, by default none.
            dut.clockDomain.waitSampling(p.window + 2)
            val wantPulses = a.unittest.flatMap(_.pulses).getOrElse(0)
            assert(observed.size == wantPulses,
              s"$phase: $wantPulses pulses expected after the fault, got $observed")
            println(s"EngineSim: phase $phase ok (fault $got, $wantPulses pulses drained)")
          case None =>
            drv.waitStatus(0, DispatchStatus.HALTED, phase)
            val g = golden(a.words, t0, shots)
            val (want, cleanly) = g.run()
            assert(cleanly, s"$phase: golden model did not halt cleanly")
            checkStopPc(phase, g.pc)
            checkRunCycles(phase, g, t0)
            checkDeclared(phase, a, g, t0, want.size)
            checkEvents(phase, want)
            assert(committed.toSeq == g.shots.toSeq,
              s"$phase: shot results mismatch\n rtl: $committed\n gold: ${g.shots}")
            assert(dut.io.shotsDone(0).toLong == g.shotsDone,
              s"$phase: shots done ${dut.io.shotsDone(0).toLong}, golden ${g.shotsDone}")
        }
      }

      dut.clockDomain.waitSampling(5)

      // A: a straight line fanned across channels, with a same-tick pair on different lines.
      runPhase("A", Demos.assembled("fanout"))

      // B: loop while l1 == 0; the poke inside iteration 3's window gives exactly three iterations.
      val progB = Demos("loop")
      locally {
        val phase = "B"
        quiesce()
        loadProgram(0, progB)
        val t0 = now + 30
        val flipTick = t0 + 90
        arm(t0)
        fork {   // testbench standing in for a readout path: raise l1
          while (now < flipTick) dut.clockDomain.waitSampling()
          pokeLocal(1, value = true)
          SimUtil.trace(f"[sreg] tick=$now%-8d l1 = 1")
        }
        drv.waitStatus(0, DispatchStatus.HALTED, phase)
        val g = golden(progB, t0)
        g.poke(Isa.lId(1), value = true, flipTick)
        val (want, cleanly) = g.run()
        assert(cleanly, s"$phase: golden model did not halt cleanly")
        checkStopPc(phase, g.pc)
        checkRunCycles(phase, g, t0)
        checkEvents(phase, want)
      }

      // C: conditional halt falls through (l2 stays 0), one pulse, then stop.
      runPhase("C", Demos.assembled("cond-halt"))

      // D: armed too late: underrun at insertion, nothing enters a line.
      runPhase("D", Demos.assembled("underrun"),
               margin = 1, expectFault = Some(DispatchFault.UNDERRUN),
               stopAt = Some(0))

      // E: undef (opcode 0) faults before any insert.
      runPhase("E", Demos.assembled("undef"), expectFault = Some(DispatchFault.BADOPCODE),
               stopAt = Some(0))

      // F: software HALT stops a running engine; the loop demo with l1 held 0 never exits.
      locally {
        val phase = "F"
        quiesce()
        loadProgram(0, Demos("loop"))
        arm(now + 30)
        dut.clockDomain.waitSampling(200)
        assert(dut.io.status(0).toEnum == DispatchStatus.RUN,
          s"$phase: expected RUN before halt, got ${dut.io.status(0).toEnum}")
        haltCmd()
        drv.waitStatus(0, DispatchStatus.HALTED, phase)
        println(s"EngineSim: phase $phase ok (software HALT from RUN)")
      }

      // G: the sreg round trip: local set, predicated publish, spin on the committed shadow, predicated pulse.
      runPhase("G", Demos.assembled("sreg"))

      // H: a global write under a foreign selector faults WRDENIED.
      runPhase("H", Asm.assemble(Asm.unitBlock(0, """
          |   sel 1
          |4  set g0
          |4  halt
          |""".stripMargin)),
        expectFault = Some(DispatchFault.WRDENIED), stopAt = Some(1))

      // I: branch semantics, decided by where the engine stops.
      runPhase("I", Demos.assembled("branch"))

      // J: selector semantics: reading unit 1's g0 must not see the own g0.
      runPhase("J", Demos.assembled("selector").unit(0))

      // The pulse predicate, judged at fire time by the channel.
      // L: a bit that is never written suppresses three of four.
      runPhase("L", Demos.assembled("predicate-0"))
      // M: a Delta=0 bundle, each channel judging its own bit and polarity.
      runPhase("M", Demos.assembled("predicate-2"))
      // N: two identical predicates straddling a write to the bit they read.
      runPhase("N", Demos.assembled("predicate-3"))
      // O: every pulse suppressed - a clean halt with no events at all.
      runPhase("O", Demos.assembled("predicate-5"))

      // K: the pulse predicate is judged at fire time, not at insertion: l1 flips inside the window.
      locally {
        val phase = "K"
        quiesce()
        loadProgram(0, Demos("predicate-1"))
        val t0   = now + 30
        val fire = t0 + 60
        val flip = fire - 4
        pokeLocal(1, value = false)

        // The pulses must be in the line before the bit moves, so the enqueue is watched.
        var enqueued = -1L
        val watcher = fork {
          while (enqueued < 0) {
            dut.clockDomain.waitSampling()
            if (dut.engines(0).dispatch.io.insert.valid.toBoolean) enqueued = now
          }
        }
        arm(t0)
        fork {
          while (now < flip) dut.clockDomain.waitSampling()
          pokeLocal(1, value = true)
          SimUtil.trace(f"[sreg] tick=$now%-8d l1 = 1")
        }
        drv.waitStatus(0, DispatchStatus.HALTED, phase)
        dut.clockDomain.waitSampling(p.window + 2)
        watcher.join()

        assert(enqueued >= 0 && enqueued < flip,
          s"$phase: the pulses must be enqueued before the bit moves; " +
          s"insert at $enqueued, flip at $flip")
        val played = observed.filter(_.tick == fire).map(_.ch).sorted
        assert(played == Seq(1),
          s"$phase: l1 is 1 at the fire, so only the pulsenz on ch1 plays; " +
          s"got $played (insert-time semantics would give List(0))")
        println(s"EngineSim: phase $phase ok (predicate judged at fire)")
      }

      // P: an engine armed on erased program memory faults BADOPCODE, undef owning encoding 0.
      locally {
        val phase = "P"
        quiesce()
        loadProgram(0, Seq())
        arm(now + 30)
        drv.waitStatus(0, DispatchStatus.FAULTED, phase)
        val got = dut.io.faultCode(0).toInt
        assert(got == DispatchFault.BADOPCODE,
          s"$phase: an unloaded engine must fault BADOPCODE, got $got")
        checkStopPc(phase, 0)
        println(s"EngineSim: phase $phase ok (unloaded program faults $got)")
      }

      // Q-W: readback; each demo arms the capture itself and declares its own expectations.
      runPhase("Q", Demos.assembled("readback-0"))
      runPhase("R", Demos.assembled("readback-1"),
               expectFault = Some(DispatchFault.NOTREADY))
      runPhase("S", Demos.assembled("readback-2"),
               expectFault = Some(DispatchFault.BADOPCODE))
      runPhase("T", Demos.assembled("readback-3"),
               expectFault = Some(DispatchFault.BADOPCODE))
      runPhase("U", Demos.assembled("readback-4"))
      runPhase("V", Demos.assembled("readback-5"))
      runPhase("W", Demos.assembled("readback-6"),
               expectFault = Some(DispatchFault.NOTREADY))

      // X: the virtual-Z bracket: the pulse between the two rz fires at the mid-frame, the next at the full frame.
      runPhase("X", Asm.assemble(Asm.unitBlock(0, """
          |10 rz 0 128
          |1  pulse 0 5
          |1  rz 0 128
          |1  pulse 0 6
          |10 halt
          |""".stripMargin)))

      // Y: rz on a flux channel (ch2 has no phase frame) is BADOPCODE.
      runPhase("Y", Asm.assemble(Asm.unitBlock(0, """
          |10 rz 2 128
          |10 halt
          |""".stripMargin)),
        expectFault = Some(DispatchFault.BADOPCODE), stopAt = Some(0))

      // Z: a Bell state with H spelled out as Z X90 Z, unit 0's part of the lowered program.
      runPhase("Z", Demos.assembled("bell").unit(0))

      // AA: the shot loop: locals and frames clear at each boundary, so all three shots commit 0x2.
      runPhase("AA", Asm.assemble(Asm.unitBlock(0, """
          |loop:
          |20 nop
          |4  rz 0 1000
          |1  pulse 0 1
          |8  setnz l1 l2
          |8  set l1
          |8  shot loop
          |8  halt
          |""".stripMargin)), shots = 3)

      // AB: mov and xor; reaching `pass` also proves that mov writes unconditionally.
      runPhase("AB", Asm.assemble(Asm.unitBlock(0, """
          |8  set   l1
          |8  mov   l2 l1
          |8  movn  l3 l1
          |8  xor   l4 l1
          |8  xor   l4 l1
          |8  set   l5
          |8  clear l1
          |8  mov   l5 l1
          |8  brz   l2 fail
          |8  brnz  l3 fail
          |8  brnz  l4 fail
          |8  brnz  l5 fail
          |pass:
          |8  halt
          |fail:
          |8  halt
          |
          |.unittest
          |STOP_PC = pass
          |""".stripMargin)))

      // AC: the predicated frame advance: with l1 set, rznz advances ch0's frame by 64/512 turn, rzz does not.
      runPhase("AC", Asm.assemble(Asm.unitBlock(0, """
          |8  set l1
          |8  rznz l1 0 64
          |1  pulse 0 5
          |1  rzz l1 0 64
          |1  pulse 0 6
          |10 halt
          |""".stripMargin)))

      // AD: rzz on a flux channel (ch2 has no phase frame) is BADOPCODE.
      runPhase("AD", Asm.assemble(Asm.unitBlock(0, """
          |10 rzz l1 2 64
          |10 halt
          |""".stripMargin)),
        expectFault = Some(DispatchFault.BADOPCODE), stopAt = Some(0))

      // AE: a pulse fired onto a busy channel faults BUSY; both pulses leave.
      locally {
        val phase = "AE"
        quiesce()
        loadProgram(0, Asm.assemble(Asm.unitBlock(0, """
            |8  pulse 0 1
            |2  pulse 0 2
            |10 halt
            |""".stripMargin)).words)
        arm(now + 30)
        fork {
          while (!dut.io.fire(0)(0).valid.toBoolean) dut.clockDomain.waitSampling()
          dut.busyDrive(0) #= 1
          SimUtil.trace(f"[busy] tick=$now%-8d ch0 = 1")
        }
        drv.waitStatus(0, DispatchStatus.FAULTED, phase)
        val got = dut.io.faultCode(0).toInt
        assert(got == DispatchFault.BUSY,
          s"$phase: fault code $got, expected ${DispatchFault.BUSY}")
        dut.clockDomain.waitSampling(p.window + 2)
        assert(observed.size == 2,
          s"$phase: both pulses fire, the fault reports the second; got $observed")
        dut.busyDrive(0) #= 0
        println(s"EngineSim: phase $phase ok (play on a busy channel faults $got)")
      }

      // AF: busy gates waveforms only: the rz fires on the held line and the run halts cleanly.
      locally {
        val phase = "AF"
        quiesce()
        loadProgram(0, Asm.assemble(Asm.unitBlock(0, """
            |8  pulse 0 1
            |2  rz 0 128
            |10 halt
            |""".stripMargin)).words)
        arm(now + 30)
        fork {
          while (!dut.io.fire(0)(0).valid.toBoolean) dut.clockDomain.waitSampling()
          dut.busyDrive(0) #= 1
        }
        drv.waitStatus(0, DispatchStatus.HALTED, phase)
        assert(dut.io.faultCode(0).toInt == DispatchFault.NONE,
          s"$phase: faulted ${dut.io.faultCode(0).toInt}")
        dut.busyDrive(0) #= 0
        println(s"EngineSim: phase $phase ok (a frame advance passes a busy channel)")
      }

      println("EngineSim PASS: all phases")
    }
}
