// SPDX-License-Identifier: GPL-2.0-only
// Unit test for the delay line: an event inserted with depth d on tick t fires
// on tick t+d, once, payload intact. Directed cases, then a randomized soak
// against a Scala model.

package qpx.sim

import spinal.core._
import spinal.core.sim._
import qpx._

import scala.collection.mutable
import scala.util.Random

object DelayLineSim {
  private lazy val p = DelayLineParam(depth = SimUtil.unit.window,
                                      payloadWidth = Isa.slotWidth)

  def main(args : Array[String]) : Unit = { SimUtil.parse(args); run() }

  def run() : Unit = SimUtil.cfg
    .compile(new DelayLine(p))
    .doSim("delayline") { dut =>
      dut.clockDomain.forkStimulus(period = 10)

      println(s"DelayLineSim: L=${p.depth} payload=${p.payloadWidth}b")

      val rand = new Random(42)

      // The model: fire tick -> expected payload; the test never puts two events on one tick.
      val expected = mutable.Map[Long, Int]()
      var tick     = 0L   // counts sampled clock edges
      var fired    = 0
      var inserted = 0

      def idle() : Unit = {
        dut.io.insert.valid #= false
      }

      // An input set at model tick T is sampled at T+1, so an event of depth d is observed at T+d+1.
      def insertAt(depth : Int, payload : Int) : Unit = {
        val at = tick + depth + 1
        assert(!expected.contains(at), s"test bug: two events on fire tick $at")
        dut.io.insert.valid   #= true
        dut.io.insert.depth   #= depth
        dut.io.insert.data    #= payload
        expected(at) = payload
        inserted += 1
        SimUtil.trace(f"[ins ] tick=$tick%-8d depth=$depth%-3d data=0x$payload%04x -> fire@$at")
      }

      // Advance one tick, then check the fire port against the model.
      def step() : Unit = {
        dut.clockDomain.waitSampling()
        tick += 1
        idle()
        val exp = expected.remove(tick)
        val got = dut.io.fire.valid.toBoolean
        assert(got == exp.isDefined,
          s"tick $tick: fire=${got}, expected ${exp.isDefined}")
        if (exp.isDefined) {
          val pay = dut.io.fire.payload.toInt
          assert(pay == exp.get,
            s"tick $tick: payload ${pay}, expected ${exp.get}")
          fired += 1
          SimUtil.trace(f"[fire] tick=$tick%-8d data=0x$pay%04x")
        }
      }

      // Let forkStimulus' reset window pass before the first insert.
      idle()
      dut.clockDomain.waitSampling(5)

      // Minimum depth: fires on the very next tick.
      insertAt(1, 0xA1); step()
      // Maximum depth L.
      insertAt(p.depth, 0xB2)
      for (_ <- 0 until p.depth) step()
      // Several in-flight events in one line, inserted out of fire order.
      insertAt(8, 0xC3); step()
      insertAt(3, 0xD4); step()
      for (_ <- 0 until 10) step()
      // Staggered inserts of equal depth fire on consecutive ticks.
      insertAt(5, 0xE5); step()
      insertAt(5, 0xE6); step()
      for (_ <- 0 until 8) step()

      // Drain whatever the +1 observation offset left pending.
      for (_ <- 0 until p.depth + 2) step()
      assert(expected.isEmpty, s"directed: events left over: $expected")

      var payload = 1
      for (_ <- 0 until 5000) {
        if (rand.nextInt(100) < 60) {
          // Pick a legal depth whose fire tick is still free.
          val free = (1 to p.depth).filter(d => !expected.contains(tick + d + 1))
          if (free.nonEmpty) {
            insertAt(free(rand.nextInt(free.size)), payload & ((1 << p.payloadWidth) - 1))
            payload += 1
          }
        }
        step()
      }
      // Drain.
      for (_ <- 0 until p.depth + 2) step()
      assert(expected.isEmpty, s"soak: events left over: $expected")

      println(f"DelayLineSim PASS: $inserted%d inserted, $fired%d fired, ${tick}%d ticks")
    }
}
