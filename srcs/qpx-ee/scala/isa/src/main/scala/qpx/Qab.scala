// SPDX-License-Identifier: GPL-2.0-only
// The unit image of the machine qpx-ee: the engine's view over the .qab
// container, and the chunks it defines.

package qpx

import scala.collection.mutable

import qpx.qab.{Buf, Chunk, Format, Rd, SystemImage, UnitImage}

object Qab {
  val machine = "qpx-ee"

  val PROFILES      = 0x80                // per-channel profile memory image
  val PROFILE_NOTES = 0x81                // u32 count, { u32 ch, u32 prof, note }
  val WAVEFORMS     = 0x82                // u32 count, { u32 id, char name[16] }
  val RESULTMAP     = 0x83                // u32 count, { u32 lbit, name }
  val UNIT_MASK     = 0x84                // n u32: word w is units 32w..32w+31
  val chunks : Seq[(String, Int)] = Seq(
    "PROFILES" -> PROFILES, "PROFILE_NOTES" -> PROFILE_NOTES,
    "WAVEFORMS" -> WAVEFORMS, "RESULTMAP" -> RESULTMAP,
    "UNIT_MASK" -> UNIT_MASK)

  // The WAVEFORMS name field; a reader takes the record size from (chunk size - 4) / count.
  val waveNameLen = 16

  // Profile types of a PROFILES channel block; the record layout is fixed per type.
  val PT_XY   = 0                         // u32 wave_id, u16 phase, turn, f64 amp, freq
  val PT_RO_O = 1                         // f64 freq, gain
  val PT_FLUX = 2                         // u32 wave_id, u16 swap, cphase, f64 amp, duration
  val profileTypes : Seq[(String, Int)] = Seq(
    "xy" -> PT_XY, "ro_o" -> PT_RO_O, "flux" -> PT_FLUX)

  type UnitTest = qpx.qab.UnitTest
  val UnitTest  = qpx.qab.UnitTest
  type Decoder  = qpx.qab.Decoder
  val Decoder   = qpx.qab.Decoder
  val utKeys    = Format.utKeys

  val META_UNIT_ID    = 0
  val metaKeys : Seq[(String, Int)] =
    Seq("UNIT_ID" -> META_UNIT_ID)

  // The participant set rides its own UNIT_MASK section, not a META scalar.
  case class Meta(unitId : Option[Int] = None,
                  unitMask : Option[BigInt] = None) {
    def isEmpty : Boolean = unitId.isEmpty && unitMask.isEmpty
    def entries : Seq[(Int, Long)] =
      unitId.map(v => META_UNIT_ID -> v.toLong).toSeq
  }

  private def metaOf(entries : Seq[(Int, Long)]) : Meta =
    entries.foldLeft(Meta()) { case (m, (k, v)) => k match {
      case META_UNIT_ID => m.copy(unitId = Some(v.toInt))
      case _            => m
    }}

  private def maskWords(m : BigInt) : Seq[Long] =
    (0 until math.max(1, (m.bitLength + 31) / 32))
      .map(w => ((m >> (32 * w)) & 0xffffffffL).toLong)

  private def maskOf(r : Rd, size : Int) : BigInt =
    (0 until size / 4).foldLeft(BigInt(0)) { (m, w) =>
      m | (BigInt(r.u32() & 0xffffffffL) << (32 * w))
    }

  /** One unit's program: where it runs, its words, labels and declarations. */
  case class Image(unit : Int, words : Seq[Long], symbols : Map[String, Int],
                   unittest : Option[UnitTest] = None,
                   meta : Option[Meta] = None,
                   profiles : Seq[Profile] = Nil,
                   results : Seq[(Int, String)] = Nil,
                   waves : Seq[String] = Nil,   // index = wave id
                   chunks : Seq[Chunk] = Nil)   // the machine chunks the engine does not define

  /** A whole program: one image per unit, plus the chunks above them. */
  case class Container(units : Seq[Image], unittest : Option[UnitTest] = None,
                       decoders : Seq[Decoder] = Nil) {
    def unit(id : Int) : Option[Image] = units.find(_.unit == id)
    def only : Image = {
      require(units.size == 1,
        s"expected a single-unit program, found ${units.size} units")
      units.head
    }
  }

  private def codeBytes(words : Seq[Long]) : Buf = {
    val b = new Buf
    words.foreach(b.u32)
    b
  }

  private def maskBytes(m : BigInt) : Buf = {
    val b = new Buf
    maskWords(m).foreach(b.u32)
    b
  }

  // The wire id of a .profile row's type name.
  private val typeIds : Map[String, Int] = profileTypes.toMap

  private def profileType(p : Profile) : Int = typeIds(p.typeName)

  // Angles ride as a 16-bit fraction of a turn, the unit of the phase frame.
  private def turns16(deg : Double) : Long =
    Math.floorMod(Math.round(deg / 360.0 * (Isa.phaseMax + 1)),
                  (Isa.phaseMax + 1).toLong)

  private def degrees(v : Long) : Double = v * 360.0 / (Isa.phaseMax + 1)

  // One record in the device layout; a waveform rides as its id.
  private def record(b : Buf, p : Profile, waveId : String => Int) : Unit =
    p match {
      case XyProfile(_, _, wf, amp, freq, phase, turn, _) =>
        b.u32(waveId(wf)).u16(turns16(phase)).u16(turns16(turn))
         .f64(amp).f64(freq)
      case FluxProfile(_, _, wf, amp, dur, swap, cphase, _) =>
        b.u32(waveId(wf)).u16(turns16(swap)).u16(turns16(cphase))
         .f64(amp).f64(dur)
      case RoOutProfile(_, _, freq, gain, _) =>
        b.f64(freq).f64(gain)
    }

  private def readRecord(r : Rd, ch : Int, prof : Int, pt : Int) : Profile =
    pt match {
      case PT_XY =>
        val wf = r.int()
        val phase = degrees(r.u16())
        val turn  = degrees(r.u16())
        XyProfile(ch, prof, wf.toString, r.f64(), r.f64(), phase, turn)
      case PT_FLUX =>
        val wf = r.int()
        val swap   = degrees(r.u16())
        val cphase = degrees(r.u16())
        FluxProfile(ch, prof, wf.toString, r.f64(), r.f64(), swap, cphase)
      case PT_RO_O =>
        RoOutProfile(ch, prof, r.f64(), r.f64())
    }

  // A record's size per type, measured off the reader.
  private val profileStride : Map[Int, Int] = profileTypes.map { case (_, pt) =>
    val r = new Rd(new Array[Byte](64), 0)   // wider than any record
    readRecord(r, 0, 0, pt)
    pt -> r.at
  }.toMap

  require(profileTypes.forall { case (_, pt) =>
    val b = new Buf
    record(b, readRecord(new Rd(new Array[Byte](64), 0), 0, 0, pt), _ => 0)
    b.size == profileStride(pt)
  }, "a profile record is written at a size other than the one it is read at")

  private def waveIdOf(profiles : Seq[Profile]) : Map[String, Int] =
    profiles.collect {
      case p : XyProfile   => p.waveform
      case p : FluxProfile => p.waveform
    }.distinct.sorted.zipWithIndex.toMap

  private def waveformsBytes(waveId : Map[String, Int]) : Buf = {
    val b = new Buf
    b.count(waveId.toSeq.sortBy(_._2)) { case (name, id) =>
      b.u32(id).strN(name, waveNameLen)
    }
  }

  private def wavesOf(r : Rd, size : Int) : Map[Int, String] = {
    val n      = r.int()
    require(n >= 0, "qab: WAVEFORMS has a negative count")
    val stride = if (n == 0) 0 else (size - 4) / n
    require(n == 0 || stride >= 4 + waveNameLen,
      "qab: WAVEFORMS records are shorter than an id and a name")
    (0 until n).map { _ =>
      val id   = r.int()
      val name = r.strN(waveNameLen)
      r.skip(stride - 4 - waveNameLen)
      id -> name
    }.toMap
  }

  // PROFILES: u32 total_size, then per channel { u32 ch, u32 type, u32 size, dense records }.
  private def profilesBytes(profiles : Seq[Profile],
                            waveId : Map[String, Int]) : Buf = {
    val body = new Buf
    for ((ch, ps) <- profiles.groupBy(_.ch).toSeq.sortBy(_._1)) {
      val pt     = profileType(ps.head)
      require(ps.forall(p => profileType(p) == pt),
        s"qab: channel $ch mixes profile types")
      val stride = profileStride(pt)
      val max    = ps.map(_.prof).max
      val byProf = ps.map(p => p.prof -> p).toMap
      body.u32(ch).u32(pt).u32(stride * (max + 1))
      for (i <- 0 to max) byProf.get(i) match {
        case Some(p) => record(body, p, waveId)
        case None    => body.zeros(stride)
      }
    }
    new Buf().u32(body.size).raw(body)
  }

  private def profilesOf(r : Rd, bytes : Int) : Seq[Profile] = {
    val total = r.int()
    require(total >= 0 && total <= bytes - r.at,
      "qab: PROFILES overruns its chunk")
    val end   = r.at + total
    val out   = mutable.ArrayBuffer[Profile]()
    while (r.at < end) {
      val ch     = r.int()
      val pt     = r.int()
      val size   = r.int()
      require(profileStride.contains(pt),
        s"qab: unknown profile type $pt on channel $ch")
      require(size >= 0 && size <= end - r.at,
        s"qab: the profiles of channel $ch overrun PROFILES")
      val stride = profileStride(pt)
      val next   = r.at + size
      for (i <- 0 until size / stride) out += readRecord(r, ch, i, pt)
      r.at = next
    }
    out.toSeq
  }

  private def noteBytes(profiles : Seq[Profile]) : Buf = {
    val b = new Buf
    b.count(profiles.filter(_.note.isDefined).sortBy(p => (p.ch, p.prof))) {
      p => b.u32(p.ch).u32(p.prof).str(p.note.get)
    }
  }

  private def notesOf(r : Rd) : Map[(Int, Int), String] =
    r.count {
      val ch = r.int()
      val prof = r.int()
      (ch, prof) -> r.str()
    }.toMap

  private def resultBytes(results : Seq[(Int, String)]) : Buf = {
    val b = new Buf
    b.count(results) { case (lbit, name) => b.u32(lbit).str(name) }
  }

  private def resultsOf(r : Rd) : Seq[(Int, String)] =
    r.count {
      val lbit = r.int()
      lbit -> r.str()
    }

  private def unitImage(img : Image) : UnitImage = {
    val own = mutable.ArrayBuffer[Chunk]()
    def add(typ : Int, b : Buf) : Unit = own += Chunk(typ, b.toSeq)

    img.meta.flatMap(_.unitMask).foreach(m => add(UNIT_MASK, maskBytes(m)))
    // A declared .waveforms table numbers the ids; else the sorted names do.
    val waveId =
      if (img.waves.nonEmpty) img.waves.zipWithIndex.toMap
      else waveIdOf(img.profiles)
    for (w <- waveIdOf(img.profiles).keys)
      require(waveId.contains(w),
        s"waveform '$w' is not in the image's waveform table")
    if (img.profiles.nonEmpty)
      add(PROFILES, profilesBytes(img.profiles, waveId))
    if (waveId.nonEmpty) add(WAVEFORMS, waveformsBytes(waveId))
    if (img.profiles.exists(_.note.isDefined))
      add(PROFILE_NOTES, noteBytes(img.profiles))
    if (img.results.nonEmpty) add(RESULTMAP, resultBytes(img.results))
    own ++= img.chunks

    UnitImage(machine, img.unit, codeBytes(img.words).toSeq, img.symbols,
              img.unittest, img.meta.map(_.entries).getOrElse(Nil), own.toSeq)
  }

  def imageOf(u : UnitImage) : Image = {
    require(u.machine == machine,
      s"qab: unit ${u.unit} is built for machine '${u.machine}', not '$machine'")
    require(u.code.size % 4 == 0, "qab: CODE is not whole words")
    val code  = new Rd(u.code.toArray)
    val words = (0 until u.code.size / 4).map(_ => code.u32())

    def own[T](typ : Int)(f : (Rd, Int) => T) : Option[T] =
      u.chunk(typ).map(p => f(new Rd(p.toArray), p.size))

    val mask     = own(UNIT_MASK)(maskOf)
    val profiles = own(PROFILES)(profilesOf).getOrElse(Nil)
    val waves    = own(WAVEFORMS)(wavesOf).getOrElse(Map.empty[Int, String])
    val notes    = own(PROFILE_NOTES)((r, _) => notesOf(r))
                     .getOrElse(Map.empty[(Int, Int), String])
    val results  = own(RESULTMAP)((r, _) => resultsOf(r)).getOrElse(Nil)

    val meta =
      if (u.meta.isEmpty && mask.isEmpty) None
      else Some(metaOf(u.meta).copy(unitMask = mask))
    def wave(w : String) : String = waves.getOrElse(w.toInt, w)
    val noted = profiles.map {
      case p : XyProfile    => p.copy(waveform = wave(p.waveform),
                                      note = notes.get((p.ch, p.prof)))
      case p : FluxProfile  => p.copy(waveform = wave(p.waveform),
                                      note = notes.get((p.ch, p.prof)))
      case p : RoOutProfile => p.copy(note = notes.get((p.ch, p.prof)))
    }
    Image(u.unit, words, u.symbols, u.unittest, meta, noted, results,
          waves.toSeq.sortBy(_._1).map(_._2),
          u.chunks.filterNot(c => chunks.exists(_._2 == c.typ)))
  }

  /** One unit's program as an image of its own: the bytes LOAD ships. */
  def writeImage(img : Image) : Array[Byte] =
    qpx.qab.Container.write(unitImage(img))

  /** The system image: one UNIT chunk per unit. */
  def write(container : Container) : Array[Byte] =
    qpx.qab.Container.write(SystemImage(
      container.units.map(unitImage), container.unittest, container.decoders))

  /** Read either image; a unit image answers as a container of one. */
  def read(bytes : Array[Byte]) : Container = {
    val s = qpx.qab.Container.read(bytes)
    Container(s.units.map(imageOf), s.unittest, s.decoders)
  }
}
