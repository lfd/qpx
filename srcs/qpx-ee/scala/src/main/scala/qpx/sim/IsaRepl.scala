// SPDX-License-Identifier: GPL-2.0-only
// Interactive stepper over the golden model: pc, target, schedule points and
// state bits, with no RTL. Run: qpx-ee repl prog.qas (a .qas source or a .qab).
// A state poke takes effect at once and is read at the next schedule point.

package qpx.sim

import qpx.{Asm, Conf, Isa, Qab, UnitConfig}
import qpx.awg.Slot
import java.nio.file.{Files, Paths}
import scala.collection.mutable
import scala.io.StdIn

object IsaRepl extends App {

  // The system's, so cycle counts read here predict the engine's.
  private val defaultDPub = SimUtil.machine.dPub

  private case class Cli(prog : String = "", dPub : Int = defaultDPub,
                         unit : Option[Int] = None)

  private val cli = {
    val b = scopt.OParser.builder[Cli]
    import b._
    scopt.OParser.sequence(
      programName("qpx-ee repl"),
      head("step a QPX program (assembly source or assembled binary) on the",
           "golden model; 'h' at the prompt lists commands"),
      arg[String]("<program.qas|.qab>").action((v, c) => c.copy(prog = v)),
      opt[Int]("d-pub").valueName("<ticks>")
        .action((v, c) => c.copy(dPub = v))
        .text(s"global-write publish latency in ticks (default $defaultDPub, the system's)"),
      opt[Int]("unit").valueName("<id>")
        .action((v, c) => c.copy(unit = Some(v)))
        .text("which unit to step, for a program covering more than one"),
      checkConfig(c => if (c.dPub >= 2) success
                       else failure("d-pub must be >= 2")),
      b.help('h', "help")   // qualified: the repl has its own help()
    )
  }

  var t0 : Long = 100

  private val conf : Cli =
    scopt.OParser.parse(cli, args, Cli()).getOrElse(sys.exit(2))
  val dPub = conf.dPub

  private val loaded : (Int, Seq[Long], Map[String, Int]) = {
    val units : Seq[(Int, Seq[Long], Map[String, Int])] =
      if (conf.prog.endsWith(".qab"))
        Qab.read(Files.readAllBytes(Paths.get(conf.prog))).units
          .map(u => (u.unit, u.words, u.symbols))
      else
        Asm.assembleFile(conf.prog).units
          .map(u => (u.unit, u.words, u.symbols))
    val have = units.map(_._1).mkString(", ")
    val one = conf.unit match {
      case Some(u) => units.find(_._1 == u).getOrElse(
        sys.error(s"${conf.prog}: no .unit $u (have $have)"))
      case None if units.size == 1 => units.head
      case None => sys.error(
        s"${conf.prog} covers ${units.size} units; choose one with --unit ($have)")
    }
    one
  }
  val unitId = loaded._1
  val prog = loaded._2
  private val labelsAt = loaded._3.groupBy(_._2).map { case (pc, m) =>
    pc -> m.keys.toSeq.sorted }

  // The stepped unit's slot map; unit 0's where the system has no such unit.
  private val unitConf : UnitConfig = {
    val system = Conf.read(SimUtil.bundle.resolve("system.toml").toString)
    if (unitId >= 0 && unitId < UnitConfig.boards(system).size)
      UnitConfig.at(system, unitId)
    else SimUtil.unit
  }
  private val frameChannels : Set[Int] = unitConf.slots.zipWithIndex.collect {
    case (s, c) if Slot.framesPhase(s) => c
  }.toSet

  val bits = mutable.Set[Int]()

  // A global bit is published D_pub back, so it is visible at the current schedule point.
  def setBit(m : Golden, id : Int, value : Boolean) : Unit =
    if (Isa.isLocal(id)) m.poke(id, value)
    else m.mirror.publish(unitId, id - Isa.gBase, value, m.target - dPub)

  def freshModel = {
    val m = new Golden(prog, t0, dPub = dPub, dRo = SimUtil.machine.dRo,
                       channels = unitConf.channels, unitId = unitId,
                       roIn = UnitConfig.roIn(unitConf.slots).toMap,
                       frameChannels = frameChannels,
                       unitMask = BigInt(1) << unitId)
    bits.foreach(setBit(m, _, value = true))
    m
  }
  var g = freshModel

  // A state-bit name at the prompt, spelt as the assembler spells it: z, lN, gN, gs.
  def parseBit(t : String) : Option[Int] = {
    def num(s : String) = scala.util.Try(s.toInt).toOption
    t match {
      case "z"  => Some(Isa.stateZ)
      case "gs" => Some(Isa.stateGs)
      case s if s.startsWith("l") =>
        num(s.drop(1)).filter(n => n >= 0 && n < Isa.localBits)
          .map(n => Isa.lId(n))
      case s if s.startsWith("g") =>
        num(s.drop(1)).filter(n => n >= 0 && n < Isa.globalBits - 1)
          .map(n => Isa.gId(n))
      case _ => None
    }
  }

  def listing() : Unit =
    for ((w, i) <- prog.zipWithIndex) {
      labelsAt.get(i).foreach(_.foreach(n => println(s"    $n:")))
      val mark = if (!g.done && i == g.pc) "=>" else "  "
      println(f" $mark $i%2d: ${Isa.disasm(w)}")
    }

  def dump() : Unit = {
    val st = if (g.faulted) "FAULTED" else if (g.halted) "HALTED" else "RUN"
    println(f"  pc=${g.pc}  target=${g.target}  selector=${g.selector}  status=$st  steps=${g.steps}")
    println(s"  state bits set: ${
      if (bits.isEmpty) "(none)"
      else bits.toSeq.sorted.map(Isa.bitName).mkString(", ")}")
    if (g.events.nonEmpty) {
      println("  events:")
      g.events.foreach { e =>
        val pred = if (e.stateId == 0) ""
                   else s"  if ${Isa.bitName(e.stateId)}==${if (e.pol) 1 else 0}"
        println(f"    @${e.tick}%-8d pulse ch=${e.ch} prof=${e.prof}$pred")
      }
    }
  }

  def help() : Unit = println(
    """  s [n]        step n instructions (default 1)
      |  r            run to halt/fault
      |  u <tick>     run until the accumulator passes <tick>
      |  d            dump machine state and events
      |  p            program listing with pc marker
      |  set <bit>    set a state bit, e.g. 'set l1'   (z is constant, rejected)
      |  clr <bit>    clear a state bit
      |  t0 <tick>    set T0 and reset
      |  reset        reset the machine (keeps program, T0, state bits)
      |  q            quit""".stripMargin)

  println(s"QPX ISA stepper — ${prog.size} instructions, T0=$t0, D_pub=$dPub. 'h' for help.")
  listing()

  var running = true
  while (running) {
    val line = StdIn.readLine("qpx> ")
    val words = if (line == null) List("q") else line.trim.split("\\s+").toList
    words match {
      case ("q" | "quit") :: _  => running = false
      case ("h" | "help" | "?") :: _ => help()
      case "s" :: rest =>
        scala.util.Try(rest.headOption.map(_.toInt).getOrElse(1)).toOption match {
          case Some(n) =>
            for (_ <- 0 until n if !g.done) println("  " + g.step())
            if (g.done) println(s"  (${if (g.faulted) "faulted" else "halted"})")
          case None => println("  usage: s [n], n a number of instructions")
        }
      case "r" :: _ =>
        while (!g.done && g.steps < 10000) println("  " + g.step())
        if (!g.done) println("  (gave up after 10000 steps — infinite loop?)")
      case "u" :: t :: _ => scala.util.Try(t.toLong).toOption match {
        case Some(until) =>
          while (!g.done && g.target <= until && g.steps < 10000) println("  " + g.step())
        case None => println("  usage: u <tick>, tick a number")
      }
      case "d" :: _ => dump()
      case "p" :: _ => listing()
      case "set" :: b :: _ => parseBit(b) match {
        case Some(Isa.stateZ) => println("  z reads constant 0; refusing")
        case Some(id) =>
          bits += id; setBit(g, id, value = true)
          println(s"  ${Isa.bitName(id)} = 1")
        case None => println(s"  '$b' is not a state bit (z, lN, gN, gs)")
      }
      case "clr" :: b :: _ => parseBit(b) match {
        case Some(id) =>
          bits -= id; setBit(g, id, value = false)
          println(s"  ${Isa.bitName(id)} = 0")
        case None => println(s"  '$b' is not a state bit (z, lN, gN, gs)")
      }
      case "t0" :: t :: _  => scala.util.Try(t.toLong).toOption match {
        case Some(v) => t0 = v; g = freshModel; println(s"  T0=$t0, reset")
        case None    => println("  usage: t0 <tick>, tick a number")
      }
      case "reset" :: _    => g = freshModel; println("  reset")
      case "" :: Nil | Nil => ()
      case other           => println(s"  ? '${other.mkString(" ")}' — 'h' for help")
    }
  }
}
