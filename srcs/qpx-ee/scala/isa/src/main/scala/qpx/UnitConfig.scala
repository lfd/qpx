// SPDX-License-Identifier: GPL-2.0-only
package qpx

import qpx.awg.Slot

/* [unit] and one [unit.variant.<name>] read together: all that qpx.v bakes in. */
case class UnitConfig(
  name      : String,
  slots     : Seq[Slot],
  window    : Int,
  progWords : Int,
  nodes     : Int,
  mmioSize  : Int
) {
  val channels     = slots.size
  // log2Up without SpinalHDL, which the pure island does not have.
  val addressWidth = 32 - Integer.numberOfLeadingZeros(mmioSize - 1)
}

object UnitConfig {
  private val engineKeys = Set("variant", "window", "prog_words", "mmio_size")

  // Every slot declaration carries these; the rest is the slot type's own.
  private val common = Set("type", "note")

  // The readout-result channels in channel order, each with its tone count.
  def roIn(slots : Seq[Slot]) : Seq[(Int, Int)] = slots.zipWithIndex.collect {
    case (s : qpx.awg.SimRoInSlot, c) => (c, s.tones)
  }

  /** The variants of board a system declares. */
  def variants(system : Conf) : Seq[String] = system.sub("unit").sub("variant").keys.sorted

  // The system's one variant; generation writes a single netlist.
  def only(system : Conf) : UnitConfig = variants(system) match {
    case Seq(k) => parse(system, k)
    case ks     => system.fail(s"declares ${ks.size} variants of unit " +
      s"(${ks.mkString(", ")}); generation writes one netlist")
  }

  /** The node numbers the system declares, in order. */
  private def taken(system : Conf) : Seq[Int] = {
    val t = system.sub("nodes")
    t.keys.flatMap(k => scala.util.Try(k.toInt).toOption
                        .orElse(t.fail(s"'${t.at(k)}' is not a segment")))
     .sorted
  }

  /** The nodes a board sits in, in segment order. */
  def boards(system : Conf) : Seq[Conf] = {
    val t = system.sub("nodes")
    taken(system).map(n => t.sub(n.toString)).filter(_.has("unit"))
  }

  /** How wide the mirror is: the highest node plus one. */
  def nodes(system : Conf) : Int = taken(system).lastOption
    .map(_ + 1).getOrElse(system.sub("nodes").fail("no nodes"))

  /** The variant of unit at a position in the system. */
  def at(system : Conf, unit : Int) : UnitConfig =
    parse(system, boards(system)(unit).str("unit"))

  def parse(system : Conf, variant : String) : UnitConfig = {
    val c     = system.sub("unit")
    val board = c.sub("variant").sub(variant)
    c.reject(engineKeys)
    board.reject(Set("slots"))

    val slots = board.indexed("slots").map { s =>
      val name = s.str("type")
      val k = Slot.types.getOrElse(name,
        s.fail(s"${s.at("type")}: unknown slot type '$name' " +
          s"(${Slot.typeNames.mkString(", ")})"))
      s.reject(common ++ k.keys)
      k.build(new Slot.Fields {
        def int(key : String, min : Int, max : Int) = {
          val v = s.int(key)
          if (v < min || v > max) s.fail(s"${s.at(key)} $v outside $min..$max")
          v
        }
        def note = if (s.has("note")) Some(s.str("note")) else None
      })
    }

    val cfg = UnitConfig(
      name      = variant,
      slots     = slots,
      window    = c.int("window"),
      progWords = c.int("prog_words"),
      nodes     = nodes(system),
      mmioSize  = c.int("mmio_size"))
    validate(c, cfg)
    cfg
  }

  private def validate(c : Conf, u : UnitConfig) : Unit = {
    if (u.slots.isEmpty)
      c.fail("'slots' is empty: a unit drives at least one channel")
    if (u.channels > Isa.chMax + 1)
      c.fail(s"${u.channels} slots exceed the ${Isa.chWidth}-bit channel " +
        s"field (max ${Isa.chMax + 1})")
    if (u.window < 1)
      c.fail(s"window ${u.window} must be at least 1")
    if (!isPow2(u.progWords))
      c.fail(s"prog_words ${u.progWords} must be a power of two")
    if (!isPow2(u.mmioSize))
      c.fail(s"mmio_size ${u.mmioSize} must be a power of two")
    if (u.nodes < 1)
      c.fail(s"a system holds at least one participant")
    // Ids Isa.selAny and Isa.selAll name no unit.
    if (u.nodes > Isa.selAny)
      c.fail(s"${u.nodes} nodes exceed the unit field")
  }

  private def isPow2(v : Int) = v > 0 && (v & (v - 1)) == 0
}
