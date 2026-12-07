# QPX-EE, the reference engine

QPX-EE is the reference execution engine of the platform
([doc/ARCHITECTURE.md](../ARCHITECTURE.md)): a deterministic, statically
scheduled engine in the tradition of time-triggered systems. The units are
not independent controllers that coordinate at runtime but lanes of one
logically shared machine. The programs of all units are written against one
schedule, each engine executes its program at the ticks that the program
states, and no runtime mechanism aligns units.

The instruction encoding is [ISA.md](ISA.md), its textual form
[ASM.md](ASM.md), the register window [MMIO.md](MMIO.md), the state register
and the cross-unit rules [SYNC.md](SYNC.md), the FTQC mechanisms
[FTQC.md](FTQC.md).

---

## 1. Timing model

A tick is one period of the QPX clock, and the timebase is the 64-bit tick
counter that all engines share ([doc/ARCHITECTURE.md](../ARCHITECTURE.md)).
A program is a list of instructions sorted by time. Each instruction carries
a delta Δ, the number of ticks between its schedule point and that of its
predecessor. The engine keeps one 64-bit target accumulator for the whole
program, not one per channel:

```
target += Δ
```

Arming writes the absolute start tick T0 into the accumulator, so the
schedule point of instruction *i* is `T0 + Δ(1) + … + Δ(i)`, fixed by the
program and T0. Programs are position-independent in time, and a loop
accumulates deltas across its backward branch. Δ has 7 bits, and a `nop`
carries a gap of up to 2²⁸ − 1 ticks ([ISA.md](ISA.md)). Instruction
durations exist in the calibration and in the schedule of the program, never
in dispatch.

A pulse names a channel and a 9-bit profile index. The profile holds the
physical parameters of the pulse and is part of the container
([QAB.md](QAB.md)), so a recalibration rewrites profiles and leaves the
program text unchanged. A gate is a bundle of pulses with Δ=0 between them,
one per channel it involves. The bundle is a concept of the program and not
of the engine.

## 2. Dispatch: delay lines per channel

The engine has *C* channels and one delay line per channel. Dispatch reads
the program in order and treats an instruction according to its class
([ISA.md](ISA.md)):

- Posted opcodes (`pulse`, `rz`, `rzc`) enter the delay line of their
  channel ahead of their schedule point, and dispatch continues.
- Synchronous opcodes (`br`, `halt`, `setb`, `readback`, `shot`) are held
  in dispatch until the timebase reaches their schedule point.
- `sel` and `nop` are consumed in program order as they arrive.

A delay line is a shift register of length *L*, the key `window` of the
system configuration ([../CONFIG.md](../CONFIG.md)). A posted instruction is
inserted at depth `target − now`, every event shifts one position per tick,
and an event that reaches depth 0 fires. A position stores 19 bits, the
3-bit sub-opcode and the 16-bit payload of the instruction. Neither Δ nor
the target is stored: after insertion, time is positional.

Dispatch stalls a posted instruction until `target − now ≤ L`, which is
safe because targets are monotone. The predicate of a posted instruction is
evaluated at the fire tick, against local bits only, and an event whose
predicate does not hold is discarded. Events on different channels overlap
freely. Two events on one channel and one fire tick are an error of the
program.

## 3. Engine interface

The engine has two clock domains, the QPX domain of dispatch and the sys
domain of the control processor. Its interface consists of:

- `qpx_clk`, the QPX clock, and `qpx_reset`, an external reset of the QPX
  domain. The engine generates its power-on reset itself
  ([MMIO.md](MMIO.md)).
- `qpx_t0`, the T=0 line. While it is held the timebase reads 0, and the
  edge that asserts it latches the tick the timebase had reached.
- The state mirror: the own segment of 32 global bits as an output and the
  local view, one segment per node, as an input. The link outside the
  engine applies D_pub ([doc/ARCHITECTURE.md](../ARCHITECTURE.md)). The
  state register and its names are described in [SYNC.md](SYNC.md).
- A Wishbone slave and an interrupt line in the sys domain, the window of
  the control processor ([MMIO.md](MMIO.md)).
- The channels: one backend per channel behind the AWG backend interface
  ([../AWG.md](../AWG.md), `srcs/qpx-platform/scala`). The engine translates a
  fired event into the form of that interface, a play of a profile index
  or an advance of the phase frame, and raises the busy fault when a pulse
  fires on a channel whose `busy` line is raised ([ISA.md](ISA.md)).
- Per channel an event port toward the simulator, a `busy` input, and per
  capture channel the result and valid bits of its tones.

The engine holds no profile data. It forwards the 9-bit profile index on
the event port, and in simulation `qpxsim` resolves the index in the
profile tables of the container.

## 4. Slot map and qubit map

The slot map is the channel complement of a variant of unit: an ordered
list of slots, each with a component type, fixed at generation time. One
slot is one engine channel and one delay line. A system declares one or
more variants, each node names its variant, and `qpx-ee gen verilog` writes
one netlist per variant ([../CONFIG.md](../CONFIG.md)):

```toml
[unit.variant.2q2c.slots]
0 = { type = "sim_xy",     note = "q drive" }
1 = { type = "sim_xy",     note = "q drive" }
2 = { type = "sim_flux",   note = "coupler/flux" }
3 = { type = "sim_flux",   note = "coupler/flux" }
4 = { type = "sim_flux",   note = "coupler/flux" }
5 = { type = "sim_flux",   note = "coupler/flux" }
6 = { type = "sim_ro_out", tones = 2, note = "feedline" }
7 = { type = "sim_ro_in",  tones = 2, note = "capture" }
```

The slot types and their components are described in
[../AWG.md](../AWG.md). A `sim_ro_out` or `sim_ro_in` slot with *k* tones is
one channel, and a pulse on it carries a tone mask as its profile index
([ASM.md](ASM.md)).

The qubit map is `layout.toml` of the configuration bundle. It binds the
roles of a qubit (`xy`, `z`, `ro_o`, `ro_i`) to channels and each coupled
pair to the channel of its coupler:

```toml
[qubits]
q0 = { unit = 0, xy = "u0.ch0", z = "u0.ch4", ro_o = "u0.ch6/0", ro_i = "u0.ch7/0" }

[coupling]
"q0,q1" = "u0.ch2"
```

The qubit map is not present in the engine. `qpx-ee asm lower` resolves the
symbolic operands of a gate schedule through it and rejects a role that the
qubit lacks and a channel of another unit ([ASM.md](ASM.md)). A `.qas`
source names channels by number and is not checked against the slot map.

The engine is type-agnostic with two exceptions that are fixed at
generation time: `rz` and `rzc` are accepted on `sim_xy` channels only, and
`readback` on a `sim_ro_in` channel and a tone below its count. A violation
raises the bad-opcode fault ([ISA.md](ISA.md)).

## 5. Programs and loading

`qpx-ee asm` lowers a gate schedule and assembles a program into a container
([ASM.md](ASM.md), [QAB.md](QAB.md)). `qpxd` on the control processor of a
unit receives the image of that unit ([../QCP.md](../QCP.md)) and writes its
instructions and its `UNIT_MASK` through the window. The program store
holds `prog_words` instructions, 1024 in the shipped configurations, and a
program is fully resident before it is armed. The engine contains no bus
master, and the control processor is not on the real-time path. The load
and arm protocol is described in [MMIO.md](MMIO.md).

## 6. Clock domains and the fetch path

The program memory is the clock-domain crossing of the loading path: the
Wishbone logic writes it in the sys domain, and fetch reads it in the QPX
domain. Writes and reads are disjoint in time because the driver loads only
a HALTED engine and fetch reads only an armed one. The interlock is
implemented in the driver, and the memory itself accepts a write in any
state.

Every other crossing is a toggle through a two-flop synchroniser, with the
accompanying value held stable while the toggle crosses:

| direction  | toggle                   | value held stable                    |
|------------|--------------------------|--------------------------------------|
| sys to QPX | arm                      | T0, unit id, `UNIT_MASK`, shot count |
| sys to QPX | halt                     | none                                 |
| sys to QPX | snapshot request         | none                                 |
| QPX to sys | snapshot acknowledgement | the snapshot registers               |
| QPX to sys | run done                 | none                                 |
| QPX to sys | shot commit              | the committed result word            |

The fill level of the result queue crosses from sys to QPX as a
synchronised level.

```
fetch pointer → program memory, synchronous read → instruction register → dispatch
```

The output register of the memory is the instruction register. Fetch keeps
at most one request in flight and issues the next one in the tick in which
dispatch consumes an instruction, so it sustains one instruction per tick.
A stalled or held instruction remains in the register. A taken `br` or
`shot` and every stop discard the register and restart fetch at the new
pointer. Fire times are unaffected by fetch timing, because they derive
from targets. The time between a synchronous opcode and the arrival of its
successors is the lead-in that the following instructions carry in their Δ
([ISA.md](ISA.md)).

## 7. Contracts

A contract is an obligation of the program, paired with the runtime check
of the engine where one exists. A raised check is a fault and stops the
engine ([ISA.md](ISA.md)).

C1, synchronization. The programs of all units place cross-unit operations
on common ticks, under the assumption that every duration is as calibrated,
and dispatch is never behind the schedule. The engine raises the underrun
fault in two cases: a posted opcode arrives with depth below 1 (`target −
now ≤ 0`), or a synchronous opcode arrives after its schedule point has
passed (`now > target`). There is no runtime cross-unit synchronization of
scheduled operations.

C2, calibration snapshot. All programs of a system are built against one
set of durations, `d_ro`, D_pub, `window` and tick frequency, and the
program and the profiles of a unit travel in one container. A recalibration
that changes a duration implies new programs. The engine has no runtime
check of C2.

C3, deadline-valid results. A `readback` is scheduled at least `d_ro` ticks
after its capture, where `d_ro` is the readout latency of the system
configuration ([../CONFIG.md](../CONFIG.md)). The engine raises the
not-ready fault when a `readback` that acts reaches its schedule point
before the result is valid. State bits carry no valid flag: a read of a
global bit before publish + D_pub returns the previous value, and the
timing path contains no handshake.

C5, timebase identity. The shared clock and the shared T=0 line establish
equal timebases by construction. Every engine latches the tick at which the
line is asserted, the control plane reads the value while the line is held
(`qpx-ctl system stat`), and equal values on all units are the criterion.
`qpx-ctl system run` also compares the stop cycle counts of the units.

## 8. Worked examples

The examples are hand-written `.qas` sources for the system of
`configs/demo`: `tick_hz` = 500 MHz, `d_pub = 100`, `d_ro = 100`, `window`
= 16, with the channels of its `system.toml` and `layout.toml`. Each
listing assembles with `qpx-ee asm assemble`. Ticks are relative to T0. The
`.profile` sections are omitted, and the profile indices follow one
convention:

| channel type | profile | meaning                                    |
|--------------|---------|--------------------------------------------|
| `sim_xy`     | 0       | `x90`, waveform `drag20`, 10 ticks         |
| `sim_xy`     | 1       | `x180`, waveform `drag20`, 10 ticks        |
| `sim_flux`   | 0       | `cz`, waveform `czflat40`, 20 ticks        |
| `sim_ro_out` | mask    | bit *i* probes tone *i*                    |
| `sim_ro_in`  | mask    | bit *i* arms the discriminator of tone *i* |

An H is `rz 90°`, `x90`, `rz 90°` on the `xy` channel, one tick apart, and
the phase operand 16384 is a quarter turn. A CX is an H on the target, a
`cz` on the coupler and a second H on the target. Every instruction that
follows a synchronous opcode carries a lead-in of 8 ticks or more
([ISA.md](ISA.md)).

### 8.1 Scheduling mechanics

For a posted instruction *I* with arrival tick `t_arr(I)` in dispatch:

```
t_ins(I) = max( t_arr(I), target(I) − L )     ; stall until the window opens
depth(I) = target(I) − t_ins(I)               ; in 1 … L, else underrun (C1)
```

In straight-line posted flow `t_arr(I)` is one tick after the insertion of
the predecessor. The consequences are:

- Depths are neither encoded nor chosen. A later start of dispatch reduces
  the depths and leaves the fire times unchanged.
- Two instructions with the same target fire on the same tick, independent
  of their insertion ticks.
- *L* is dimensioned by burst density and not by the span of the schedule:
  stalls absorb arbitrary gaps, and *k* events on one tick require *k*
  dispatch ticks before it.

### 8.2 One unit, delay-line dispatch

Two qubits of unit 0, q0 on `u0.ch0` and q1 on `u0.ch1`. The demo
`fanout.qas` covers the same mechanism.

```
.unit 0 qpx-ee
    0   pulse 0 1           # I1: x180 q0, u0.ch0
    0   pulse 1 1           # I2: x180 q1, u0.ch1
    12  pulse 0 0           # I3: x90 q0
    13  pulse 0 0           # I4: x90 q0
    0   pulse 1 0           # I5: x90 q1
    10  halt                # I6

.meta
UNIT_MASK = u0
.end
```

The Δ of I3 counts from the schedule point of I2, an instruction on the
other channel, and not from an event on its own channel. Insertion with
*L* = 16, for an engine armed early enough that I1 waits at the window
edge:

| instr | arrives | target | window opens | inserted | depth |
|-------|---------|--------|--------------|----------|-------|
| I1    | early   | 0      | −16          | −16      | 16    |
| I2    | −15     | 0      | −16          | −15      | 15    |
| I3    | −14     | 12     | −4           | −4       | 16    |
| I4    | −3      | 25     | 9            | 9        | 16    |
| I5    | 10      | 25     | 9            | 10       | 15    |

I1 and I2 share target 0, I2 is inserted one position shallower, and both
fire on tick 0. I4 and I5 repeat the pattern at tick 25. I3 and I4 stall
at the window edge and are inserted at depth *L*. I6 is synchronous: it
arrives at tick 11 and is held until its schedule point, tick 35.

| tick | `u0.ch0`       | `u0.ch1`       |
|------|----------------|----------------|
| 0    | I1 x180, to 10 | I2 x180, to 10 |
| 12   | I3 x90, to 22  |                |
| 25   | I4 x90, to 35  | I5 x90, to 35  |
| 35   | halt           |                |

### 8.3 A two-qubit gate across units

A Bell pair of q1 on unit 0 and q2 on unit 1: `h q1; cx q1, q2`. The coupler
of the pair is `u0.ch3`, so unit 0 plays the `cz` and unit 1 plays both H
of the target. The demo `ghz.qgs` covers the same mechanism.

```
.unit 0 qpx-ee
    0   rz 1 16384          # h q1, u0.ch1
    1   pulse 1 0
    1   rz 1 16384
    18  pulse 3 0           # cz q1,q2 on the coupler u0.ch3
    32  halt

.meta
UNIT_MASK = u0 | u1
.end

.unit 1 qpx-ee
    0   rz 1 16384          # h q2, u1.ch1
    1   pulse 1 0
    1   rz 1 16384
    38  rz 1 16384          # h q2
    1   pulse 1 0
    1   rz 1 16384
    10  halt

.meta
UNIT_MASK = u0 | u1
.end
```

| tick    | unit 0                 | unit 1                  |
|---------|------------------------|-------------------------|
| 0 … 2   | h q1, x90 from 1 to 11 | h q2, x90 from 1 to 11  |
| 20      | cz q1,q2, to 40        |                         |
| 40 … 42 |                        | h q2, x90 from 41 to 51 |
| 52      | halt                   | halt                    |

The units exchange no bit. The second H of unit 1 follows the end of a
pulse that unit 0 plays, and the alignment is contained in the two deltas
18 and 38 alone.

### 8.4 Active reset

Measure q0 on unit 0 and flip it if it reads 1. The feedline of unit 0 is
`u0.ch6` (drive) and `u0.ch7` (capture), and q0 is tone 0. The demo
`readback-0.qas` covers the same mechanism.

```
.unit 0 qpx-ee
    0   pulse 6 1           # probe q0: tone 0 of the feedline
    0   pulse 7 1           # capture q0
    104 readback 7 0 l0     # tone 0 into l0, past d_ro
    8   pulsenz l0 0 1      # x180 q0 iff l0 == 1
    10  halt

.meta
UNIT_MASK = u0
.end
```

| tick | event                                         |
|------|-----------------------------------------------|
| 0    | probe and capture fire                        |
| 100  | the result of tone 0 is valid (`d_ro`)        |
| 104  | `readback` writes `l0`, readable from 105     |
| 112  | the x180 fires iff `l0` is 1                  |
| 122  | halt                                          |

The timeline is identical for both outcomes: the predicate is evaluated at
the fire tick 112, and the pulse plays or is discarded. No other unit
requires information about the outcome.

### 8.5 Cross-unit feed-forward

Measure q0 on unit 0 and flip q2 on unit 1 if it reads 1. Unit 0 publishes
the result by a `mov` into its own `g0`. Unit 1 selects the segment of unit
0, copies the committed bit into a local bit at publish + D_pub, and
predicates the pulse on the local bit. The demo `selector.qas` covers the
read of a selected segment.

```
.unit 0 qpx-ee
    0   pulse 6 1           # probe q0
    0   pulse 7 1           # capture q0
    104 readback 7 0 l0
    8   mov g0 l0           # publish: visible system-wide D_pub later
    120 halt

.meta
UNIT_MASK = u0 | u1
.end

.unit 1 qpx-ee
    0   sel 0               # gN names the segment of unit 0
    204 nop
    8   mov l0 g0           # the committed bit into a local bit
    8   pulsenz l0 1 1      # x180 q2 iff l0 == 1, u1.ch1
    12  halt

.meta
UNIT_MASK = u0 | u1
.end
```

| tick | unit 0                         | unit 1                          |
|------|--------------------------------|---------------------------------|
| 0    | probe and capture fire         | `sel 0`                         |
| 104  | `readback` writes `l0`         |                                 |
| 112  | `mov g0 l0`, the publish       |                                 |
| 212  | `g0` new in the local view     | `g0` new, `mov l0 g0` reads it  |
| 220  |                                | the x180 fires iff `l0` is 1    |
| 232  | halt                           | halt                            |

The publish at 112 is visible at 112 + D_pub = 212 in both local views.
The feed-forward costs `d_ro` + D_pub and the lead-ins of the two listings,
independent of the distance between the two units, and the program of unit
1 contains no wait on unit 0.

### 8.6 GHZ state across three units

`h q1; cx q1, q2; cx q2, q3` with q1 on unit 0, q2 on unit 1 and q3 on unit
2. The couplers are `u0.ch3` for q1,q2 and `u1.ch2` for q2,q3. The demo
`ghz.qgs` is the same circuit over seven qubits.

```
.unit 0 qpx-ee
    0   rz 1 16384          # h q1, u0.ch1
    1   pulse 1 0
    1   rz 1 16384
    38  pulse 3 0           # cz q1,q2 on u0.ch3
    100 halt

.meta
UNIT_MASK = u0 | u1 | u2
.end

.unit 1 qpx-ee
    20  rz 1 16384          # h q2, u1.ch1
    1   pulse 1 0
    1   rz 1 16384
    38  rz 1 16384          # h q2
    1   pulse 1 0
    1   rz 1 16384
    38  pulse 2 0           # cz q2,q3 on u1.ch2
    40  halt

.meta
UNIT_MASK = u0 | u1 | u2
.end

.unit 2 qpx-ee
    80  rz 1 16384          # h q3, u2.ch1
    1   pulse 1 0
    1   rz 1 16384
    38  rz 1 16384          # h q3
    1   pulse 1 0
    1   rz 1 16384
    18  halt

.meta
UNIT_MASK = u0 | u1 | u2
.end
```

| tick      | unit 0           | unit 1           | unit 2           |
|-----------|------------------|------------------|------------------|
| 0 … 2     | h q1, 1 to 11    |                  |                  |
| 20 … 22   |                  | h q2, 21 to 31   |                  |
| 40        | cz q1,q2, to 60  |                  |                  |
| 60 … 62   |                  | h q2, 61 to 71   |                  |
| 80 … 82   |                  |                  | h q3, 81 to 91   |
| 100       |                  | cz q2,q3, to 120 |                  |
| 120 … 122 |                  |                  | h q3, 121 to 131 |
| 140       | halt             | halt             | halt             |

Unit 2 starts 80 ticks after T0 and is aligned with the `cz` of unit 1
without a message from another unit: the three programs contain the
alignment entirely.

### 8.7 Repeat until success

Unit 0 rotates q0 by `x90` and measures it until the result is 1, and unit
1 flips q2 after the success. Both units execute the loop and take the
branch on the same bit at the same tick ([SYNC.md](SYNC.md)). The demos
`loop.qas` and `rendezvous.qgs` cover loops on a local and on a published
bit.

```
.unit 0 qpx-ee
loop:
    8   pulse 0 0           # x90 q0
    10  pulse 6 1           # probe q0
    0   pulse 7 1           # capture q0
    104 readback 7 0 l0
    8   mov g0 l0           # publish the outcome
    112 nop
    8   brz g0 loop         # the shared decision
    18  halt

.meta
UNIT_MASK = u0 | u1
.end

.unit 1 qpx-ee
    0   sel 0
loop:
    123 nop
    127 brz g0 loop         # the shared decision
    8   pulse 1 1           # x180 q2, u1.ch1
    10  halt

.meta
UNIT_MASK = u0 | u1
.end
```

One iteration has 250 ticks. With *b* = 250 · *i* the start of iteration
*i*:

| tick      | unit 0                       | unit 1                  |
|-----------|------------------------------|-------------------------|
| *b* + 8   | x90 q0, to *b* + 18          |                         |
| *b* + 18  | probe and capture fire       |                         |
| *b* + 122 | `readback` writes `l0`       |                         |
| *b* + 130 | `mov g0 l0`, the publish     |                         |
| *b* + 230 | `g0` new in the local view   | `g0` new                |
| *b* + 250 | `brz g0 loop`                | `brz g0 loop`           |

Both units read the committed `g0` of unit 0 at *b* + 250, at or after
publish + D_pub, so both take the same branch. The loop body of unit 1 is
delay alone. With success in iteration *n*, counted from 1, unit 1 fires
the x180 at 250 · *n* + 8 and both units halt at 250 · *n* + 18. A unit
whose program does not depend on the loop does not contain it.
