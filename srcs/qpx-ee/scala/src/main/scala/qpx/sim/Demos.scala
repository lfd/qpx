// SPDX-License-Identifier: GPL-2.0-only
// The demo programs (configs/demo/demos, bundled as classpath resources),
// assembled: the single source of the sim fixtures.

package qpx.sim

import qpx.Asm

object Demos {
  private def resource(path : String) : Option[String] = {
    Option(getClass.getResourceAsStream(path)).map { in =>
      try scala.io.Source.fromInputStream(in, "UTF-8").mkString
      finally in.close()
    }
  }

  def text(name : String) : String =
    resource(s"/qas/$name.qas").getOrElse(
      sys.error(s"demo program not found on classpath: /qas/$name.qas"))

  // The assembled words of demo `name` (without the .qas suffix).
  def apply(name : String) : Seq[Long] = assembled(name).words

  // The full assembly result; a .qgs lowers against the demo bundle.
  def assembled(name : String) : qpx.Assembled =
    resource(s"/qas/$name.qas").map(Asm.assemble).getOrElse {
      val qgs = resource(s"/qgs/$name.qgs").getOrElse(
        sys.error(s"demo program not found on classpath: $name (.qas/.qgs)"))
      Asm.assemble(Asm.lower(qgs, SimUtil.machine))
    }
}
