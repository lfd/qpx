// SPDX-License-Identifier: GPL-2.0-only
// The system test: n engines on one timebase with their segments cross-wired
// over the ideal mirror. Each phase is checked per unit against golden models
// sharing one GoldenMirror, co-simulated in nextTick order.

package qpx.sim

import spinal.core._
import spinal.core.sim._
import qpx._

object SystemSim {
  def main(args : Array[String]) : Unit = {
    SimUtil.parse(args, "qpx-system"); run()
  }

  val n = 2
  // The demo bundle's unit; chCapture and chJoin are channels of its slot map.
  private lazy val p = EngineParam(SimUtil.unit.slots, window = SimUtil.unit.window,
                      progWords = SimUtil.unit.progWords, nodes = n)
  private lazy val dPub         = SimUtil.machine.dPub
  private lazy val demodLatency = SimUtil.machine.dRo
  val chCapture    = 7
  val chJoin       = 3

  def run() : Unit = SimUtil.cfg
    .compile(new SystemTb(n, p, dPub))
    .doSim("qpx-system") { dut =>
      dut.clockDomain.forkStimulus(period = 10)
      SimTimeout(3000000)

      println(s"SystemSim: units=$n channels=${p.channels} L=${p.window} " +
        s"dPub=${dPub} demod=$demodLatency")

      dut.io.start     #= false
      dut.io.halt      #= false
      dut.io.t0        #= 0
      dut.io.shotCount #= 1

      val drv = new TbDriver(dut, p, n)
      import drv.{arm, loadProgram, now, quiesce, waitAllHalted}
      drv.monitor()
      val observed  = drv.observed
      val committed = drv.committed
      val frameChannels = drv.frameChannels

      def shadowBit(reader : Int, owner : Int, bit : Int) : Boolean =
        ((dut.engines(reader).io.shadowsIn(owner).toBigInt >> bit) & 1) == 1

      // Step the earliest model first, so a read knows every foreign commit that can reach its tick.
      def runGoldenSystem(gs : Seq[Golden],
                        demod : (Int, Ev) => Unit = (_, _) => ()) : Unit = {
        val seen  = Array.fill(gs.size)(0)
        var guard = 0
        while (gs.exists(!_.done)) {
          val i = gs.indices.minBy(gs(_).nextTick)
          val line = gs(i).step()
          if (SimUtil.traceOn) println(s"[gold] u$i $line")
          while (seen(i) < gs(i).events.size) {
            demod(i, gs(i).events(seen(i)))
            seen(i) += 1
          }
          guard += 1
          assert(guard < 100000, "golden system: no joint halt")
        }
        gs.zipWithIndex.foreach { case (g, u) =>
          assert(!g.faulted, s"golden system: unit $u faulted: ${g.faultMsg}") }
      }

      def checkUnit(phase : String, u : Int, g : Golden, t0 : Long) : Unit = {
        val got  = observed(u).sortBy(e => (e.tick, e.ch)).toSeq
        val want = g.events.sortBy(e => (e.tick, e.ch)).toSeq
        assert(got == want,
          s"$phase: unit $u fire events mismatch\n rtl: $got\n gold: $want")
        assert(dut.io.stopPc(u).toInt == g.pc,
          s"$phase: unit $u stop pc ${dut.io.stopPc(u).toInt}, golden ${g.pc}")
        assert(dut.io.runCycles(u).toLong == g.target - t0,
          s"$phase: unit $u run cycles ${dut.io.runCycles(u).toLong}, " +
          s"golden ${g.target - t0}")
      }

      dut.clockDomain.waitSampling(5)

      // R1: a global write at tick T reads new on every unit from exactly T+dPub, the writer included.
      locally {
        val phase = "R1"
        quiesce()
        val writer = Asm.assemble(
          """.unit 0
            |30 set g0
            |4  halt
            |""".stripMargin)
        val reader = Asm.assemble(
          """.unit 1
            |   sel 0
            |spin:
            |4  brz g0 spin
            |4  halt
            |""".stripMargin)
        loadProgram(0, writer.words)
        loadProgram(1, reader.words)
        val t0 = now + 30
        val writeTick = t0 + 30

        // The first tick unit u reads owner 0's g0 as 1, watched from before the arm.
        val flip = Array.fill(n)(-1L)
        val recorders = (0 until n).map { u => fork {
          while (flip(u) < 0) {
            dut.clockDomain.waitSampling()
            if (shadowBit(u, 0, 0)) flip(u) = now
          }
        }}
        arm(t0)
        waitAllHalted(phase)
        recorders.foreach(_.join())

        for (u <- 0 until n)
          assert(flip(u) == writeTick + dPub,
            s"$phase: unit $u sees the commit at ${flip(u)}, " +
            s"expected ${writeTick + dPub} (write $writeTick + dPub ${dPub})")

        val mir = new GoldenMirror(dPub)
        val gs  = Seq(
          new Golden(writer.words, t0, dPub, demodLatency, p.channels,
                     unitId = 0, sharedMirror = Some(mir)),
          new Golden(reader.words, t0, dPub, demodLatency, p.channels,
                     unitId = 1, sharedMirror = Some(mir)))
        runGoldenSystem(gs)
        for (u <- 0 until n) checkUnit(phase, u, gs(u), t0)
        println(s"SystemSim: phase $phase ok (commit on both units at " +
          s"exactly write+${dPub}, the writer included)")
      }

      // R2: the grid rendezvous: two heralded loops of different trip counts join on one tick.
      locally {
        val phase = "R2"
        quiesce()
        // One source covers the system; this testbench runs its first n units.
        val progs = Demos.assembled("rendezvous").units.filter(_.unit < n)
        assert(progs.map(_.unit) == (0 until n),
          s"$phase: rendezvous declares units ${progs.map(_.unit)}")
        progs.foreach(u => loadProgram(u.unit, u.words))
        // The scripted heralds, true = retry: region A takes three rounds, region B four.
        val heralds = Seq(Seq(true, true, false),
                          Seq(true, true, true, false))
        val roIdx = p.roIn.indexWhere(_._1 == chCapture)
        val all   = (1 << p.roIn(roIdx)._2) - 1
        val t0 = now + 30
        for (u <- 0 until n) fork {
          var k = 0
          while (k < heralds(u).size) {
            dut.clockDomain.waitSampling()
            if (dut.io.fire(u)(chCapture).valid.toBoolean) {
              dut.roDrive(u)(roIdx)._2 #= 0
              val at = now + demodLatency
              val v  = heralds(u)(k)
              k += 1
              fork {
                while (now < at) dut.clockDomain.waitSampling()
                dut.roDrive(u)(roIdx)._1 #= (if (v) all else 0)
                dut.roDrive(u)(roIdx)._2 #= all
                SimUtil.trace(f"[demo] tick=$now%-8d u$u capture reads $v")
              }
            }
          }
        }
        arm(t0)
        waitAllHalted(phase)
        dut.clockDomain.waitSampling(p.window + 2)

        val mir  = new GoldenMirror(dPub)
        val gs   = progs.map(u =>
          new Golden(u.words, t0, dPub, demodLatency, p.channels,
                     unitId = u.unit, sharedMirror = Some(mir),
                     roIn = p.roIn.toMap, frameChannels = frameChannels,
                     unitMask = (BigInt(1) << n) - 1))
        val seen = Array.fill(n)(0)
        runGoldenSystem(gs, (u, ev) => if (ev.ch == chCapture) {
          for (d <- 0 until p.roIn(roIdx)._2)
            gs(u).setResult(chCapture, d, heralds(u)(seen(u)),
              ev.tick + demodLatency)
          seen(u) += 1
        })
        for (u <- 0 until n) checkUnit(phase, u, gs(u), t0)

        // The cross-unit join fires on one tick.
        val joins = (0 until n).map(u => observed(u).filter(_.ch == chJoin))
        assert(joins.forall(_.size == 1),
          s"$phase: expected one join pulse per unit, got ${joins.map(_.size)}")
        assert(joins.map(_.head.tick).distinct.size == 1,
          s"$phase: join pulses diverge: ${joins.map(_.head.tick)}")
        println(s"SystemSim: phase $phase ok (A 3 rounds, B 4 rounds, join " +
          s"on tick ${joins.head.head.tick} on both units)")
      }

      // R3: the two-phase barrier on gs: units arriving 60 ticks apart halt on one tick.
      locally {
        val phase = "R3"
        quiesce()
        val progs = Demos.assembled("barrier").units.filter(_.unit < n)
        assert(progs.map(_.unit) == (0 until n),
          s"$phase: barrier declares units ${progs.map(_.unit)}")
        progs.foreach(u => loadProgram(u.unit, u.words))
        val t0 = now + 30
        arm(t0)
        waitAllHalted(phase)
        dut.clockDomain.waitSampling(p.window + 2)

        val mir = new GoldenMirror(dPub)
        val gs  = progs.map(u =>
          new Golden(u.words, t0, dPub, demodLatency, p.channels,
                     unitId = u.unit, sharedMirror = Some(mir),
                     unitMask = (BigInt(1) << n) - 1))
        runGoldenSystem(gs)
        for (u <- 0 until n) {
          checkUnit(phase, u, gs(u), t0)
          progs(u).unittest.flatMap(_.cycles).foreach(v =>
            assert(v == dut.io.runCycles(u).toLong,
              s"$phase: unit $u declared cycles $v, " +
              s"ran ${dut.io.runCycles(u).toLong}"))
        }
        val stops = (0 until n).map(u => dut.io.runCycles(u).toLong)
        assert(stops.distinct.size == 1,
          s"$phase: halts diverge: $stops")
        println(s"SystemSim: phase $phase ok (60-tick skew absorbed, joint " +
          s"halt after ${stops.head} cycles)")
      }

      // R4: the shot loop, three shots across the system.
      locally {
        val phase = "R4"
        val shots = 3
        quiesce()
        val progs = Demos.assembled("shots").units.filter(_.unit < n)
        progs.foreach(u => loadProgram(u.unit, u.words))
        dut.io.shotCount #= shots
        val t0 = now + 30
        arm(t0)
        waitAllHalted(phase)
        dut.clockDomain.waitSampling(p.window + 2)

        val mir = new GoldenMirror(dPub)
        val gs  = progs.map(u =>
          new Golden(u.words, t0, dPub, demodLatency, p.channels,
                     unitId = u.unit, sharedMirror = Some(mir),
                     unitMask = (BigInt(1) << n) - 1, shotCount = shots))
        runGoldenSystem(gs)
        for (u <- 0 until n) {
          checkUnit(phase, u, gs(u), t0)
          assert(committed(u).toSeq == gs(u).shots.toSeq,
            s"$phase: unit $u shot results\n rtl: ${committed(u)}\n" +
            s" gold: ${gs(u).shots}")
          assert(committed(u).size == shots,
            s"$phase: unit $u committed ${committed(u).size} of $shots shots")
        }
        val stops = (0 until n).map(u => dut.io.runCycles(u).toLong)
        assert(stops.distinct.size == 1,
          s"$phase: halts diverge: $stops")
        dut.io.shotCount #= 1
        println(s"SystemSim: phase $phase ok ($shots shots, results " +
          s"${(0 until n).map(u => f"u$u 0x${committed(u).head}%x").mkString(" ")}, " +
          s"joint halt after ${stops.head} cycles)")
      }

      println("SystemSim PASS: the ideal mirror holds")
    }
}
