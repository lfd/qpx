# QPX-EE MMIO Register Map

The register window of the execution engine, as the control processor of a
unit addresses it at `QPX_BASE` (`0xf2000000`, a Wishbone slave on the SoC
bus). All registers are 32-bit words at the byte offsets below.

The `Qpx` object in `srcs/qpx-ee/scala/src/main/scala/qpx/Qpx.scala` defines the
offsets. `qpx-ee gen cheaders` emits `qpx_ee_regs.h` from that object, and qpxd
includes the header. This document is a hand-written copy of that
definition.

The window is 64 KiB (`mmio_size` in the unit config). The address width
is fixed in the netlist, which `qpx-ee gen verilog --system` generates from
the same file, one netlist per variant of unit. The register map is the
same for every variant. The window is the complete control-plane interface
of the engine, in one map ([ARCHITECTURE.md](ARCHITECTURE.md)).

## Terms

The engine is a four-state machine:

| Status  | Code | Meaning                                                               |
|---------|------|-----------------------------------------------------------------------|
| HALTED  | 0    | reset default; no fetch; the state in which a program is loaded       |
| ARMED   | 1    | armed with a start tick, before the first instruction is consumed     |
| RUN     | 2    | dispatching                                                           |
| FAULTED | 3    | stopped by a fault; fault code and stop pc are held until a HALT      |

The remaining terms of the register table:

- The timebase is the 64-bit tick counter of the engine, in the qpx clock
  domain that all units share.
- The T=0 line is the input `qpx_t0`, common to all units. While it is
  asserted the timebase is held at 0.
- T0 is the absolute timebase tick at which an armed engine starts its
  schedule.
- The state register (sreg) consists of the constant `z`, 31 local bits
  `l0-l30` and 32 global bits per segment, `g0-g30` and `gs`
  ([ISA.md](ISA.md)).
- A segment is the 32 global bits of one node. State mirroring gives every
  unit a local view of every segment ([SYNC.md](SYNC.md)). The selector,
  set by `sel`, names the segment that the global bits of an instruction
  denote.
- A shot is one execution of the program body. The `shot` instruction
  commits the local bits as the result of the shot ([ISA.md](ISA.md)).
- A snapshot is a coherent copy of the engine's counters and status, taken
  on request (see the snapshot protocol below).

## Registers

| Offset | Name          | Acc   | Meaning                                                                    |
|--------|---------------|-------|----------------------------------------------------------------------------|
| 0x00   | MAGIC         | R     | constant 0x1a2b3c4d (probe)                                                |
| 0x04   | CTRL          | W     | commands, one per write (see below); reads 0                               |
| 0x08   | SCRATCH       | R/W   | byte-maskable scratch (bring-up)                                           |
| 0x0c   | SNAPSHOT      | R/W   | W: request a snapshot; R bit 0: ready                                      |
| 0x10   | TIMEBASE_LO   | R     | snapshot of the timebase, low word                                         |
| 0x14   | TIMEBASE_HI   | R     | snapshot of the timebase, high word                                        |
| 0x18   | ENGINE_STAT   | R     | snapshot: status [1:0], fault [4:2], selector [20:5], T=0 line [21]        |
| 0x1c   | PULSE_COUNT   | R     | snapshot: physical pulses since the last ARM command                       |
| 0x20   | T0_LO         | W     | start tick T0, low word                                                    |
| 0x24   | T0_HI         | W     | start tick T0, high word                                                   |
| 0x28   | UNIT_ID       | R/W   | identity of the unit, 16 bits; copied into the selector at arm             |
| 0x2c   | STOP_PC       | R     | snapshot: pc that stopped the engine                                       |
| 0x30   | RUN_CYCLES    | R     | snapshot: cycles since T0 while live, frozen at halt and fault             |
| 0x34   | MAX_UNITS     | R     | number of segments of the state mirror, fixed in the netlist               |
| 0x38   | RESULT        | R     | snapshot: the last result word committed by `shot`, bit 0 = `l0`           |
| 0x3c   | IRQ_STATUS    | R/W1C | bit 0 run done, bit 1 result watermark; write 1 to clear                   |
| 0x40   | IRQ_ENABLE    | R/W   | per-bit; the line is raised while any enabled bit pends                    |
| 0x44   | SHOT_COUNT    | R/W   | shots of the run; 0 and 1 both mean one shot; reset value 1                |
| 0x48   | SHOTS_DONE    | R     | snapshot: shots committed since the arm                                    |
| 0x4c   | RESULT_FIFO   | R     | reading pops one committed result                                          |
| 0x50   | RESULT_LEVEL  | R     | results waiting in the queue                                               |
| 0x1000 | UNIT_MASK     | R/W   | bit b of word w: unit 32w+b takes part in the combined reads               |
| 0x8000 | (program)     | W     | program region: 32-bit instructions, word-addressed                        |

Instruction `i` is written at `PROG_BASE + i*4`. The program store holds
`prog_words` instructions (1024 in the shipped configurations); the window
addresses up to 8K.

## Commands

`CTRL` takes the commands of software, one bit each:

| bit | command | effect                                                              |
|-----|---------|---------------------------------------------------------------------|
| 0   | RESET   | return the engine to its power-on state                             |
| 1   | HALT    | force HALTED (software stop, fault acknowledge)                     |
| 2   | ARM     | from HALTED: take T0 and enter ARMED; flushes the result queue      |

A write executes one command. Of several command bits set in one write,
only the lowest acts. Bits without a command are ignored, and a write
without a command bit has no effect. The register reads 0.

RESET resets the engine in both clock domains: every register of the
window takes its reset value, the engine is HALTED and the result queue is
empty. The program store, the timebase and the tick latched at T=0 are
kept; the timebase is the system's and restarts only with the T=0 line. A
reset of the sys domain resets the engine in the same way. An access to
the window during a reset is acknowledged after its end, so software
issues RESET and continues without waiting.

The engine holds the qpx domain in reset for its first 8 cycles after
configuration, from the initial values of the bitstream. `qpx_reset`
resets the qpx domain in addition, including the timebase.

## Unit mask

`UNIT_MASK` occupies its own pages: the region is 0x2000 bytes, 65536
bits, one per unit id that the ISA's `sel` can encode, so the format is
independent of the system size. An instance implements
`ceil(MAX_UNITS/32)` words of it. The remaining words read zero and ignore
writes, which under `sel all`/`sel any` is the neutral value of a
non-participant ([SYNC.md](SYNC.md)). Bits 65534 and 65535 name no unit,
since those ids are `sel any`/`sel all`.

`MAX_UNITS` is a constant of the netlist: the highest node number that
`[nodes]` declares in the system configuration, plus one
([../CONFIG.md](../CONFIG.md)). qpxd reads it to clear the implemented
words of `UNIT_MASK`. No register holds the publish latency D_pub
([SYNC.md](SYNC.md)).

## Engine status

| `ENGINE_STAT` | field    | values                                                                      |
|---------------|----------|-----------------------------------------------------------------------------|
| [1:0]         | status   | 0 HALTED, 1 ARMED, 2 RUN, 3 FAULTED                                         |
| [4:2]         | fault    | 0 NONE, 1 UNDERRUN, 2 BADOPCODE, 3 WRDENIED, 4 NOTREADY, 5 OVERFLOW, 6 BUSY |
| [20:5]        | selector | the engine's current selector, as set by `sel` ([ISA.md](ISA.md))           |
| [21]          | T=0      | the T=0 line in the qpx domain (1 = held at 0)                              |

The fault code and `STOP_PC` describe a fault. The tick of a fault is not
readable.

`STOP_PC` holds the program counter of the instruction that stopped the
engine: a taken `halt`, a HALT command while the engine is ARMED or in
RUN, or the faulting instruction. For BUSY it is the position of fetch at
the fault, not the instruction whose pulse fired. The register retains its
value until the next stop, and arming does not reset it. A HALT in FAULTED
clears the fault code and leaves `STOP_PC` unchanged.

`RUN_CYCLES` counts qpx-clock cycles from T0 while the engine is live
(ARMED past T0, or RUN) and freezes at any stop. After a run without a
fault it reads the program's total scheduled length: the final schedule
point minus T0, i.e. the sum of the deltas. Arming clears it.

`TIMEBASE_LO/HI` reads the tick of the snapshot. While the T=0 line is
held (bit 21 of `ENGINE_STAT`), the counter is held at 0 and the snapshot
reports the tick at which the line was asserted. That latched value is the
system's drift check: every unit latches the same edge of the same wire,
so all units must report the same number.

## Snapshot protocol

The counters of the qpx domain are too wide to be sampled safely from the
clock domain of the control processor, so software takes a coherent
snapshot instead of reading them directly:

1. write any value to `SNAPSHOT`,
2. poll `SNAPSHOT` until bit 0 reads 1,
3. read `TIMEBASE_LO/HI`, `ENGINE_STAT`, `PULSE_COUNT`, `STOP_PC`,
   `RUN_CYCLES`, `RESULT` and `SHOTS_DONE` as one consistent set.

The request and its acknowledgement cross the clock boundary as toggles.
The captured values change only while software waits for the
acknowledgement.

## Shots and results

`RESULT` is the program's classical output, the last word committed by
`shot`: the local state bits without `z`, so bit 0 is `l0`. By convention
([ASM.md](ASM.md)) a circuit ends by reading back each measured qubit into a
distinct `lN`. The `.result` map in the `.qab` names the bits, so the host
reassembles the qubit values from the word. A program that does not
execute `shot` has no result, and `RESULT` reads 0.

`SHOT_COUNT` is a run parameter like T0, so one assembled program runs any
number of shots. The engine compares it with the number of committed shots
at every `shot`, so the value must be stable while the engine is live.
`SHOTS_DONE` counts the commits since the arm and distinguishes a
completed batch from one that stopped early. In a system every
participating unit is armed with the same count ([SYNC.md](SYNC.md)).

The results are queued in `RESULT_FIFO`, which is 64 entries deep.
`RESULT_LEVEL` reads the number of queued results, and each read of
`RESULT_FIFO` removes one. The value read from an empty queue is
undefined. An ARM command flushes the queue. A batch longer than the
queue must be drained while it runs. A commit while 60 or more results are
queued, four below the depth, does not discard a shot: it raises the
OVERFLOW fault, and the run stops.

## Interrupts

`IRQ_STATUS`/`IRQ_ENABLE` carry two sources, and the line is raised while
an enabled source is pending. A write of 1 to a bit of `IRQ_STATUS`
clears that source.

| bit | source           | latches                                                   |
|-----|------------------|-----------------------------------------------------------|
| 0   | run done         | when the engine leaves ARMED or RUN for HALTED or FAULTED |
| 1   | result watermark | while the queue holds 32 or more results                  |

On either source qpxd drains the queue into a ring buffer and streams it
to the host. On run done (a taken `halt`, a fault, a software stop) qpxd
additionally takes a snapshot and pushes it to the host
([../QCP.md](../QCP.md)). The watermark requests a drain during the run:
it raises one interrupt per 32 shots instead of one per shot.

The line is connected to a PLIC input chosen by the SoC integration: the
`interrupts` property of the device-tree node names it, taken from the
LiteX constant `qpx_irq`.

## Load and arm protocol

Software issues two commands through `CTRL`: ARM (HALTED -> ARMED) and
HALT (any state -> HALTED). HALT also acknowledges a fault. The engine
advances ARMED -> RUN on the first instruction it consumes, then reaches
HALTED on a taken `halt` or FAULTED on a fault. Software does not write
RUN.

At boot qpxd issues RESET, compares `MAGIC`, writes `UNIT_ID` and enables
both interrupt sources. The identity is not part of the netlist: qpxd
reads it from the identity block that `qpx-descriptors` writes for each
unit.

A run proceeds as follows. The host commands are those of
[../QCP.md](../QCP.md), the register accesses those of qpxd
(`srcs/qpx-zephyr/app/src/qpx.c`):

1. The host asserts the T=0 line of the system (`hold`). Every timebase
   reads 0.
2. `stop`: qpxd issues HALT. The engine is HALTED and a prior fault is
   cleared.
3. `load`: qpxd takes a snapshot and refuses the load unless the engine is
   HALTED. It issues HALT, writes instruction `i` to `PROG_BASE + i*4`
   for at most `prog_words` instructions, clears the implemented words of
   `UNIT_MASK` and writes the mask that the unit image carries.
4. `arm <lead> <shots>`: qpxd takes a snapshot and refuses the arm unless
   the engine is HALTED and the T=0 line is held. It clears and enables
   both interrupt sources, writes `SHOT_COUNT`, writes `lead` to `T0_LO`
   and 0 to `T0_HI`, and issues ARM.
5. The host releases the T=0 line (`go`). All timebases count from 0 on
   the same edge, and every engine starts its schedule at tick `lead`.

T0 is therefore a lead tick relative to the release and the same number on
every unit. The lead covers the time that dispatch requires to fill the
delay lines ([ISA.md](ISA.md)). No register access checks the lead: an
instruction whose schedule point has passed when dispatch reaches it
raises the UNDERRUN fault (`ENGINE_STAT` fault 1).

An ARM command in HALTED has these effects:

- T0 is copied into the target accumulator and `UNIT_ID` into the
  selector,
- the fetch pointer and the fault code are reset,
- the state register is cleared: the local bits and the unit's own global
  segment,
- `RUN_CYCLES` and `SHOTS_DONE` are cleared,
- the phase frame of every channel is reset, as it is at every `shot`.

Every ARM command, in any state, clears `PULSE_COUNT` and the `RESULT`
word and flushes the result queue. Outside HALTED it has no further
effect, so a FAULTED engine must first be halted. `STOP_PC` keeps its
value across an arm.

`UNIT_ID`, `UNIT_MASK`, T0 and `SHOT_COUNT` cross into the qpx domain as
static values and are read there while the engine is live: the ownership
check of a global write compares the selector with `UNIT_ID`, the combined
reads use `UNIT_MASK`, `RUN_CYCLES` counts from T0, and `shot` reads
`SHOT_COUNT`. Software writes them in HALTED only.

The program store is a dual-clock RAM, written through this window (sys
domain) and read by fetch (qpx domain). qpxd loads in HALTED only, and
fetch is idle in HALTED, so the two ports are not active at the same time
([ARCHITECTURE.md](ARCHITECTURE.md)). The engine has one program store.
Erased program words read as the all-zeros `undef`, so an unloaded engine
faults (`ENGINE_STAT` fault 2) and does not report a regular stop.
