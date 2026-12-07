// SPDX-License-Identifier: GPL-2.0-only
// QPX Quantum Co-Processor: the engine, its program memory, and the register
// window the control CPU drives it through. The engine counts qpx_clk, the
// Wishbone window faces the CPU's clock.

package qpx

import spinal.core._
import spinal.lib._
import spinal.lib.bus.wishbone.{AddressGranularity, Wishbone, WishboneConfig, WishboneSlaveFactory}
import qpx.awg.AwgEvent

object Qpx {
  val MAGIC = 0x1a2b3c4d

  // Register map, byte offsets; the C header is generated from it.
  val R_MAGIC       = 0x00
  val R_CTRL        = 0x04   // write: one command per write, see CTRL_*; reads 0
  val R_SCRATCH     = 0x08
  val R_SNAPSHOT    = 0x0c   // write: request a snapshot; read bit 0: ready
  val R_TIMEBASE_LO = 0x10   // read: snapshot of the timebase
  val R_TIMEBASE_HI = 0x14
  val R_ENGINE_STAT = 0x18   // read: status, fault, selector, T=0
  val R_PULSE_COUNT = 0x1c   // read: snapshot of physical pulses since arm
  val R_T0_LO       = 0x20   // write: arm tick T0
  val R_T0_HI       = 0x24
  val R_UNIT_ID     = 0x28   // R/W: this unit's identity
  val R_STOP_PC     = 0x2c   // read: snapshot of the pc that stopped the engine
  val R_RUN_CYCLES  = 0x30   // read: snapshot of the cycles since T0, frozen by halt/fault
  val R_MAX_UNITS   = 0x34   // read: the mirror's compiled-in system ceiling
  val R_RESULT      = 0x38   // read: snapshot of the last committed result, bit 0 = l0
  val R_IRQ_STATUS  = 0x3c   // read: bit 0 run done, bit 1 watermark; write 1: clear
  val R_IRQ_ENABLE  = 0x40   // R/W: per-bit enable of the interrupt line
  val R_SHOT_COUNT  = 0x44   // R/W: shots this arm runs; <=1 means one
  val R_SHOTS_DONE  = 0x48   // read: snapshot of the shots committed
  val R_RESULT_FIFO = 0x4c   // read: pops one committed result
  val R_RESULT_LEVEL = 0x50  // read: results waiting in the queue

  // R_CTRL command bits; of several set in one write only the lowest acts.
  val CTRL_RESET    = 0
  val CTRL_HALT     = 1      // force HALTED (software stop, fault acknowledge)
  val CTRL_ARM      = 2      // from HALTED: take T0 and enter ARMED

  // R_SNAPSHOT read bit: the snapshot belongs to the last request.
  val SNAPSHOT_READY = 0

  // R_IRQ_STATUS and R_IRQ_ENABLE bits, one per source.
  val IRQ_DONE      = 0      // the engine left ARMED/RUN for HALTED/FAULTED
  val IRQ_WATERMARK = 1      // the result queue holds RESULT_MARK or more
  val IRQ_SOURCES   = 2

  // R/W participant set of the combined reads, bit u is unit u; unimplemented words read zero.
  val R_UNIT_MASK      = 0x1000
  val UNIT_MASK_SIZE   = Isa.unitMaskBits / 8

  // Program region: 32-bit instructions, word-addressed, written while disarmed.
  val PROG_BASE     = 0x8000

  // One entry per shot: watermark at RESULT_MARK, a commit at RESULT_FULL faults OVERFLOW.
  val RESULT_DEPTH = 64
  val RESULT_MARK  = RESULT_DEPTH / 2
  val RESULT_FULL  = RESULT_DEPTH - 4

  // R_ENGINE_STAT fields as (lsb, width).
  val STAT_STATUS   = (0, 2)
  val STAT_FAULT    = (2, 3)
  val STAT_SELECTOR = (5, Isa.unitWidth)
  val STAT_T0       = (21, 1)

  // R_ENGINE_STAT status field (DispatchStatus binary order).
  val ST_HALTED  = 0
  val ST_ARMED   = 1
  val ST_RUN     = 2
  val ST_FAULTED = 3

  // The register map and enums as data, for the C-header generator.
  val registers : Seq[(String, Int)] = Seq(
    "MAGIC"        -> R_MAGIC,
    "CTRL"         -> R_CTRL,
    "SCRATCH"      -> R_SCRATCH,
    "SNAPSHOT"     -> R_SNAPSHOT,
    "TIMEBASE_LO"  -> R_TIMEBASE_LO,
    "TIMEBASE_HI"  -> R_TIMEBASE_HI,
    "ENGINE_STAT"  -> R_ENGINE_STAT,
    "PULSE_COUNT"  -> R_PULSE_COUNT,
    "T0_LO"        -> R_T0_LO,
    "T0_HI"        -> R_T0_HI,
    "UNIT_ID"      -> R_UNIT_ID,
    "STOP_PC"      -> R_STOP_PC,
    "RUN_CYCLES"   -> R_RUN_CYCLES,
    "MAX_UNITS"    -> R_MAX_UNITS,
    "RESULT"       -> R_RESULT,
    "IRQ_STATUS"   -> R_IRQ_STATUS,
    "IRQ_ENABLE"   -> R_IRQ_ENABLE,
    "SHOT_COUNT"   -> R_SHOT_COUNT,
    "SHOTS_DONE"   -> R_SHOTS_DONE,
    "RESULT_FIFO"  -> R_RESULT_FIFO,
    "RESULT_LEVEL" -> R_RESULT_LEVEL,
    "UNIT_MASK"    -> R_UNIT_MASK,
    "PROG_BASE"    -> PROG_BASE)

  val ctrlBits : Seq[(String, Int)] = Seq(
    "RESET" -> CTRL_RESET,
    "HALT"  -> CTRL_HALT,
    "ARM"   -> CTRL_ARM)

  val irqBits : Seq[(String, Int)] = Seq(
    "DONE"      -> IRQ_DONE,
    "WATERMARK" -> IRQ_WATERMARK)

  val statFields : Seq[(String, (Int, Int))] = Seq(
    "STATUS"   -> STAT_STATUS,
    "FAULT"    -> STAT_FAULT,
    "SELECTOR" -> STAT_SELECTOR,
    "T0"       -> STAT_T0)

  val statuses : Seq[(String, Int)] =
    Seq("HALTED" -> ST_HALTED, "ARMED" -> ST_ARMED, "RUN" -> ST_RUN,
        "FAULTED" -> ST_FAULTED)

  // From the ISA's registry, so the header cannot drift from it.
  val faults : Seq[(String, Int)] =
    Isa.faultNames.map { case (n, v) => n.toUpperCase -> v }
}

class Qpx(val p : UnitConfig) extends Component {
  import Qpx._

  // LiteX instantiates this by name; two variants meet in one Verilog namespace.
  setDefinitionName(s"qpx_${p.name}")
  noIoPrefix()

  // Synchronous, active high. SpinalHDL defaults to ASYNC, so pin it.
  val cdConfig = ClockDomainConfig(resetKind = SYNC, resetActiveLevel = HIGH)

  // The RISC-V's clock domain, carrying both bus faces below.
  val sysCd = ClockDomain.external("sys", cdConfig)

  val qpxCd = ClockDomain.external("qpx", cdConfig)

  // Word-granular addressing: ADR counts 32-bit words inside the window.
  val busConfig = WishboneConfig(
    addressWidth       = p.addressWidth - 2,
    dataWidth          = 32,
    selWidth           = 4,
    addressGranularity = AddressGranularity.WORD
  )

  val engineParam = EngineParam(slots = p.slots, window = p.window,
                                progWords = p.progWords, nodes = p.nodes)

  val io = new Bundle {
    val wb  = slave(Wishbone(busConfig))
    // The state mirror, QPX domain: the own segment out, every unit's committed view in.
    val segOut    = out Bits(Isa.globalBits bits)
    val shadowsIn = in Vec(Bits(Isa.globalBits bits), p.nodes)
    val qpx_t0    = in Bool()
    // What the channels played, one port per channel: several can fire on one tick.
    val event     = Vec.fill(p.channels)(master(Flow(AwgEvent())))
    val eventTick = out UInt(64 bits)
    // Readout results, one port per ro_in channel, discriminated outside.
    val roResult  = engineParam.roIn.map { case (_, n) => in Bits(n bits) }
    val roValid   = engineParam.roIn.map { case (_, n) => in Bits(n bits) }
    // Channel occupation, driven by whoever plays the waveforms.
    val busy      = in Bits(engineParam.channels bits)
    // The interrupt line, sys domain: level = pending && enabled.
    val irq       = out Bool()
  }

  // Snapshot handshake: request and acknowledge cross as toggles, the values hold stable between.
  val snapshotReq      = Bool()
  val snapshotAck      = Bool()
  val timebaseSnapshot = UInt(64 bits)
  val pulseSnapshot    = UInt(32 bits)   // captured alongside the timebase
  val statusSnapshot   = Bits(32 bits)
  val stopPcSnapshot   = UInt(32 bits)
  val runCyclesSnapshot = UInt(32 bits)
  val resultSnapshot   = Bits(32 bits)
  val shotsSnapshot    = UInt(32 bits)

  // Arm crossing, sys -> qpx: only the toggle crosses, T0 is stable before it.
  val armToggle  = Bool()
  val haltToggle = Bool()
  val armT0      = UInt(64 bits)
  val armUnitId  = UInt(Isa.unitWidth bits)
  val doneToggle = Bool()
  val unitMaskX  = Bits(engineParam.nodes bits)
  val shotCountX = UInt(32 bits)
  // Commit crossing, qpx -> sys: only the toggle crosses, the word is stable until the next shot.
  val commitToggle = Bool()
  val commitWord   = Bits(Isa.localBits bits)
  val commitFullX  = Bool()

  val resetReq   = Bool()
  val resetLevel = Bool()
  val resetAck   = Bool()

  val por = new ClockingArea(qpxCd.copy(reset = null, config = cdConfig.copy(resetKind = BOOT))) {
    val count  = Reg(UInt(4 bits)) init(0)
    val active = !count.msb
    when(active) { count := count + 1 }
  }
  val qpxRootCd = qpxCd.copy(reset = qpxCd.readResetWire || por.active)

  val resetCtl = new ClockingArea(sysCd) {
    val level   = Reg(Bool()) init(True)
    val ackSync = BufferCC(resetAck, True)
    val busy    = level || ackSync
    resetReq := False
    when(resetReq)         { level := True }
    when(level && ackSync) { level := False }
    resetLevel := level
  }

  val qpxReset = new ClockingArea(qpxRootCd) {
    val sync = BufferCC(resetLevel, True)
    resetAck := sync
  }

  val sysEngineCd = sysCd.copy(reset = sysCd.readResetWire || resetCtl.busy)
  val qpxEngineCd = qpxRootCd.copy(reset = qpxRootCd.readResetWire || qpxReset.sync)

  val time = new ClockingArea(qpxRootCd) {
    // Every unit counts the same edges from the same T=0; t0Tick latches the assertion tick.
    val timebase = Reg(UInt(64 bits)) init(0)
    val t0Tick   = Reg(UInt(64 bits)) init(0)
    val t0Prev   = RegNext(io.qpx_t0) init(False)
    when(io.qpx_t0) {
      when(!t0Prev) { t0Tick := timebase }
      timebase := 0
    } otherwise {
      timebase := timebase + 1
    }
    io.eventTick := timebase
  }

  // Everything that counts qpx_clk.
  val qpx = new ClockingArea(qpxEngineCd) {
    import time.{timebase, t0Tick}

    // The program BRAM: read port here, write port on the sys side.
    val progMem = Mem(Bits(32 bits), engineParam.progWords)

    val engine = new Engine(engineParam)
    engine.io.timebase := timebase
    io.segOut := engine.io.segOut
    engine.io.shadowsIn := io.shadowsIn
    // Quasi-static config, crossing as stable combinational reads; dispatch reads them live.
    armUnitId.addTag(crossClockDomain)
    engine.io.unitId := armUnitId
    unitMaskX.addTag(crossClockDomain)
    engine.io.unitMask := unitMaskX
    shotCountX.addTag(crossClockDomain)
    engine.io.shotCount := shotCountX
    for (c <- 0 until p.channels)
      io.event(c) << engine.io.event(c)
    for (i <- engineParam.roIn.indices) {
      engine.io.roResult(i) := io.roResult(i)
      engine.io.roValid(i)  := io.roValid(i)
    }
    engine.io.busy := io.busy
    // clockCrossing marks the intentional cross-domain BRAM read.
    engine.io.ir := progMem.readSync(
      engine.io.fetchPc, enable = engine.io.fetchEn, clockCrossing = true)

    // The toggle crosses on two flops; an edge on it is a one-cycle start.
    val armSync = BufferCC(armToggle, False)
    val armPrev = Reg(Bool()) init(False)
    armPrev := armSync
    val armPulse = armSync =/= armPrev
    armT0.addTag(crossClockDomain)
    engine.io.start := armPulse
    engine.io.t0    := armT0

    val haltSync = BufferCC(haltToggle, False)
    val haltPrev = Reg(Bool()) init(False)
    haltPrev := haltSync
    engine.io.halt := haltSync =/= haltPrev

    // Physical pulses since the last arm; rz fires too but plays nothing and is not counted.
    val pulseCount = Reg(UInt(32 bits)) init(0)
    val pulseInc   = engine.io.fire.map(f =>
      (f.valid && f.payload.subOp === Isa.subPulse).asUInt).reduce(_ +^ _)
    pulseCount := pulseCount + pulseInc
    when(armPulse) { pulseCount := 0 }

    // The last committed result, 0 until a shot commits; also the commit crossing's payload.
    val lastCommit = Reg(Bits(Isa.localBits bits)) init(0)
    val commitTog  = Reg(Bool()) init(False)
    when(engine.io.commit.valid) {
      lastCommit := engine.io.commit.payload
      commitTog  := !commitTog
    }
    when(armPulse) { lastCommit := 0 }
    lastCommit.addTag(crossClockDomain)
    commitWord         := lastCommit
    commitToggle       := commitTog
    engine.io.commitFull := BufferCC(commitFullX, False)

    // Run done: the engine left ARMED/RUN for HALTED/FAULTED; crosses as a toggle.
    val stopped  = engine.io.status === DispatchStatus.HALTED ||
                   engine.io.status === DispatchStatus.FAULTED
    val doneReg  = Reg(Bool()) init(False)
    when(RegNext(!stopped, False) && stopped) { doneReg := !doneReg }
    doneToggle := doneReg

    // Snapshot: everything is captured on one request, so software reads one instant.
    val reqSync    = BufferCC(snapshotReq, False)
    val ack        = Reg(Bool())        init(False)
    val heldTime   = Reg(UInt(64 bits)) init(0)
    val heldPulse  = Reg(UInt(32 bits)) init(0)
    val heldStatus = Reg(Bits(32 bits)) init(0)
    val heldStopPc = Reg(UInt(32 bits)) init(0)
    val heldRun    = Reg(UInt(32 bits)) init(0)
    val heldResult = Reg(Bits(32 bits)) init(0)
    val heldShots  = Reg(UInt(32 bits)) init(0)

    val stat = Bits(32 bits)
    stat := 0
    stat(STAT_STATUS._1, STAT_STATUS._2 bits)     := engine.io.status.asBits
    stat(STAT_FAULT._1, STAT_FAULT._2 bits)       := engine.io.faultCode.asBits
    stat(STAT_SELECTOR._1, STAT_SELECTOR._2 bits) := engine.io.selector.asBits
    stat(STAT_T0._1, STAT_T0._2 bits)             := io.qpx_t0.asBits

    when(reqSync =/= ack) {
      ack        := reqSync
      heldTime   := Mux(io.qpx_t0, t0Tick, timebase)
      heldPulse  := pulseCount
      heldStatus := stat
      heldStopPc := engine.io.stopPc.resized
      heldRun    := engine.io.runCycles
      heldResult := lastCommit.resized
      heldShots  := engine.io.shotsDone
    }

    // Read combinationally from the sys domain; they change only while software awaits the ack.
    heldTime.addTag(crossClockDomain)
    heldPulse.addTag(crossClockDomain)
    heldStatus.addTag(crossClockDomain)
    heldStopPc.addTag(crossClockDomain)
    heldRun.addTag(crossClockDomain)
    heldResult.addTag(crossClockDomain)
    heldShots.addTag(crossClockDomain)

    snapshotAck      := ack
    timebaseSnapshot := heldTime
    pulseSnapshot    := heldPulse
    statusSnapshot   := heldStatus
    stopPcSnapshot   := heldStopPc
    runCyclesSnapshot := heldRun
    resultSnapshot   := heldResult
    shotsSnapshot    := heldShots
  }

  // Everything that counts the CPU's clock.
  val sys = new ClockingArea(sysEngineCd) {
    // Observable state, shared with the MMIO window.
    val scratch = Reg(Bits(32 bits)) init(0)

    val req     = Reg(Bool()) init(False)
    val ackSync = BufferCC(snapshotAck, False)
    snapshotReq := req

    // Set once the snapshot belongs to the most recent request.
    val snapshotValid = ackSync === req

    // Engine arm controls: T0 is written first, then CTRL_ARM toggles.
    val t0      = Reg(UInt(64 bits)) init(0)
    val unitId  = Reg(UInt(Isa.unitWidth bits)) init(0)
    val armReq  = Reg(Bool())        init(False)
    val haltReq = Reg(Bool())        init(False)
    armToggle  := armReq
    haltToggle := haltReq
    armT0      := t0
    armUnitId  := unitId

    val factory = WishboneSlaveFactory(io.wb)

    factory.read(U(MAGIC, 32 bits),         R_MAGIC)
    factory.read(scratch,                   R_SCRATCH)
    factory.read(snapshotValid,             R_SNAPSHOT, SNAPSHOT_READY)
    factory.read(timebaseSnapshot(31 downto 0),  R_TIMEBASE_LO)
    factory.read(timebaseSnapshot(63 downto 32), R_TIMEBASE_HI)
    factory.read(statusSnapshot,            R_ENGINE_STAT)
    factory.read(pulseSnapshot,             R_PULSE_COUNT)
    factory.read(stopPcSnapshot,            R_STOP_PC)
    factory.read(runCyclesSnapshot,         R_RUN_CYCLES)
    factory.read(U(p.nodes, 32 bits),    R_MAX_UNITS)
    factory.read(resultSnapshot,            R_RESULT)

    // SlaveFactory writes whole words, so the byte enables are applied by hand.
    factory.onWrite(R_SCRATCH) {
      for (i <- 0 until 4) {
        when(io.wb.SEL(i)) {
          scratch(i * 8, 8 bits) := io.wb.DAT_MOSI(i * 8, 8 bits)
        }
      }
    }

    factory.onWrite(R_T0_LO) { t0(31 downto 0)  := io.wb.DAT_MOSI.asUInt }
    factory.onWrite(R_T0_HI) { t0(63 downto 32) := io.wb.DAT_MOSI.asUInt }
    factory.onWrite(R_CTRL) {
      when(io.wb.DAT_MOSI(CTRL_RESET)) {
        resetReq := True
      } elsewhen(io.wb.DAT_MOSI(CTRL_HALT)) {
        haltReq := !haltReq
      } elsewhen(io.wb.DAT_MOSI(CTRL_ARM)) {
        armReq := !armReq
        results.io.flush := True
      }
    }
    factory.read(unitId.resize(32), R_UNIT_ID)
    factory.onWrite(R_UNIT_ID) {
      unitId := io.wb.DAT_MOSI(Isa.unitWidth - 1 downto 0).asUInt
    }

    // Shots this arm runs; the engine reads it live, so changing it mid-run is undefined.
    val shotCount = Reg(UInt(32 bits)) init(1)
    factory.readAndWrite(shotCount, R_SHOT_COUNT)
    shotCountX := shotCount
    factory.read(shotsSnapshot, R_SHOTS_DONE)

    // The result queue sits in the sys domain so arming can flush it; commits arrive as a toggle.
    val results   = StreamFifo(Bits(32 bits), RESULT_DEPTH)
    val cmtSync   = BufferCC(commitToggle, False)
    val cmtPrev   = RegNext(cmtSync) init(False)
    results.io.push.valid   := cmtSync =/= cmtPrev
    results.io.push.payload := commitWord.resize(32 bits)
    results.io.pop.ready    := False
    results.io.flush        := False
    commitFullX := RegNext(results.io.occupancy >= RESULT_FULL) init(False)

    factory.read(results.io.pop.payload, R_RESULT_FIFO)
    factory.onRead(R_RESULT_FIFO) {
      when(results.io.pop.valid) { results.io.pop.ready := True }
    }
    factory.read(results.io.occupancy.resize(32 bits), R_RESULT_LEVEL)

    // The instance's share of the participant mask; the sel any/all ids can name no unit.
    require(p.nodes <= Isa.selAny,
      s"nodes ${p.nodes}: ids ${Isa.selAny} and ${Isa.selAll} " +
      "are sel any/all")
    val maskWords = (p.nodes + 31) / 32
    require(R_UNIT_MASK + 4 * maskWords <= PROG_BASE,
      s"nodes ${p.nodes}: the unit mask runs into the program store")
    require(PROG_BASE + 4 * p.progWords <= p.mmioSize,
      s"prog_words ${p.progWords} does not fit mmio_size ${p.mmioSize}")
    val unitMask = Reg(Bits(32 * maskWords bits)) init(0)
    for (w <- 0 until maskWords)
      factory.readAndWrite(unitMask(32 * w, 32 bits), R_UNIT_MASK + 4 * w)
    unitMaskX := unitMask(0, unitMaskX.getWidth bits)

    // A write at PROG_BASE + i*4 loads instruction i through the BRAM's sys-side port.
    factory.writeMemWordAligned(qpx.progMem, PROG_BASE)

    // Any write asks for a fresh snapshot (timebase, pulse count, status).
    factory.onWrite(R_SNAPSHOT) {
      req := !req
    }

    // Bit 0: run done, bit 1: result queue at its watermark; pending until software writes 1.
    val doneSync   = BufferCC(doneToggle, False)
    val donePrev   = RegNext(doneSync) init(False)
    val irqPending = Reg(Bits(IRQ_SOURCES bits)) init(0)
    val irqEnable  = Reg(Bits(IRQ_SOURCES bits)) init(0)
    val irqClear   = Bits(IRQ_SOURCES bits)
    val irqSet     = Bits(IRQ_SOURCES bits)
    irqClear := 0
    factory.read(irqPending.resize(32), R_IRQ_STATUS)
    factory.onWrite(R_IRQ_STATUS) { irqClear := io.wb.DAT_MOSI(IRQ_SOURCES - 1 downto 0) }
    factory.read(irqEnable.resize(32), R_IRQ_ENABLE)
    factory.onWrite(R_IRQ_ENABLE) { irqEnable := io.wb.DAT_MOSI(IRQ_SOURCES - 1 downto 0) }
    irqSet(IRQ_DONE)      := doneSync =/= donePrev
    irqSet(IRQ_WATERMARK) := results.io.occupancy >= RESULT_MARK
    // An event in the cycle of the clear survives it.
    irqPending := (irqPending & ~irqClear) | irqSet
    io.irq := (irqPending & irqEnable).orR
  }
}
