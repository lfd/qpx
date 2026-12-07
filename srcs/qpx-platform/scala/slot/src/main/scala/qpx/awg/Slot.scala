// SPDX-License-Identifier: GPL-2.0-only
// What sits at the end of one engine channel: the slot declarations, pure
// Scala without the RTL toolchain. A unit's channel complement is an ordered
// list of slots, each naming one component type.

package qpx.awg

sealed trait Slot {
  def typeName : String
  def note : Option[String]
}

// The generic simulation models.
sealed trait SimSlot extends Slot

case class SimXySlot(note : Option[String] = None) extends SimSlot {
  val typeName = "sim_xy"
}

// Qubit Z and coupler bias are one type.
case class SimFluxSlot(note : Option[String] = None) extends SimSlot {
  val typeName = "sim_flux"
}

// The readout drive: a comb of `tones` tones.
case class SimRoOutSlot(tones : Int,
                        note : Option[String] = None) extends SimSlot {
  val typeName = "sim_ro_out"
}

// The capture end: a pulse arms `tones` discriminators, `readback` reads one result.
case class SimRoInSlot(tones : Int,
                       note : Option[String] = None) extends SimSlot {
  val typeName = "sim_ro_in"
}

object Slot {
  // The tone ceiling of one feedline.
  val maxTones = 16

  // The fields a slot declaration offers, supplied by whoever reads the machine description.
  trait Fields {
    def int(key : String, min : Int, max : Int) : Int
    def note : Option[String]
  }

  // A slot type: its id, the keys it accepts beyond the common ones, and how to build it.
  case class Type(id : Int, keys : Set[String], build : Fields => Slot)

  // Ids are an ABI: qpx-ee gen emits them as a C enum. Append, never renumber.
  val types : Map[String, Type] = Map(
    "sim_xy"     -> Type(0, Set.empty,    f => SimXySlot(f.note)),
    "sim_flux"   -> Type(1, Set.empty,    f => SimFluxSlot(f.note)),
    "sim_ro_out" -> Type(2, Set("tones"), f => SimRoOutSlot(f.int("tones", 1, maxTones), f.note)),
    "sim_ro_in"  -> Type(3, Set("tones"), f => SimRoInSlot (f.int("tones", 1, maxTones), f.note)))

  val typeNames : Seq[String] = types.keys.toSeq.sorted

  // Whether a channel carries an XY phase frame, hence accepts rz.
  def framesPhase(s : Slot) : Boolean = s.isInstanceOf[SimXySlot]

  require(types.values.map(_.id).toSet.size == types.size,
    "two slot types share a type id")
}
