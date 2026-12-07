// SPDX-License-Identifier: GPL-2.0-only
// Assembler test, pure Scala, no RTL: the encoding, the round trips through
// the disassembler and the .qab container, labels, and the error paths.

package qpx.sim

import qpx.{Asm, Isa, Qab}
import qpx.asm.AsmError
import qpx.{XyProfile, RoOutProfile, FluxProfile}

object AsmSim extends App {
  var checks = 0
  def ok(cond : Boolean, what : => String) : Unit = {
    assert(cond, s"AsmSim: $what")
    checks += 1
  }

  // Snippets get the .unit block a source file declares itself.
  def asm(text : String) : qpx.Assembled = Asm.assemble(Asm.unitBlock(0, text))

  // 1) Every assemblable word round-trips through disasm; pulse predicates are local-only.
  val deltas = Seq(0, 1, 20, 100, Isa.deltaMax)
  val states = Seq(0, 1, 2, 31, 32, 63)
  for {
    d  <- deltas
    id <- states
    pl <- Seq(false, true)
    if !(id == 0 && pl)                       // dead encoding, never emitted
  } {
    val words = Seq(
      Isa.br(d, offset = if (id == 0) 3 else -2, state = id, p = pl),
      Isa.halt(d, state = id, p = pl),
      Isa.setb(d, dest = 5, value = true,  state = id, p = pl),
      Isa.setb(d, dest = 40, value = false, state = id, p = pl)
    ) ++ (if (Isa.isLocal(id))
            Seq(Isa.pulse(d, ch = 3, prof = 17, state = id, p = pl))
          else Seq())
    for (w <- words) {
      val back = asm(Isa.disasm(w)).words
      ok(back == Seq(w),
        f"round-trip 0x$w%08x: disasm='${Isa.disasm(w)}' -> $back")
    }
  }

  // nop's wide delta and the unpredicated opcodes round-trip too.
  for (d <- deltas :+ Isa.nopDeltaMax) {
    val w = Isa.nop(d)
    ok(asm(Isa.disasm(w)).words == Seq(w), s"nop round-trip, delta=$d")
  }
  for (d <- deltas; u <- Seq(0, 1, 9, Isa.unitMax)) {
    val w = Isa.sel(d, u)
    ok(asm(Isa.disasm(w)).words == Seq(w), s"sel round-trip, unit=$u")
  }
  for (d <- deltas; o <- Seq(Isa.brOffsetMin, -3, 0, 7, Isa.brOffsetMax)) {
    val w = Isa.shot(d, o)
    ok(asm(Isa.disasm(w)).words == Seq(w),
       s"shot round-trip, delta=$d offset=$o")
  }
  ok(asm("loop:\n    4 shot loop").words == Seq(Isa.shot(4, 0)),
     "shot takes a label like br")
  rejects("shotz l1 -1", "a predicated shot (one commit per shot)")
  for (d <- deltas) {
    val w = Isa.undef(d)
    ok(asm(Isa.disasm(w)).words == Seq(w), s"undef round-trip, delta=$d")
  }
  ok(asm("undef").words == Seq(Isa.undef(0)), "undef -> opcode 0")

  // The binary encoding, pinned as literal words.
  val vectors : Seq[(String, Long)] = Seq(
    "undef"                  -> 0x00000000L,
    "5 halt"                 -> 0x10a00000L,
    "haltnz l3"              -> 0x10000009L,
    "300 nop"                -> 0x2000012cL,
    "20 brz l1 -1"           -> 0x329fff84L,
    "br +3"                  -> 0x30000180L,
    "set l3"                 -> 0x40024000L,
    "clear g0"               -> 0x40100000L,
    "setnz l3 g0"            -> 0x40104009L,
    "mov g0 l3"              -> 0x40102009L,
    "xorn l2 l4"             -> 0x4001e00aL,
    "7 sel 9"                -> 0x50e00009L,
    "sel all"                -> 0x5000ffffL,
    "3 readback 7 2 l1"      -> 0x60672100L,
    "readbacknz l2 7 0 l4"   -> 0x60070287L,
    "4 shot -3"              -> 0x709ffe80L,
    "5 pulse 2 3"            -> 0x80a20180L,
    "pulsenz l3 1 2"         -> 0x80010109L,
    "10 rz 0 128"            -> 0x91400080L,
    "rznz l1 0 64"           -> 0xa0002005L,
    "rzz l1 2 64"            -> 0xa0022004L)
  for ((src, w) <- vectors) {
    val got = asm(src).words
    ok(got == Seq(w),
       f"'$src' encodes as 0x$w%08x, got ${got.map(v => f"0x$v%08x").mkString(" ")}")
  }

  // 2) Canonical: disassembling a whole program re-assembles identically.
  val progText =
    """  # phase-B loop
      |loop:
      |    20 pulse 1 1
      |    20 brz l1 loop      # loop while l1 == 0
      |    10 pulse 3 3
      |    10 halt
      |""".stripMargin
  val prog = asm(progText)
  ok(asm(Asm.disasm(prog.words)).words == prog.words,
     "program disasm is canonical")
  val numbered = Asm.disasm(prog.words, prog.symbols, prog.unittest,
                            numbered = true)
  locally {
    val re = asm(numbered)
    ok(re.words == prog.words && re.symbols == prog.symbols &&
       re.unittest == prog.unittest,
       "the numbered listing re-assembles to the identical container")
  }
  ok(numbered.linesIterator.exists(_.endsWith("# pc 3")),
     "disasm -n appends each line's pc as a comment")
  ok(numbered.contains("brz l1 loop"),
     "disasm -n still resolves labels")

  // 3) Labels resolve to self-relative offsets: the brz at index 1 targets index 0.
  ok(prog.symbols("loop") == 0, "label 'loop' -> index 0")
  ok(prog.words(1) == Isa.br(20, offset = -1, state = Isa.lId(1), p = false),
     "brz l1 loop assembled to br offset -1, state l1")
  ok(prog.words == Seq(
       Isa.pulse(20, 1, 1), Isa.br(20, -1, Isa.lId(1), false),
       Isa.pulse(10, 3, 3), Isa.halt(10)),
     "whole phase-B program matches the hand-built Seq")

  // 4) The mnemonic is the pivot: optional leading delta, positional operands.
  ok(asm("pulse 0 5").words == Seq(Isa.pulse(0, 0, 5)), "delta defaults to 0")
  ok(asm("5 pulse 2 3").words == Seq(Isa.pulse(5, 2, 3)), "leading delta")
  ok(asm("pulsenz l3 1 2").words ==
       Seq(Isa.pulse(0, 1, 2, Isa.lId(3), p = true)),
     "conditional pulse, comma-free")
  ok(asm("pulsenz l3, 1, 2").words ==
       Seq(Isa.pulse(0, 1, 2, Isa.lId(3), p = true)),
     "optional comma tolerated")
  ok(asm("0x14 halt").words == Seq(Isa.halt(20)), "hex delta")

  // 4b) The sreg mnemonics and names.
  ok(asm("set l3").words == Seq(Isa.setb(0, Isa.lId(3), value = true)),
     "set l3")
  ok(asm("clear g0").words == Seq(Isa.setb(0, Isa.gId(0), value = false)),
     "clear g0")
  ok(asm("setnz l3 g0").words ==
       Seq(Isa.setb(0, Isa.gId(0), value = true, state = Isa.lId(3), p = true)),
     "setnz, the one-way predicated set")
  ok(asm("mov g0 l3").words == Seq(Isa.mov(0, Isa.gId(0), Isa.lId(3))),
     "mov is dest first, the pair in one instruction")
  ok(asm("movn l1 g5").words ==
       Seq(Isa.mov(0, Isa.lId(1), Isa.gId(5), p = false)),
     "movn inverts on the way")
  ok(asm("xor l2 l4").words ==
       Seq(Isa.mov(0, Isa.lId(2), Isa.lId(4), xor = true)),
     "xor accumulates onto the destination")
  ok(asm("xorn l2 l4").words ==
       Seq(Isa.mov(0, Isa.lId(2), Isa.lId(4), xor = true, p = false)),
     "xorn")
  rejects("mov g0 z", "z as a mov source")
  rejects("mov z l3", "z as a mov destination")
  ok(asm("brnz g30 -1").words ==
       Seq(Isa.br(0, -1, Isa.gId(30), p = true)),
     "global bit in a branch predicate")
  ok(asm("set gs\nbrz gs -1").words ==
       Seq(Isa.setb(0, Isa.stateGs, value = true),
           Isa.br(0, -1, Isa.stateGs, p = false)),
     "gs, the reserved sync bit, writes and predicates")
  rejects("set g31", "the g31 spelling (write gs)")
  ok(asm("sel all\nsel any").words ==
       Seq(Isa.sel(0, Isa.selAll), Isa.sel(0, Isa.selAny)),
     "the reserved selectors assemble")
  ok(asm(Asm.disasm(Seq(Isa.sel(0, Isa.selAll)))).words ==
       Seq(Isa.sel(0, Isa.selAll)),
     "sel all survives disassembly")
  ok(asm("rznz l1 0 64").words ==
       Seq(Isa.rzc(0, 0, 64, state = Isa.lId(1), p = true)),
     "rznz, the predicated frame advance")
  ok(asm(Asm.disasm(Seq(Isa.rzc(0, 0, 64, state = Isa.lId(1), p = false)))).words ==
       Seq(Isa.rzc(0, 0, 64, state = Isa.lId(1), p = false)),
     "rzz survives disassembly")
  ok(asm("br +3").words == Seq(Isa.br(0, 3)),
     "explicitly signed forward offset")
  ok(asm("sel 9").words == Seq(Isa.sel(0, 9)), "sel")
  ok(asm("200 nop").words == Seq(Isa.nop(200)),
     "nop carries the wide delta")

  // 5) The .qab container round-trips words and symbols; labeled disasm re-assembles to both.
  val img = Qab.read(Qab.write(prog.container)).only
  ok(img.words == prog.words,     "qab round-trips the words")
  ok(img.symbols == prog.symbols, "qab round-trips the symbols")
  ok(Qab.read(Qab.write(prog.container)).units.map(_.unit) == Seq(0),
     "qab round-trips the declared unit")
  ok(Qab.read(Qab.writeImage(prog.only)).only == img,
     "a unit image reads like the system's")
  locally {
    val refused = try { Qab.read(new Array[Byte](8)); false }
                  catch { case _ : IllegalArgumentException => true }
    ok(refused, "a file without a magic is no container")
  }
  val labeled = Asm.disasm(img.words, img.symbols)
  ok(labeled.contains("loop:") && labeled.contains("brz l1 loop"),
     "labeled disasm recovers the label and names the target")
  val re = asm(labeled)
  ok(re.words == prog.words && re.symbols == prog.symbols,
     "labeled disasm re-assembles, symbols preserved")

  // 5c) The .unittest section round-trips container and disassembly; STOP_PC resolves labels.
  val utText =
    """.unittest
      |STOP_PC = stop
      |PULSES  = 1
      |FAULT   = none
      |""".stripMargin
  val utProg = asm("    5 pulse 0 1\nstop:\n    5 halt\n" + utText)
  ok(utProg.unittest == Some(Qab.UnitTest(
       stopPc = Some(1), pulses = Some(1), fault = Some(Isa.faultNone))),
     "unittest keys parse, STOP_PC resolves the label, CYCLES stays absent")
  val utImg = Qab.read(Qab.write(utProg.container)).only
  ok(utImg.unittest == utProg.unittest, "unittest round-trips the container")
  val utBack = asm(
    Asm.disasm(utImg.words, utImg.symbols, utImg.unittest))
  ok(utBack.words == utProg.words && utBack.unittest == utProg.unittest,
     "disasm re-emits the .unittest block, re-assembles identically")
  ok(asm("halt").unittest.isEmpty, "no block, no section")

  // 5d) The .meta section: UNIT_ID round-trips container and disassembly.
  val mProg = asm("halt\n.meta\nUNIT_ID = 3\n")
  ok(mProg.meta == Some(Qab.Meta(unitId = Some(3))), "UNIT_ID parses")
  val mImg = Qab.read(Qab.write(mProg.container)).only
  ok(mImg.meta == mProg.meta, "meta round-trips the container")
  ok(asm(Asm.disasm(mImg.words, mImg.symbols, mImg.unittest,
       mImg.meta)).meta == mProg.meta,
     "disasm re-emits the .meta block")

  // 5d2) UNIT_MASK is one symbolic text key, re-emitted symbolically by the disassembler.
  val mProg2 = Asm.assemble(
    Asm.unitBlock(0, "halt\n.meta\nUNIT_MASK = u0 | u2") +
    Asm.unitBlock(2, "nop\nhalt\n.meta\nUNIT_MASK = u0 | u2"))
  ok(mProg2.units.head.meta.flatMap(_.unitMask) == Some(BigInt(5)),
     "UNIT_MASK parses its unit expression")
  val mImg2 = Qab.read(Qab.write(mProg2.container)).unit(0).get
  ok(mImg2.meta.flatMap(_.unitMask) == Some(BigInt(5)),
     "UNIT_MASK round-trips the container")
  ok(Asm.disasm(mImg2.words, mImg2.symbols, mImg2.unittest, mImg2.meta)
       .contains("UNIT_MASK = u0 | u2"),
     "disasm re-emits the mask symbolically")
  ok(asm("halt\n.meta\nUNIT_MASK = u100")
       .only.meta.flatMap(_.unitMask) == Some(BigInt(1) << 100),
     "a lone unit may name foreign units, like sel")
  rejects(".meta\nUNIT_MASK = u70000", "a unit past the sel space")
  rejects(".meta\nUNIT_MASK = q0", "a mask term that is no unit")
  locally {
    val threw = try {
      Asm.assemble(Asm.unitBlock(0, "halt\n.meta\nUNIT_MASK = u5") +
                   Asm.unitBlock(1, "halt"))
      false
    } catch { case _ : AsmError => true }
    ok(threw, "rejects a mask unit outside a multi-unit container")
  }

  // 5e) The .profile section round-trips the container: quoted notes, waveform names, quarter-turn angles.
  val pProg = asm(
    "halt\n.profile\n" +
    "  0 0 xy   drag20 0.42 5.123e9 0.0 90  \"q0.xy x90\"\n" +
    "  0 1 xy   drag20 0.37 5.087e9 0.0 90  \"second xy\"\n" +
    "  1 0 ro_o 7.1e9 0.8                \"resonator\"\n" +
    "  2 0 flux czflat 0.6 4.0e-8 0 180  \"cz\"\n")
  ok(pProg.only.profiles.flatMap(_.note) ==
     Seq("q0.xy x90", "second xy", "resonator", "cz"),
     "profile row notes parse as quoted fields")
  val pImg = Qab.read(Qab.write(pProg.container)).only
  val pExpect = Seq(
     XyProfile(0, 0, "drag20", 0.42, 5.123e9, 0.0, 90.0, Some("q0.xy x90")),
     XyProfile(0, 1, "drag20", 0.37, 5.087e9, 0.0, 90.0, Some("second xy")),
     RoOutProfile(1, 0, 7.1e9, 0.8, Some("resonator")),
     FluxProfile(2, 0, "czflat", 0.6, 4.0e-8, 0.0, 180.0, Some("cz")))
  ok(pImg.profiles == pExpect,
     "profiles round-trip the container (names -> ids, notes preserved)")
  ok(pImg.waves == Seq("czflat", "drag20"),
     "the waveform table derives sorted and round-trips")
  val once = Qab.write(pProg.container)
  ok(Qab.write(Qab.read(once)).sameElements(once), "qab profile bytes are idempotent")
  ok(asm(Asm.disasm(pImg.words, pImg.symbols, pImg.unittest,
       pImg.meta, pImg.profiles, waves = pImg.waves)).only.profiles == pExpect,
     "disasm re-emits .waveforms and .profile, re-assembles identically")
  rejects(".waveforms\n  drag20\n  drag20", "a duplicate waveform row")
  rejects(".waveforms\n  czflat\n.profile\n  0 0 xy drag20 0.42 5.1e9 0 90",
          "a profile waveform the table does not list")

  // 5f) The .result section, the l-bit -> qubit map, round-trips container and disassembly.
  val rProg = asm("halt\n.result\n  l1 q0\n  l2 q1\n")
  val rImg  = Qab.read(Qab.write(rProg.container)).only
  ok(rImg.results == Seq(1 -> "q0", 2 -> "q1"),
     "the result map round-trips the container")
  ok(asm(Asm.disasm(rImg.words, rImg.symbols, rImg.unittest, rImg.meta,
       rImg.profiles, rImg.results)).only.results == Seq(1 -> "q0", 2 -> "q1"),
     "disasm re-emits the .result section, re-assembles identically")
  rejects(".result\nl1 q0\nl1 q1", "a duplicate result bit")
  rejects(".result\nl31 q0", "a result bit past l30")

  // The declared result map is a bijection between bits and qubits.
  locally {
    val m = qpx.Machine.read(SimUtil.bundle.resolve("system.toml").toString)
    def lowers(src : String) : Boolean =
      try { Asm.lower(Asm.unitBlock(0, src), m); true }
      catch { case _ : AsmError => false }
    ok(lowers("104 readback q0 l1 result\n1 readback q1 l2 result\n"),
       "distinct result declarations lower")
    ok(lowers("104 readback q0 l1 result\n8 readback q0 l1 result\n"),
       "the same qubit into the same bit twice is idempotent (a loop)")
    ok(!lowers("104 readback q0 l1 result\n8 readback q1 l1 result\n"),
       "rejects two qubits declared into one bit")
    ok(!lowers("104 readback q0 l1 result\n8 readback q0 l2 result\n"),
       "rejects one qubit declared into two bits")
    ok(!lowers("104 readback 7 0 l1 result\n"),
       "rejects result on a readback that names no qubit")

    // A .qgs delta the instruction's field cannot hold spills onto a nop; the assembler rejects it.
    def lowered(src : String) : String = Asm.lower(Asm.unitBlock(0, src), m)
    def hasLine(text : String, toks : String*) : Boolean =
      text.split("\n").exists(_.trim.split("\\s+").toSeq == toks)
    ok(lowered("200 pulse 0 1\n").contains("200  nop"),
       "an over-range delta spills onto a nop")
    ok(hasLine(lowered("200 pulse 0 1\n"), "0", "pulse", "0", "1"),
       "the instruction follows its wait with delta 0")
    ok(hasLine(lowered("127 pulse 0 1\n"), "127", "pulse", "0", "1"),
       "one that fits is left alone")
    ok(lowered("w: 200 pulse 0 1\n").contains("w: 200"),
       "the label stays with the wait, where a branch arrives")
    ok(lowered("200 pulse 0 1  # why\n").contains("# why"),
       "the comment travels to the instruction")
    ok(lowered("300000 nop\n").contains("300000 nop"),
       "nop's own field is wide, so it never spills")
    rejects("200 pulse 0 1", "an over-range delta straight to the assembler")
    ok(lowered("8 rznz l1 q0 180\n").matches("(?s).*rznz l1 \\d+ 256.*"),
       "rznz lowers the qubit and the angle to the turn's top nine bits")
  }

  // 6) Error paths, each with a located message.
  def rejects(src : String, what : String, msg : String = "") : Unit = {
    val got : Option[String] =
      try { asm(src); None } catch { case e : AsmError => Some(e.getMessage) }
    ok(got.exists(_.contains(msg)),
       s"rejects $what: '$src' with '$msg', got $got")
  }
  rejects("brnz z loop", "nz z (dead encoding)")
  rejects("128 halt", "delta past the 7-bit field")
  rejects("268435456 nop", "delta past nop's 28-bit field")
  rejects("frobnicate 1", "unknown mnemonic", "unknown mnemonic 'frobnicate'")
  rejects("100", "a lone number with no instruction",
          "delta with no instruction")
  rejects("br nowhere", "branch to an undefined label",
          "unknown label 'nowhere'")
  rejects("pulse 1", "pulse with a channel but no profile",
          "pulse takes 2 operand(s), got 1")
  rejects("pulsez g0 1 2", "global predicate on a pulse (local-only)")
  rejects("rzz g0 0 64", "global predicate on a frame advance (local-only)")
  rejects("rzz z 0 64", "z on rzz (the unconditional advance is rz)")
  rejects("rznz l1 0 512", "rzz phase past the 9-bit field")
  rejects("pulse 32 1", "channel past the 5-bit field")
  rejects("set z", "z as a setb destination")
  rejects("set l31", "l31 (only l0..l30 exist)")
  rejects("set g32", "g32 (only g0..g30 and gs exist)")
  rejects("shalt", "shalt (a .qgs form, lowered to the generated ending)",
          "shalt is a .qgs form")
  rejects("shaltz l1", "shaltz (a .qgs form)", "shaltz is a .qgs form")
  rejects("brz s1 -1", "the retired sN spelling", "expected a state bit")
  rejects("br 3", "an unsigned numeric branch target",
          "branch target '3' has no sign")
  rejects("publish g0", "publish (retired)", "publish is retired")
  rejects("selnz l1 2", "a predicated sel", "unknown mnemonic 'selnz'")
  rejects("undef 1", "undef takes no operands",
          "undef takes 0 operand(s), got 1")
  rejects(".end\n.unit 0 qpx-ee\nhalt", "a second .unit with the same id",
          "duplicate .unit 0")
  rejects(".unit", "a .unit with no id", ".unit takes a unit id and a machine")
  rejects(".end 1", "an .end with an operand", ".end takes no operands")
  rejects(".unittest\nLALA = 12", "an unknown .unittest key")
  rejects(".unittest\nPULSES = 1\nPULSES = 2", "a duplicate .unittest key")
  rejects(".unittest\nSTOP_PC = nowhere", "STOP_PC to an undefined label")
  rejects(".unittest\nFAULT = kaboom", "an unknown fault name")
  rejects(".meta\nSTOP_PC = 1", "a unittest key in .meta")
  rejects(".meta\nUNIT_ID = 65536", "UNIT_ID past the 16-bit field")
  rejects(".rodata", "an unknown directive", "unknown directive '.rodata'")

  // 6b) Placement: every source declares its units.
  def rejectsRaw(src : String, what : String, msg : String = "") : Unit = {
    val got : Option[String] =
      try { Asm.assemble(src); None } catch { case e : AsmError => Some(e.getMessage) }
    ok(got.exists(_.contains(msg)), s"rejects $what: '$src' with '$msg', got $got")
  }
  rejectsRaw("halt", "a source with no .unit block")
  rejectsRaw(".unit 0\nhalt\n.end", "a .unit without its machine")
  rejectsRaw(".unit 1 qpx-xx\nhalt\n.end", "a .unit for another machine",
             ".unit 1 is for machine 'qpx-xx', not 'qpx-ee'")
  rejectsRaw(".unit 0 qpx-ee\nhalt", "a .unit without .end")
  rejectsRaw(".unit 0 qpx-ee\nhalt\n" + Asm.unitBlock(1, "halt"),
             "a .unit inside an open block")
  rejectsRaw(".decoder 9 lookup\nmode = frame\n" + Asm.unitBlock(0, "halt"),
             "a .decoder without .end")
  rejectsRaw(".end\n" + Asm.unitBlock(0, "halt"), "an .end outside a block")
  rejectsRaw(".unittest\nPULSES = 1\n" + Asm.unitBlock(0, "halt"),
             "a section before the first .unit")
  // A sel naming no unit of the program warns: a participant may run no program.
  ok(Asm.assemble(Asm.unitBlock(0, "sel 1\nhalt") + Asm.unitBlock(2, "halt"))
       .container.units.size == 2,
     "sel naming no lane of the system assembles, with a warning")
  ok(asm("sel 7\nhalt").units.size == 1,
     "a lone unit may select a unit outside this program")
  val system = Asm.assemble(Asm.unitBlock(0, "halt") + Asm.unitBlock(3, "nop\nhalt"))
  ok(system.units.map(_.unit) == Seq(0, 3), "units keep their declared ids")
  ok(system.units.map(_.words.size) == Seq(1, 2), "each unit assembles its own code")

  println(s"AsmSim PASS: $checks checks")
}
