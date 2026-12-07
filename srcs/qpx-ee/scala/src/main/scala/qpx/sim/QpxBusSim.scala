// SPDX-License-Identifier: GPL-2.0-only
// Whole-component test: the Qpx Wishbone register window driven across both
// clock domains, sys for the bus and qpx for the engine. The bus is driven by
// hand, one blocking classic cycle at a time.

package qpx.sim

import spinal.core._
import spinal.core.sim._
import qpx._
import qpx.Qpx._

object QpxBusSim {
  def main(args : Array[String]) : Unit = {
    SimUtil.parse(args, "qpx-bus"); run()
  }

  def run() : Unit = SimUtil.cfg
    .compile(new Qpx(SimUtil.unit))
    .doSim("qpx-bus") { dut =>
      // Unequal periods, so the crossings see a moving phase; a tick is a qpx period.
      dut.sysCd.forkStimulus(14)
      dut.qpxCd.forkStimulus(10)
      SimTimeout(2000000)

      dut.io.wb.CYC #= false
      dut.io.wb.STB #= false
      dut.io.qpx_t0 #= false          // released: the timebase free-runs
      // Nothing publishes in this test; the mirror is SystemSim's business.
      for (u <- 0 until dut.p.nodes) dut.io.shadowsIn(u) #= 0
      dut.io.busy #= 0
      dut.io.roResult.foreach(_ #= 0)
      dut.io.roValid.foreach(_ #= 0)
      dut.sysCd.waitSampling(5)

      // One classic cycle held until ACK, then one idle cycle; ADR counts words.
      def wb(write : Boolean, addr : Int, data : Long) : Long = {
        val b = dut.io.wb
        b.CYC      #= true
        b.STB      #= true
        b.WE       #= write
        b.ADR      #= addr >> 2
        b.SEL      #= 0xf
        b.DAT_MOSI #= data
        dut.sysCd.waitSamplingWhere(b.ACK.toBoolean)
        val r = b.DAT_MISO.toBigInt.toLong & 0xffffffffL
        b.CYC      #= false
        b.STB      #= false
        dut.sysCd.waitSampling()
        r
      }
      def wr(addr : Int, v : Long) : Unit = wb(write = true, addr, v)
      def rd(addr : Int) : Long           = wb(write = false, addr, 0)

      assert(rd(R_MAGIC) == (MAGIC.toLong & 0xffffffffL),
        f"magic mismatch: 0x${rd(R_MAGIC)}%08x")

      // The unit mask: the instance implements ceil(nodes/32) words, the rest reads zero and ignores writes.
      val maskWords = (dut.p.nodes + 31) / 32
      assert(rd(R_UNIT_MASK) == 0, "unit mask not degenerate at reset")
      wr(R_UNIT_MASK, 0x3)
      wr(R_UNIT_MASK + 4 * maskWords, 0x80000000L)
      assert(rd(R_UNIT_MASK) == 0x3, "unit mask word 0 does not hold")
      assert(rd(R_UNIT_MASK + 4 * maskWords) == 0,
        "a word past the instance's units is not neutral")
      assert(rd(R_UNIT_MASK + UNIT_MASK_SIZE - 4) == 0,
        "the window's last word is not neutral")

      // Load four pulses and a halt over the bus; word i goes to PROG_BASE + i*4.
      val prog = Asm.assemble(Asm.unitBlock(0, """
          |5  pulse 1 1
          |0  pulse 2 2
          |1  pulse 3 3
          |1  pulse 0 4
          |10 halt
          |""".stripMargin)).words
      for ((w, i) <- prog.zipWithIndex) wr(PROG_BASE + i * 4, w)

      def snapshot() : Unit = {
        wr(R_SNAPSHOT, 0)
        var guard = 0
        while ((rd(R_SNAPSHOT) & (1 << SNAPSHOT_READY)) == 0) {
          dut.sysCd.waitSampling(); guard += 1
          assert(guard < 1000, "snapshot never became ready")
        }
      }
      def stat(f : (Int, Int)) : Long =
        (rd(R_ENGINE_STAT) >> f._1) & ((1L << f._2) - 1)

      // Arm at a T0 far enough ahead that dispatch fetches before the first schedule point.
      assert(rd(R_SHOT_COUNT) == 1, "shot count does not default to one shot")
      wr(R_SHOT_COUNT, 4)
      assert(rd(R_SHOT_COUNT) == 4, "shot count does not hold its value")
      wr(R_SHOT_COUNT, 1)
      assert((rd(R_IRQ_STATUS) & (1 << IRQ_DONE)) == 0, "run-done pending before any run")
      wr(R_IRQ_ENABLE, 1 << IRQ_DONE)
      assert(!dut.io.irq.toBoolean, "irq asserted before any run")
      snapshot()
      val t0 = rd(R_TIMEBASE_LO) + 500
      wr(R_T0_LO, t0 & 0xffffffffL)
      wr(R_T0_HI, (t0 >> 32) & 0xffffffffL)
      wr(R_CTRL, 1 << CTRL_ARM)

      var status = 0L
      var fault  = 0L
      var guard  = 0
      do {
        snapshot()
        status = stat(STAT_STATUS)
        fault  = stat(STAT_FAULT)
        guard += 1
        assert(status != ST_FAULTED, s"engine faulted with code $fault")
        assert(guard < 10000, s"engine never halted (last status $status)")
      } while (status != ST_HALTED)

      // The halt raised the run-done interrupt; writing 1 clears it.
      assert((rd(R_IRQ_STATUS) & (1 << IRQ_DONE)) != 0, "run-done not pending after halt")
      assert(dut.io.irq.toBoolean, "irq line not raised")
      wr(R_IRQ_STATUS, 1 << IRQ_DONE)
      assert((rd(R_IRQ_STATUS) & (1 << IRQ_DONE)) == 0, "run-done still pending after clear")
      assert(!dut.io.irq.toBoolean, "irq line still up after clear")

      // The demo commits nothing, so it has no result and no shots done.
      assert(rd(R_SHOTS_DONE) == 0, "shots done without a shot instruction")
      assert(rd(R_RESULT) == 0, "a program that commits nothing has no result")

      val pulses = rd(R_PULSE_COUNT)
      assert(pulses == 4, s"pulse count $pulses, expected 4")
      val stopPc = rd(R_STOP_PC)
      assert(stopPc == 4, s"stop pc $stopPc, expected 4 (the halt)")
      val cycles = rd(R_RUN_CYCLES)
      assert(cycles == 17, s"run cycles $cycles, expected 17 (the delta sum)")

      // Holding T=0 pins the counter at zero and reports the tick it was held at.
      snapshot()
      val before = rd(R_TIMEBASE_LO)
      dut.io.qpx_t0 #= true
      dut.qpxCd.waitSampling(10)
      snapshot()
      val at = rd(R_TIMEBASE_LO)
      assert(stat(STAT_T0) == 1, "T=0 held not reported")
      assert(at >= before && at < before + 100,
        s"held at $at, expected the tick around $before, not the pinned counter")

      // A batch of shots: the locals clear at each boundary, so every shot queues the same word.
      dut.io.qpx_t0 #= false
      dut.qpxCd.waitSampling(10)
      val shots = 5
      val batch = Asm.assemble(Asm.unitBlock(0, """
          |loop:
          |20 nop
          |8  set l0
          |8  set l2
          |8  shot loop
          |8  halt
          |""".stripMargin)).words
      for ((w, i) <- batch.zipWithIndex) wr(PROG_BASE + i * 4, w)
      wr(R_SHOT_COUNT, shots)
      snapshot()
      val t0b = rd(R_TIMEBASE_LO) + 500
      wr(R_T0_LO, t0b & 0xffffffffL)
      wr(R_T0_HI, (t0b >> 32) & 0xffffffffL)
      wr(R_CTRL, 1 << CTRL_ARM)
      assert(rd(R_RESULT_LEVEL) == 0, "arming did not leave an empty queue")

      guard = 0
      do {
        snapshot()
        status = stat(STAT_STATUS)
        guard += 1
        assert(guard < 20000, s"batch never halted (last status $status)")
      } while (status != ST_HALTED)

      assert(rd(R_SHOTS_DONE) == shots,
        s"shots done ${rd(R_SHOTS_DONE)}, expected $shots")
      assert(rd(R_RESULT_LEVEL) == shots,
        s"${rd(R_RESULT_LEVEL)} results queued, expected $shots")
      for (i <- 0 until shots) {
        val r = rd(R_RESULT_FIFO)
        assert(r == 0x5, f"shot $i committed 0x$r%x, expected 0x5 (l0|l2)")
      }
      assert(rd(R_RESULT_LEVEL) == 0, "the queue did not drain")
      assert(rd(R_RESULT) == 0x5, "RESULT is not the last committed word")

      snapshot()
      val tbBefore = rd(R_TIMEBASE_LO)
      wr(R_UNIT_ID, 3)
      wr(R_SHOT_COUNT, 7)
      wr(R_IRQ_ENABLE, 1 << IRQ_DONE)
      wr(R_CTRL, 1 << CTRL_RESET)
      assert(rd(R_UNIT_ID) == 0, "UNIT_ID survived the reset")
      assert(rd(R_SHOT_COUNT) == 1, "SHOT_COUNT survived the reset")
      assert(rd(R_IRQ_ENABLE) == 0, "IRQ_ENABLE survived the reset")
      assert(rd(R_RESULT_LEVEL) == 0, "the queue survived the reset")
      snapshot()
      assert(stat(STAT_STATUS) == ST_HALTED, "not HALTED after the reset")
      assert(rd(R_RESULT) == 0, "RESULT survived the reset")
      assert(rd(R_TIMEBASE_LO) > tbBefore, "the reset restarted the timebase")

      println(s"QpxBusSim PASS: armed at T0=$t0, halted at pc $stopPc " +
        s"after $cycles cycles, $pulses pulses, held at $at; " +
        s"$shots shots drained from the queue")
    }
}
