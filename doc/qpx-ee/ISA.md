# QPX-EE Instruction Set Architecture

The QPX-EE ISA is the instruction encoding of the execution engine: the
format of the program that one control unit executes.
[ARCHITECTURE.md](ARCHITECTURE.md) defines the semantics it encodes
(timing model, delay-line dispatch, the contracts, worked examples), and
[FTQC.md](FTQC.md) defines feed-forward and control flow. Those two
documents take precedence over this one. [ASM.md](ASM.md) defines the
textual form of the encoding, the assembly language. The assembler and the
disassembler are inverses over every assemblable word.

---

## 1. Overview

A program is a list of 32-bit instruction words, sorted by time. An
instruction describes an event and the time at which it takes place. It
holds a delta Δ, the number of ticks between its schedule point and that
of its predecessor, and a predicate, which names one bit of the state
register and a polarity *p*.

The engine of a unit consists of one dispatch unit and *C* channels. Each
channel has a delay line of *L* slots, the lookahead window, and a backend.
*C* is the number of slots of the unit variant and *L* is the key `window`
of the unit configuration ([../CONFIG.md](../CONFIG.md)). The timebase is a
64-bit counter of ticks, common to all units. Dispatch keeps the target, a
64-bit accumulator of absolute ticks, and executes at most one instruction
per tick. Arming sets the target to the start tick T0 and the program
counter to 0 ([MMIO.md](MMIO.md)).

Every instruction first advances the target by its Δ. The opcode then
selects one of three dispatch classes:

```
target += Δ

posted:       insert at depth (target − timebase) into the delay line
              at depth 0:  if (state[state_id] == p)  opcode(...)

synchronous:  wait until timebase == target
              if (state[state_id] == p)  opcode(...)

in order:     opcode(...)
```

A posted instruction acts when its slot reaches depth 0, the fire tick,
which equals its target. A synchronous instruction is held in dispatch
until its target, the schedule point. `sel` and `nop` are consumed in
program order as they reach dispatch. Time is the only ordering primitive:
instructions have no dependences beyond their position in the list.
Consecutive posted instructions with Δ=0 fire on the same tick.

The ISA has ten opcodes and one reserved illegal encoding:

| class       | opcodes                                  | effect                                              |
|-------------|------------------------------------------|-----------------------------------------------------|
| posted      | `pulse`, `rz`, `rzc`                     | enter the delay line of a channel, act at fire time |
| synchronous | `br`, `halt`, `shot`, `setb`, `readback` | act at the schedule point                           |
| in order    | `sel`, `nop`                             | select a segment, advance the target                |
| illegal     | `undef`                                  | raise a fault                                       |

A `pulse` names a channel and a profile index of that channel, so the
program text does not contain pulse parameters. `rz` and `rzc` advance the
phase frame of a channel and emit no waveform. A gate is a Δ=0 bundle of
pulses, one per channel it involves.

The state bits are the only data of the ISA, which has no arithmetic and
no data memory.

## 2. Time

The tick is the period of the QPX clock
([doc/ARCHITECTURE.md](../ARCHITECTURE.md)): the rate at which the
timebase counts, the delay lines shift and dispatch executes. Every
immediate in a program that denotes a duration is counted in ticks.

The key `tick_hz` of the system configuration states the clock frequency,
500 MHz in the shipped configurations. Two latencies of the system
configuration are counted in ticks and appear in the rules below:

- `d_ro`, the readout latency: the number of ticks between the fire tick
  of a capture pulse and the validity of its results;
- `D_pub` (key `d_pub`), the publish latency: the number of ticks between
  a write to a global bit and its visibility ([SYNC.md](SYNC.md)).

A program is written against one value of `tick_hz`, `d_ro` and `D_pub`.
The encoding does not depend on them.

## 3. Instruction format

### 3.1 Width

An instruction is 32 bits wide, for every opcode. The MMIO window has a
data width of 32 bits, so the loader writes one bus word per instruction.

### 3.2 Fields

```
 31    28 27    21 20            7 6          1 0
┌────────┬────────┬───────────────┬────────────┬───┐
│ opcode │   Δ    │  per-opcode   │  state id  │ p │
│   4    │   7    │      14       │     6      │ 1 │
└────────┴────────┴───────────────┴────────────┴───┘
```

The opcode occupies [31:28], Δ [27:21] and the predicate [6:0] (state id
[6:1], polarity [0]). The middle 14 bits [20:7] belong to the opcode.
Three opcodes deviate from this layout: the Δ of `nop` spans [27:0], and
`sel` and `rz` place a 16-bit operand in [15:0]. `nop`, `sel`, `shot` and
`rz` have no predicate, and the engine does not read their predicate bits.
The polarity bit makes `brz`/`brnz` one opcode and provides negative
predication, a pulse that plays only if the bit is clear.

Bits that a layout below marks as spare or unused are written as 0 by the
assembler. The engine does not read them.

### 3.3 The Δ field

Δ is the gap between adjacent schedule points. It is unsigned, and Δ=0
expresses simultaneity. Δ is 7 bits on every opcode except `nop`, whose Δ
is 28 bits.

| carrier      | Δ max       | at 500 MHz |
|--------------|-------------|------------|
| every opcode | 127         | 254 ns     |
| `nop`        | 268 435 455 | 0.537 s    |

A gap above 127 ticks is a `nop` before the instruction that ends it, at
the cost of one word. The split does not change the semantics: `nop 200`
followed by `brz` at Δ=0 reads the predicate at the same tick as a `brz`
with a Δ of 200.

## 4. Operands

### 4.1 The state register

The state register (`sreg`) of a unit consists of the constant `z`, 31
local bits and 32 global bits per segment. Every node of the system has
one segment. A unit writes only its own segment, and every unit reads
every segment in its local view: a write is visible on every unit, the
writer included, `D_pub` ticks after the write ([SYNC.md](SYNC.md)).

The selector is a 16-bit register of dispatch that holds a unit id. It
determines the segment that a global name denotes. Arming sets it to the
id of the executing unit, and `sel` changes it.

The 6-bit state id names, on the executing unit:

| id    | name     | access                                                                             |
|-------|----------|------------------------------------------------------------------------------------|
| 0     | `z`      | hardwired constant 0                                                               |
| 1-31  | `l0-l30` | local bits, read and written by the own engine only                                |
| 32-62 | `g0-g30` | global bits of the selected segment; writable only if the own segment is selected  |
| 63    | `gs`     | top bit of the selected segment, reserved as the sync bit ([SYNC.md](SYNC.md))     |

`gs` is identical in hardware to the other global bits. The assembler
rejects the spelling `g31`.

An unconditional instruction has the predicate `(z, p=0)`. The predicate
`(z, p=1)` never holds, and the assembler rejects it.

Arming clears the local bits and the own segment.

### 4.2 Channel and profile

The channel field of 5 bits is the index of a channel in the slot list of
the unit variant. The slot type of a channel is one of `sim_xy`,
`sim_flux`, `sim_ro_out` and `sim_ro_in`. A channel index at or beyond *C*
is ill-formed.

The profile field of 9 bits is passed through the engine without
interpretation. When a pulse fires, its backend emits an event with the
profile index and the phase frame of the channel. `qpxsim` resolves the
index against the profile records of the container. [QAB.md](QAB.md)
defines the records:

| record | fields                                            | index       |
|--------|---------------------------------------------------|-------------|
| `xy`   | waveform, amplitude, frequency, phase, turn       | per channel |
| `flux` | waveform, amplitude, duration, swap, cphase       | per channel |
| `ro_o` | frequency and gain of one tone                    | the tone    |

On a `sim_ro_out` and a `sim_ro_in` channel the profile field of a pulse
is a tone mask: bit *t* selects tone *t*. The 9-bit field addresses the
tones 0…8. The capture has no profile record.

## 5. Execution

### 5.1 Dispatch classes

| class       | opcodes                                  | enters a delay line | condition to proceed          |
|-------------|------------------------------------------|---------------------|-------------------------------|
| posted      | `pulse`, `rz`, `rzc`                     | yes                 | `target − timebase ≤ L`       |
| synchronous | `br`, `halt`, `setb`, `readback`, `shot` | no                  | `timebase == target`          |
| in order    | `sel`, `nop`                             | no                  | none                          |

A posted instruction whose target lies more than *L* ticks ahead stalls
dispatch at the window edge and is inserted at depth *L*. Otherwise it is
inserted on the tick at which it reaches dispatch, at depth `target −
timebase`, and dispatch proceeds. The legal depths are 1…*L*. A slot is 19
bits: the low three bits of the opcode, the sub-opcode, and the half-word
[15:0] of the instruction. A channel accepts at most one slot per fire
tick.

The predicate of a posted instruction is evaluated by its channel at the
fire tick against `z` and the local bits. The selector is not available at
the fire tick, so a global name in a posted predicate is ill-formed. A
posted instruction is predicated on a global bit by staging: a `mov`
copies the committed bit into a local bit at a scheduled tick.

The predicate of a synchronous instruction is evaluated by dispatch at the
schedule point against any state bit. A global name resolves through the
selector. A synchronous instruction is held until its schedule point also
when its predicate is `(z, p=0)`.

Dispatch does not depend on the outcome of a posted predicate: a pulse
that plays and a pulse that does not occupy identical ticks.

### 5.2 Lead-in

Fetch is a registered read of the program store with one request in
flight. No instruction is fetched while a synchronous instruction is held,
and a redirect issues its request one tick after the schedule point.
Dispatch therefore has no lookahead behind a synchronous instruction, and
the instructions that follow it require a lead-in.

Let *B* be the schedule point of a synchronous instruction, and let
follower *j* (*j* = 1, 2, …) be the *j*-th instruction executed after it.
Follower *j* reaches dispatch at the earliest at tick

```
no redirect:  B + j         (setb, readback, halt and br not taken, shot at the end of the count)
redirect:     B + 1 + j     (br taken, shot that loops)
```

An instruction that reaches dispatch at tick *t* requires

```
posted:       target ≥ t + 1
synchronous:  target ≥ t
```

and raises UNDERRUN otherwise. `sel` and `nop` have no requirement and
count as followers. The following rules result:

- A burst of *k* posted instructions on one tick directly after a
  synchronous instruction requires `Δ₁ ≥ k + 1` on its first member, and
  `Δ₁ ≥ k + 2` after a redirect.
- A synchronous instruction directly after another one requires `Δ ≥ 1`,
  and `Δ ≥ 2` after a redirect. Two synchronous instructions cannot share
  a tick. Reading *n* results takes *n* readbacks on *n* ticks.
- A branch to itself requires `Δ ≥ 2`.
- Without a preceding synchronous instruction, dispatch runs up to *L*
  ticks ahead of the timebase, so a burst on one tick holds at most *L*
  posted instructions.

The delay lines continue to shift while a synchronous instruction is held:
every slot inserted before it fires on schedule.

### 5.3 Faults

| code | name        | condition                                                                           |
|------|-------------|-------------------------------------------------------------------------------------|
| 0    | `none`      | no fault                                                                            |
| 1    | `underrun`  | an instruction that reaches dispatch behind its target (lead-in rule above)         |
| 2    | `badopcode` | `undef`, an unallocated opcode, or an ill-formed instruction                        |
| 3    | `wrdenied`  | a `setb` to a global bit while the selector differs from the own unit id            |
| 4    | `notready`  | a `readback` that acts on a result that is not valid at its schedule point          |
| 5    | `overflow`  | a `shot` at its schedule point while the result queue is full ([MMIO.md](MMIO.md))  |
| 6    | `busy`      | a pulse that plays on a channel whose backend reports a playing waveform            |

The fault code is 3 bits, and code 7 is unallocated. `.unittest` declares
and QCP reports these names ([ASM.md](ASM.md), [../QCP.md](../QCP.md)).

The ill-formed instructions are: a `pulse` or `rzc` with a global
predicate name, a posted instruction with a channel at or beyond *C*, an
`rz` or `rzc` on a channel that is not a `sim_xy` slot, a `setb` with the
destination `z`, and a `readback` with the destination `z`, with a channel
at or beyond *C*, with a channel that is not a `sim_ro_in` slot, or with a
discriminator at or beyond the tone count of the slot. `badopcode` is
raised when the instruction reaches dispatch, before its schedule point
and independent of its predicate.

`wrdenied` is raised at the schedule point, independent of the predicate.
`notready` is raised only if the predicate holds. `busy` is evaluated at
the fire tick and is raised only while the engine is armed or running.

On a fault, fetch stops and the status becomes FAULTED. The fault code and
the pc of the stopping instruction are readable in the control region
([MMIO.md](MMIO.md)). For `busy`, the pc is that of the instruction in
dispatch at the fault tick. The fault tick is not exported. Slots in the
delay lines continue to shift and fire. The timebase is unaffected.
Recovery is HALT, reload and re-arm: an arm is accepted only in HALTED.

## 6. Instructions

The MSB of the opcode states the dispatch class: the encodings 8-15 are
posted, and the encodings 0-7 are processed in dispatch alone.

| enc   | mnemonic    | operands                                         |
|-------|-------------|--------------------------------------------------|
| 0     | `undef`     | none                                             |
| 1     | `halt`      | none                                             |
| 2     | `nop`       | none (Δ spans [27:0])                            |
| 3     | `br`        | signed relative target (14)                      |
| 4     | `setb`      | dest (6) + value (1) + mode (1) + 6 spare        |
| 5     | `sel`       | unit id (16, in [15:0])                          |
| 6     | `readback`  | channel (5) + disc (4) + dest (5)                |
| 7     | `shot`      | signed relative target (14)                      |
| 8     | `pulse`     | channel (5) + profile (9)                        |
| 9     | `rz`        | channel (5) + phase (16, in [15:0])              |
| 10    | `rzc`       | channel (5) + phase (9)                          |
| 11-15 | unallocated | none                                             |

### `undef`, opcode 0

```
 31    28 27                                          0
┌────────┬─────────────────────────────────────────────┐
│  0000  │                  (ignored)                  │
└────────┴─────────────────────────────────────────────┘
```

`undef` raises `badopcode` when it reaches dispatch, without an advance of
the target, an insert or a predicate read. The unallocated encodings 11-15
behave identically. The all-zeros word `0x00000000` is an `undef`, so a
program store that is not loaded faults. The assembler mnemonic is `undef`
([ASM.md](ASM.md)).

### `halt`, opcode 1

```
 31    28 27    21 20            7 6          1 0
┌────────┬────────┬───────────────┬────────────┬───┐
│  0001  │   Δ    │   (unused)    │  state id  │ p │
└────────┴────────┴───────────────┴────────────┴───┘
```

| field    | bits    | range                  | semantics                       |
|----------|---------|------------------------|---------------------------------|
| Δ        | [27:21] | 0…127 ticks            | gap to the schedule point       |
| state id | [6:1]   | any name (`z`/`l`/`g`) | predicate bit                   |
| p        | [0]     | 0 / 1                  | stop iff `state[state_id] == p` |

`halt` is synchronous. If the predicate holds, fetch stops and the status
becomes HALTED; otherwise dispatch continues with the next instruction.
Slots in the delay lines continue to shift and fire, and the timebase
continues to count. `halt` is the only instruction that stops a program.

### `nop`, opcode 2

```
 31    28 27                                          0
┌────────┬─────────────────────────────────────────────┐
│  0010  │                      Δ                      │
└────────┴─────────────────────────────────────────────┘
```

| field | bits   | range               | semantics                 |
|-------|--------|---------------------|---------------------------|
| Δ     | [27:0] | 0…268 435 455 ticks | added to the target       |

`nop` adds Δ to the target and has no other effect. Dispatch consumes it in
one tick, independent of its Δ. The wait takes effect at the following
instruction. A `nop` cannot underrun.

### `br`, opcode 3

```
 31    28 27    21 20            7 6          1 0
┌────────┬────────┬───────────────┬────────────┬───┐
│  0011  │   Δ    │    offset     │  state id  │ p │
└────────┴────────┴───────────────┴────────────┴───┘
```

| field    | bits    | range                     | semantics                       |
|----------|---------|---------------------------|---------------------------------|
| Δ        | [27:21] | 0…127 ticks               | gap to the schedule point       |
| offset   | [20:7]  | signed, −8192…+8191 instr | added to the pc if taken        |
| state id | [6:1]   | any name (`z`/`l`/`g`)    | predicate bit                   |
| p        | [0]     | 0 / 1                     | take iff `state[state_id] == p` |

`br` is synchronous. If the predicate holds, fetch continues at the pc of
the branch plus the offset; otherwise it continues in sequence. The offset
is relative to the branching instruction, so a program is
position-independent. The target accumulates across a backward branch, so
loops require no absolute times. The branch target is truncated to the
width of the pc, log2 of `prog_words` bits.

### `setb`, opcode 4

```
 31    28 27    21 20   15 14 13 12   7 6          1 0
┌────────┬────────┬───────┬──┬──┬──────┬────────────┬───┐
│  0100  │   Δ    │ dest  │v │m │spare │  state id  │ p │
└────────┴────────┴───────┴──┴──┴──────┴────────────┴───┘
```

| field    | bits    | range                                          | semantics                                       |
|----------|---------|------------------------------------------------|-------------------------------------------------|
| Δ        | [27:21] | 0…127 ticks                                    | gap to the schedule point                       |
| dest     | [20:15] | `l0-l30` (1…31), `g0-g30`/`gs` (32…63)         | state bit to write                              |
| v        | [14]    | m=0: 0 clear / 1 set; m=1: 0 assign / 1 xor    | value written, or the combination               |
| m        | [13]    | 0 = set/clear, 1 = mov                         | mode                                            |
| state id | [6:1]   | any name (`z`/`l`/`g`)                         | m=0: predicate bit; m=1: source bit             |
| p        | [0]     | 0 / 1                                          | m=0: predicate polarity; m=1: source polarity   |

`setb` is synchronous. With `m` = 0 it writes `v` to `dest` if the
predicate holds. With `m` = 1 the write is unconditional and the value is
the comparison `state[state_id] == p`: `dest := src` at `p` = 1, the
inverse at `p` = 0, and `dest ^= (src == p)` with `v` = 1. The source
occupies the predicate field, so a mov has no predicate.

A write to a local bit is readable at `target + 1`. A write to a global
bit requires the selector to equal the own unit id and raises `wrdenied`
otherwise. It writes the own segment and is visible in every local view, the
writer's included, at `target + D_pub`. The old value that an xor reads is
the committed view, so two xors on one global bit are at least `D_pub`
ticks apart.

The assembler rejects `z` as a destination and as a mov source. The
mnemonics are `set`/`clear` with their predicated forms and `mov`/`movn`,
`xor`/`xorn`, destination first ([ASM.md](ASM.md)).

### `sel`, opcode 5

```
 31    28 27    21 20   16 15                        0
┌────────┬────────┬───────┬───────────────────────────┐
│  0101  │   Δ    │ spare │          unit id          │
└────────┴────────┴───────┴───────────────────────────┘
```

| field   | bits    | range       | semantics                            |
|---------|---------|-------------|--------------------------------------|
| Δ       | [27:21] | 0…127 ticks | added to the target                  |
| unit id | [15:0]  | 0…65535     | the segment that a global name reads |

`sel` sets the selector. Dispatch consumes it in program order when it
reaches dispatch, and its Δ only advances the target. The selector applies
to every later global reference of a synchronous instruction: predicates,
mov sources and the write check of `setb`. `sel` has no predicate. A unit
id at or beyond the node count of the system reads as constant 0.

The top two unit ids are reserved selectors. Under `sel all` (65535) a
global read returns the AND, under `sel any` (65534) the OR, of that bit
across the local views of the segments of the units in `UNIT_MASK`
([MMIO.md](MMIO.md)). A unit outside the mask is neutral, all-ones under
`all` and all-zeros under `any`. A `setb` to a global bit under a reserved
selector raises `wrdenied`. The control region exposes the current
selector ([MMIO.md](MMIO.md)).

### `readback`, opcode 6

```
 31    28 27    21 20   16 15  12 11    7 6          1 0
┌────────┬────────┬───────┬──────┬───────┬────────────┬───┐
│  0110  │   Δ    │channel│ disc │ dest  │  state id  │ p │
└────────┴────────┴───────┴──────┴───────┴────────────┴───┘
```

| field    | bits    | range                         | semantics                            |
|----------|---------|-------------------------------|--------------------------------------|
| Δ        | [27:21] | 0…127 ticks                   | gap to the schedule point            |
| channel  | [20:16] | a `sim_ro_in` channel         | the capture channel to read          |
| disc     | [15:12] | 0…15, below the slot's tones  | the discriminator of that channel    |
| dest     | [11:7]  | `l0-l30` (1…31)               | local bit that receives the result   |
| state id | [6:1]   | any name (`z`/`l`/`g`)        | predicate bit                        |
| p        | [0]     | 0 / 1                         | read iff `state[state_id] == p`      |

`readback` is synchronous and copies one discriminated bit into one local
bit, readable at `target + 1`. Results are local-only: a result is
published by a `mov` to an own global bit. The mnemonics are `readback`,
`readbackz` and `readbacknz`.

A measurement consists of a `pulse` on the `ro_o` channel, a `pulse` on
the `ro_i` channel, which starts the capture, and one `readback` per
result. The offset between tone and capture is the Δ of the capture pulse.
`tools/qpx-memory` sets it to the time of flight of the `[wiring]` table
of the layout, and the reset prologue of the lowering uses Δ=0.

The engine does not discriminate. Result and validity bits, one per tone,
are inputs of the capture channel. `qpxsim` clears the validity of all
tones of a channel when a capture pulse fires on it and sets it `d_ro`
ticks later. Validity is a level: a read does not consume a result, so one
result can be read into several local bits. A readback in the same tick as
a capture pulse returns the previous result.

### `shot`, opcode 7

```
 31    28 27    21 20                7 6            0
┌────────┬────────┬───────────────────┬──────────────┐
│  0111  │   Δ    │      offset       │    spare     │
└────────┴────────┴───────────────────┴──────────────┘
```

| field  | bits    | range       | semantics                 |
|--------|---------|-------------|---------------------------|
| Δ      | [27:21] | 0…127 ticks | gap to the schedule point |
| offset | [20:7]  | −8192…+8191 | relative branch, as `br`  |

`shot` ends one shot of a multishot run. It is synchronous and has no
predicate. At its schedule point it performs, in one tick:

1. it commits the 31 local bits as the result of the shot
   ([MMIO.md](MMIO.md));
2. it clears the local bits and the phase frame of every channel;
3. it increments `SHOTS_DONE`;
4. it branches by the offset if the incremented `SHOTS_DONE` is below
   `SHOT_COUNT`, and continues in sequence otherwise.

The own global segment and the selector are unchanged. Arming clears
`SHOTS_DONE`. [ASM.md](ASM.md) describes the program structure around
`shot`.

### `pulse`, opcode 8

```
 31    28 27    21 20    16 15            7 6          1 0
┌────────┬────────┬────────┬───────────────┬────────────┬───┐
│  1000  │   Δ    │channel │    profile    │  state id  │ p │
└────────┴────────┴────────┴───────────────┴────────────┴───┘
```

| field    | bits    | range                 | semantics                              |
|----------|---------|-----------------------|----------------------------------------|
| Δ        | [27:21] | 0…127 ticks           | gap to the fire tick                   |
| channel  | [20:16] | 0…*C*−1               | the delay line                         |
| profile  | [15:7]  | 0…511                 | profile index, or tone mask            |
| state id | [6:1]   | `z`, `l0-l30`         | predicate bit, read at the fire tick   |
| p        | [0]     | 0 / 1                 | play iff `state[state_id] == p`        |

`pulse` is posted. If the predicate holds at the fire tick, the backend of
the channel plays the profile and emits an event. Two predicated pulses on
different channels with the same target evaluate independently; they may
test different bits, or the same bit with opposite polarity. When a gate
is conditional, every member of its bundle is predicated on the same bit
and reads the same value on the same tick.

A backend reports `busy` while a waveform plays ([../AWG.md](../AWG.md)).
A pulse that plays while its channel is busy raises the `busy` fault. `rz`
and `rzc` are not affected.

### `rz`, opcode 9

```
 31    28 27    21 20   16 15                        0
┌────────┬────────┬───────┬───────────────────────────┐
│  1001  │   Δ    │channel│          phase            │
└────────┴────────┴───────┴───────────────────────────┘
```

| field   | bits    | range              | semantics                                  |
|---------|---------|--------------------|--------------------------------------------|
| Δ       | [27:21] | 0…127 ticks        | gap to the fire tick                       |
| channel | [20:16] | a `sim_xy` channel | the phase frame to advance                 |
| phase   | [15:0]  | 0…65535            | frame advance, a 16-bit fraction of a turn |

`rz` is posted and has no predicate. At the fire tick the channel adds
`phase` to its phase frame, a 16-bit register, modulo one turn. Every
event of a later pulse on that channel contains the frame, and the
effective carrier phase is the phase of the profile plus the frame. A Z
rotation thus requires no pulse (virtual Z), and one profile serves every
accumulated phase.

An `rz` occupies one fire tick of its channel like a pulse, so the `rz`s
and the pulse of a bracket occupy consecutive ticks: an H
(`Z(π/2) · X90 · Z(π/2)`) takes three ticks. The frame resets to 0 at arm
and at every `shot`.

### `rzc`, opcode 10

```
 31    28 27    21 20    16 15            7 6          1 0
┌────────┬────────┬────────┬───────────────┬────────────┬───┐
│  1010  │   Δ    │channel │     phase     │  state id  │ p │
└────────┴────────┴────────┴───────────────┴────────────┴───┘
```

| field    | bits    | range              | semantics                              |
|----------|---------|--------------------|----------------------------------------|
| Δ        | [27:21] | 0…127 ticks        | gap to the fire tick                   |
| channel  | [20:16] | a `sim_xy` channel | the phase frame to advance             |
| phase    | [15:7]  | 0…511              | frame advance, the top nine bits       |
| state id | [6:1]   | `l0-l30`           | predicate bit, read at the fire tick   |
| p        | [0]     | 0 / 1              | advance iff `state[state_id] == p`     |

`rzc` is the predicated frame advance, in the layout of `pulse`. The nine
phase bits are the top nine bits of the 16-bit fraction of a turn, a
resolution of 1/512 turn. An `rzc` whose predicate does not hold leaves
the frame unchanged, and both outcomes take identical time. `rzc`
implements the feed-forward Pauli Z ([FTQC.md](FTQC.md)): the measurement
result is in a local bit, and the correction is a frame advance. The
mnemonics are `rzz`/`rznz` ([ASM.md](ASM.md)). The assembler rejects a `z`
predicate, because that advance is `rz`.

## 7. Dimensioning

| quantity      | value                                     | source                                |
|---------------|-------------------------------------------|---------------------------------------|
| Δ / channel   | 7 / 5 bits, fixed                         | the encoding                          |
| channels *C*  | at most 32                                | the 5-bit channel field               |
| window *L*    | `window`, 16 in the shipped configs       | `[unit]` of the system configuration  |
| program store | `prog_words`, 1024 in the shipped configs | `[unit]`, a power of two              |
| slot          | 19 bits                                   | sub-opcode (3) + half-word (16)       |
| unit ids      | 65534, plus `all` and `any`               | the 16-bit unit id                    |

The delay lines of a unit hold `C × L × 19` bits. The branch offset of 14
bits covers ±8192 instructions.

## 8. Program loading

A program is fully resident in the program store of `prog_words`
instructions before the engine is armed. The store is written through the
MMIO window while the engine is in HALTED. Fetch reads it with one
registered read per instruction, which is the fetch depth that enters the
lead-in rule. [MMIO.md](MMIO.md) describes the control window and the load
and arm protocol.
