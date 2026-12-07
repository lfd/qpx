// SPDX-License-Identifier: GPL-2.0-only
// The verification suite as one binary: the assembler test, then each
// subsystem against its own model, in sequence in one JVM. Any failure
// throws; --trace and --wave pass through to each suite.

package qpx.sim

object QpxTest {
  def main(args : Array[String]) : Unit = {
    SimUtil.parse(args, "qpx-ee test")
    AsmSim.main(args)
    DelayLineSim.run()
    EngineSim.run()
    SystemSim.run()
    QpxBusSim.run()
    println("QpxTest PASS: all suites")
  }
}
