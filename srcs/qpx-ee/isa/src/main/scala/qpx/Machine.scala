// SPDX-License-Identifier: GPL-2.0-only
// The two machine descriptions the assembler resolves symbols against:
// the layout binds qubit roles to channels (qpx-system layout writes it, hands
// amend it), the calibration holds the numbers behind the gate names.

package qpx

import java.nio.file.Paths

/** A layout channel reference: "u0.ch2", readout tones as "u0.ch6/1". */
case class ChanRef(unit : Int, ch : Int, tone : Option[Int]) {
  override def toString = s"u$unit.ch$ch" + tone.map("/" + _).getOrElse("")
}

case class QubitWiring(unit : Int, refs : Map[String, ChanRef])

case class ChanWiring(delay : Option[Double], tof : Option[Double])

// Signal-path latencies: a property of the wiring, not of the calibration.
case class Wiring(defaultDelay : Double, defaultTof : Double,
                  channel : Map[ChanRef, ChanWiring])

case class Layout(units : Int, qubits : Map[String, QubitWiring],
                  coupling : Map[(String, String), ChanRef],
                  wiring : Option[Wiring])

case class QubitCalib(frequency : Double, resonator : Double,
                      xy : Map[String, Double], roGain : Option[Double])

case class Waveform(shape : String, duration : Double, sigma : Double)

case class Fsim(swap : Double, cphase : Double)

case class Pulse(waveform : String, turn : Option[Double],
                 fsim : Option[Fsim])

case class GateDef(pulse : String, phase : Double)

case class Calib(name : String, waveforms : Map[String, Waveform],
                 pulses : Map[String, Pulse],
                 qubits : Map[String, QubitCalib],
                 couplings : Map[(String, String), Map[String, Double]],
                 gates : Map[String, GateDef])

case class Machine(layout : Layout, calib : Calib,
                   dPub : Int = 0, dRo : Int = 0, window : Int = 0,
                   nodes : Int = 0)

object Machine {
  // The machine a system describes: its layout, calibration and timing.
  def read(systemPath : String) : Machine = {
    val system = Conf.read(systemPath)
    // The lookahead the generated lead has to clear lives with the engine.
    val unit = system.sub("unit")
    Machine(layoutOf(system), Calib.read(pinned(system, "calib")),
            dPub     = system.int("d_pub"),
            dRo      = system.int("d_ro"),
            window   = unit.int("window"),
            nodes = UnitConfig.nodes(system))
  }

  /** The wiring a system pins, held against the unit count it declares. */
  private[qpx] def layoutOf(system : Conf) : Layout = {
    val layout = Layout.read(pinned(system, "layout"))
    val n      = UnitConfig.boards(system).size
    if (n != layout.units)
      system.fail(s"declares $n units; the layout has ${layout.units}")
    layout
  }

  // A file the system pins, resolved relative to the system file.
  private[qpx] def pinned(system : Conf, key : String) : String =
    Paths.get(system.where).toAbsolutePath.getParent
      .resolve(system.str(key)).toString

  // An edge is unordered: its key is the sorted pair.
  private[qpx] def edge(a : String, b : String) : (String, String) =
    if (a <= b) (a, b) else (b, a)

  // The optional `coupling` table: keys are qubit pairs "qa,qb" over `qubits`.
  private[qpx] def edges[T](c : Conf, qubits : Set[String])
                           (value : (Conf, String) => T)
      : Map[(String, String), T] =
    if (!c.has("coupling")) Map.empty[(String, String), T]
    else {
      val ct = c.sub("coupling")
      ct.keys.sorted.map { k =>
        val pair = k.split(',').map(_.trim)
        if (pair.length != 2)
          ct.fail(s"coupling key '$k' is not a pair 'qa,qb'")
        pair.filterNot(qubits.contains).foreach(q =>
          ct.fail(s"coupling '$k' names unknown qubit '$q'"))
        edge(pair(0), pair(1)) -> value(ct, k)
      }.toMap
    }
}

object Layout {
  val roles = Set("xy", "z", "ro_o", "ro_i")

  private val refRe = """^u(\d+)\.ch(\d+)(?:/(\d+))?$""".r

  // A channel reference from its digit groups; `t` is null without a tone.
  private def refOf(c : Conf, what : String, u : String, ch : String,
                    t : String) : ChanRef = {
    def num(s : String, max : Int, name : String) : Int = {
      val v = scala.util.Try(s.toInt).getOrElse(-1)
      if (v < 0 || v > max)
        c.fail(s"$what: $name $s out of range (0..$max)")
      v
    }
    ChanRef(num(u, Isa.unitMax, "unit"), num(ch, Isa.chMax, "channel"),
            Option(t).map(s => num(s, Isa.rbDiscMax, "tone")))
  }

  private def chanRef(c : Conf, key : String) : ChanRef = c.str(key) match {
    case refRe(u, ch, t) => refOf(c, c.at(key), u, ch, t)
    case v => c.fail(
      s"${c.at(key)}: '$v' is not a channel ('u0.ch2', tones 'u0.ch6/1')")
  }

  private def chanOf(c : Conf, s : String) : ChanRef = s match {
    case refRe(u, ch, t) => refOf(c, s"'$s'", u, ch, t)
    case _ => c.fail(s"'$s' is not a channel ('u0.ch2')")
  }

  private def opt(c : Conf, key : String) : Option[Double] =
    if (c.has(key)) Some(c.dbl(key)) else None

  // The wiring table is optional: None means the latencies are not modelled.
  private def wiring(c : Conf) : Option[Wiring] =
    if (!c.has("wiring")) None else {
      val w = c.sub("wiring")
      w.reject(Set("default_delay", "default_tof", "channel"))
      val chans =
        if (!w.has("channel")) Map.empty[ChanRef, ChanWiring]
        else {
          val t = w.sub("channel")
          t.keys.map { k =>
            val e = t.sub(k)
            e.reject(Set("delay", "tof"))
            chanOf(t, k) -> ChanWiring(opt(e, "delay"), opt(e, "tof"))
          }.toMap
        }
      Some(Wiring(w.dbl("default_delay"), w.dbl("default_tof"), chans))
    }

  def read(path : String) : Layout = parse(Conf.read(path))

  def parse(c : Conf) : Layout = {
    c.reject(Set("units", "qubits", "coupling", "wiring"))

    val units = c.int("units")
    val qt = c.sub("qubits")
    val qubits = qt.keys.sorted.map { q =>
      val t = qt.sub(q)
      t.reject(roles + "unit")
      val refs = roles.toSeq.filter(t.has).map(r => r -> chanRef(t, r)).toMap
      val unit = t.int("unit")
      if (unit < 0 || unit >= units)
        t.fail(s"${t.at("unit")} $unit outside 0..${units - 1}")
      q -> QubitWiring(unit, refs)
    }.toMap

    Layout(units, qubits, Machine.edges(c, qubits.keySet)(chanRef),
           wiring(c))
  }
}

object Calib {
  private val waveformShapes = Set("drag", "flat_top")
  private val waveformKeys   = Set("shape", "duration", "sigma")
  private val pulseKeys      = Set("waveform", "turn", "swap", "cphase")
  private val gateKeys       = Set("pulse", "phase")

  def read(path : String) : Calib = parse(Conf.read(path))

  def parse(c : Conf) : Calib = {
    val dev = c.sub("device")
    dev.reject(Set("name"))

    val wt = c.sub("waveforms")
    val waveforms = wt.keys.sorted.map { w =>
      val t     = wt.sub(w)
      val shape = t.str("shape")
      if (!waveformShapes.contains(shape))
        t.fail(s"${t.at("shape")}: unknown waveform shape '$shape' " +
          s"(${waveformShapes.toSeq.sorted.mkString(", ")})")
      t.reject(waveformKeys)
      w -> Waveform(shape, t.dbl("duration"), t.dbl("sigma"))
    }.toMap

    val pt = c.sub("pulses")
    val pulses = pt.keys.sorted.map { p =>
      val t = pt.sub(p)
      t.reject(pulseKeys)
      val wf = t.str("waveform")
      if (!waveforms.contains(wf))
        t.fail(s"${t.at("waveform")}: unknown waveform '$wf' " +
          s"(${waveforms.keys.toSeq.sorted.mkString(", ")})")
      val coupler = t.has("swap") || t.has("cphase")
      if (t.has("turn") == coupler)
        t.fail(s"${pt.at(p)} drives a qubit with a turn or phases a pair " +
          s"with swap/cphase, and this one does " +
          s"${if (coupler) "both" else "neither"}")
      p -> Pulse(wf, if (t.has("turn")) Some(t.dbl("turn")) else None,
                 if (!coupler) None
                 else Some(Fsim(if (t.has("swap")) t.dbl("swap") else 0.0,
                                if (t.has("cphase")) t.dbl("cphase") else 0.0)))
    }.toMap

    def pulseOf(t : Conf, p : String) : Pulse =
      pulses.getOrElse(p, t.fail(s"${t.at(p)}: no pulse '$p' " +
        s"(${pulses.keys.toSeq.sorted.mkString(", ")})"))

    val gt = c.sub("gates")
    val gates = gt.keys.sorted.map { g =>
      val t = gt.sub(g)
      t.reject(gateKeys)
      val p = t.str("pulse")
      if (!pulses.contains(p))
        t.fail(s"${t.at("pulse")}: unknown pulse '$p' " +
          s"(${pulses.keys.toSeq.sorted.mkString(", ")})")
      if (pulses(p).fsim.isDefined && t.has("phase"))
        t.fail(s"${t.at("phase")}: '$p' is a coupler pulse and has no " +
          s"carrier to put an axis on")
      g -> GateDef(p, if (t.has("phase")) t.dbl("phase") else 0.0)
    }.toMap

    val qubits = c.keys.sorted
      .filterNot(Set("device", "waveforms", "pulses", "gates", "coupling",
                     "readout", "flux"))
      .map { q =>
        val t = c.sub(q)
        t.reject(Set("qubit_frequency", "resonator_frequency", "t1", "t2",
                     "xy", "ro"))
        val xy = if (!t.has("xy")) Map.empty[String, Double]
          else {
            val xt = t.sub("xy")
            xt.keys.sorted.map { p =>
              if (pulseOf(xt, p).turn.isEmpty)
                xt.fail(s"${xt.at(p)}: '$p' phases a pair, so it belongs " +
                  s"on an edge and not on a qubit")
              p -> xt.dbl(p)
            }.toMap
          }
        val roGain = if (!t.has("ro")) None else {
          val rt = t.sub("ro")
          rt.reject(Set("gain"))
          Some(rt.dbl("gain"))
        }
        q -> QubitCalib(t.dbl("qubit_frequency"), t.dbl("resonator_frequency"),
                        xy, roGain)
      }.toMap

    val couplings = Machine.edges(c, qubits.keySet) { (ct, k) =>
      val et = ct.sub(k)
      et.keys.sorted.map { p =>
        if (pulseOf(et, p).fsim.isEmpty)
          et.fail(s"${et.at(p)}: '$p' turns one qubit, so it belongs on a " +
            s"qubit and not on an edge")
        p -> et.dbl(p)
      }.toMap
    }

    Calib(dev.str("name"), waveforms, pulses, qubits, couplings, gates)
  }
}
