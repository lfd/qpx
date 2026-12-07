# QPX-EE Assembly Language

The QPX Assembly Source (QAS, `.qas`) is the textual form of the ISA
([ISA.md](ISA.md)). A `.qas` source assembles to a `.qab` container
([../QAB.md](../QAB.md), [QAB.md](QAB.md)). The QPX Gate Schedule (QGS,
`.qgs`) is a `.qas` with symbolic operands. Lowering resolves them against the
layout and the calibration of a system and emits a `.qas`.

```
prog.qgs ── qpx-ee asm lower ────→ prog.qas ── qpx-ee asm assemble ──→ prog.qab
            layout, calibration
```

`assemble(disasm(w)) == w` holds for every word the assembler produces, and
the disassembler output is canonical. The assembler encodes through `Isa.scala`
(`srcs/qpx-ee/scala/isa/src/main/scala/qpx`), which the instruction decoder of the
RTL and the golden model of the simulation suite use as well.

## 1. Terms

| term          | meaning                                                                    |
|---------------|----------------------------------------------------------------------------|
| system        | the installation: its control units, its layout and its calibration        |
| unit          | a control unit; it executes one program on its execution engine            |
| node          | a participant of the system with a segment: a unit or a decoder            |
| segment       | the 32 global bits of one node; a unit id is a segment number              |
| decoder       | a node that executes a decoder model, without channels or instructions     |
| tick          | the time unit of the engine                                                |
| channel       | an output or capture line of a unit, 0 to 31, with a profile memory        |
| profile       | an entry of a channel's profile memory, 0 to 511, selected by a pulse      |
| tone          | one frequency component of a readout channel                               |
| tone mask     | the 9-bit profile field of a pulse fired on a readout channel              |
| discriminator | the capture result of one tone, 0 to 15, read by `readback`                |
| `d_ro`        | the readout latency in ticks ([../CONFIG.md](../CONFIG.md))                |
| sreg          | the state register: `z`, 31 local bits and 32 global bits per segment      |
| selector      | the segment whose global bits the names `gN` and `gs` denote, set by `sel` |
| publish       | a write to a global bit of the unit's own segment                          |
| `D_pub`       | the publish latency in ticks, config key `d_pub`                           |
| `UNIT_MASK`   | the set of units over which `sel all` and `sel any` combine global bits    |
| shot          | one repetition of a program; `shot` commits the local bits as its result   |
| lead-in       | the delay required after a held instruction ([ISA.md](ISA.md))             |
| layout        | the binding of qubit lines and couplers to the channels of the units       |
| calibration   | the waveforms, pulses, gates and per-qubit values behind the gate names    |

A qubit has up to four lines, named by their role: `xy` (drive), `z` (flux
bias), `ro_o` (readout tone output) and `ro_i` (readout capture).

## 2. Grammar

A source is a sequence of lines. A directive, a row of a section and an
instruction each occupy one line.

```
[label:]  [delta]  mnemonic  [operands]        # comment
```

Tokens:

```
letter     = "A".."Z" | "a".."z"
digit      = "0".."9"
hexdigit   = digit | "a".."f" | "A".."F"
unsigned   = digit { digit } | "0x" hexdigit { hexdigit } | "0b" ( "0" | "1" ) { "0" | "1" }
number     = [ "-" ] unsigned
signed     = ( "+" | "-" ) unsigned
float      = a decimal floating-point literal such as 0.42, 180 or 40e-9
word       = a run of characters other than whitespace, "," and "#"
label      = ( letter | "_" ) { letter | digit | "_" }
statebit   = "z" | "l" digit { digit } | "g" digit { digit } | "gs"
```

Structure:

```
source     = { decoder | unit }, with at least one unit
decoder    = ".decoder" number word { textline } ".end"
textline   = a non-empty line that does not start with "."
unit       = ".unit" number machine { codeline } { section } ".end"
machine    = "qpx-ee"
section    = ".unittest"   { key "=" value }
           | ".meta"       { key "=" value }
           | ".profile"    { profrow }
           | ".waveforms"  { word }
           | ".result"     { "l" digit { digit } word }
           | ".chunk"      number { hexrow }
hexrow     = offset { byte }, at most 16 bytes
key        = word
value      = the rest of the line, not empty
profrow    = number number type { field } [ '"' note '"' ]
type       = "xy" | "flux" | "ro_o"
field      = word | float
note       = a run of characters other than '"' and "#"
```

Code:

```
codeline   = { label ":" } [ [ number ] mnemonic { operand } ]
mnemonic   = a mnemonic of the mnemonic table
operand    = statebit | number | target | "all" | "any"
target     = label | signed
```

- `#` starts a comment that runs to the end of the line, in every line of a
  source.
- Tokens are separated by whitespace. A comma between tokens of an
  instruction, a `.profile` row or a `.waveforms` row is accepted.
- Mnemonics are lowercase, and labels are case-sensitive. The colon follows
  the label without whitespace.
- A number left of the mnemonic is the delta; the operands follow the
  mnemonic. A line holding a number alone is an error.
- The range of every numeric field starts at 0, so a negative number is
  rejected by the range check of its field.
- In a unit block the code precedes the sections. A code line after the first
  section of a block is an error.
- Each section occurs at most once per unit block.

The code examples of this document that do not start with `.unit` are
fragments of a unit block.

## 3. Delta

The delta is the wait before the instruction in ticks. The engine performs
`target += Δ` and runs the opcode at that schedule point, whether or not the
predicate holds.

| mnemonic   | range                     |
|------------|---------------------------|
| `nop`      | 0 to 268435455 (2^28 - 1) |
| all others | 0 to 127                  |

The delta defaults to 0. Consecutive instructions with delta 0 share a tick:

```
5   pulse 0 1
0   pulse 1 2    # same tick, channel 1
```

A gap above 127 ticks is a `nop` followed by the instruction that ends it. An
out-of-range delta in a `.qas` is rejected.

## 4. Mnemonics

An instruction acts iff `state[state_id] == polarity`
([ISA.md](ISA.md)). The polarity `p0` compares the bit with 0, `p1` with 1.
The mnemonic encodes the predicate: plain, suffix `z` (the bit is 0) and
suffix `nz` (the bit is 1). A predicated mnemonic takes the state bit as its
first operand.

| symbol   | stands for                                         | range                 |
|----------|----------------------------------------------------|-----------------------|
| `B`      | any state bit                                      |                       |
| `L`      | a local bit `lN`                                   |                       |
| `D`      | a destination bit: `lN`, `gN` or `gs`              |                       |
| `S`      | a source bit: any state bit except `z`             |                       |
| `ch`     | a channel                                          | 0 to 31               |
| `prof`   | a profile index, on a readout channel a tone mask  | 0 to 511              |
| `d`      | a discriminator index on the readout channel       | 0 to 15               |
| `unit`   | a segment number, `all` or `any`                   | 0 to 65535 (2^16 - 1) |
| `phase`  | a fraction of a turn as a raw field value          | see below             |
| `target` | a label or a signed offset                         | see below             |

| assembly               | opcode   | state / pol | acts when         |
|------------------------|----------|-------------|-------------------|
| `nop`                  | nop      | none        | always            |
| `pulse   ch prof`      | pulse    | z / p0      | always            |
| `pulsez  L ch prof`    | pulse    | L / p0      | L == 0            |
| `pulsenz L ch prof`    | pulse    | L / p1      | L == 1            |
| `br      target`       | br       | z / p0      | always            |
| `brz     B target`     | br       | B / p0      | B == 0            |
| `brnz    B target`     | br       | B / p1      | B == 1            |
| `halt`                 | halt     | z / p0      | always            |
| `haltz   B`            | halt     | B / p0      | B == 0            |
| `haltnz  B`            | halt     | B / p1      | B == 1            |
| `set     D`            | setb     | z / p0      | always, writes 1  |
| `setz    B D`          | setb     | B / p0      | B == 0, writes 1  |
| `setnz   B D`          | setb     | B / p1      | B == 1, writes 1  |
| `clear   D`            | setb     | z / p0      | always, writes 0  |
| `clearz  B D`          | setb     | B / p0      | B == 0, writes 0  |
| `clearnz B D`          | setb     | B / p1      | B == 1, writes 0  |
| `mov     D S`          | setb     | S / p1      | always, `D := S`  |
| `movn    D S`          | setb     | S / p0      | always, `D := !S` |
| `xor     D S`          | setb     | S / p1      | always, `D ^= S`  |
| `xorn    D S`          | setb     | S / p0      | always, `D ^= !S` |
| `sel     unit`         | sel      | none        | always            |
| `shot    target`       | shot     | none        | always            |
| `rz      ch phase`     | rz       | none        | always            |
| `rzz     L ch phase`   | rzc      | L / p0      | L == 0            |
| `rznz    L ch phase`   | rzc      | L / p1      | L == 1            |
| `readback      ch d L` | readback | z / p0      | always            |
| `readbackz  B  ch d L` | readback | B / p0      | B == 0            |
| `readbacknz B  ch d L` | readback | B / p1      | B == 1            |
| `undef`                | undef    | none        | faults BADOPCODE  |

- `sel all` encodes the selector 65535 (2^16 - 1) and `sel any` the selector
  65534 (2^16 - 2) ([SYNC.md](SYNC.md)).
- `shot` ends a shot and branches to `target` while the shot count is not
  reached.
- The phase of `rz` is the raw 16-bit value, 0 to 65535 (2^16 - 1). The
  phase of `rzz` and `rznz` is the raw 9-bit value, 0 to 511.

## 5. State bits

| name          | id       | meaning                                           |
|---------------|----------|---------------------------------------------------|
| `z`           | 0        | the hardwired zero                                |
| `l0` to `l30` | 1 to 31  | local bits                                        |
| `g0` to `g30` | 32 to 62 | global bits of the selected segment               |
| `gs`          | 63       | the sync bit of the selected segment              |

A global bit is writable while the selector names the executing unit
([SYNC.md](SYNC.md)).

- A `z` suffix on bit `z` is accepted, except on `rzz`; the disassembler
  prints the plain mnemonic.
- An `nz` suffix on bit `z` is rejected.
- A `gN` or `gs` in the predicate of `pulse`, `rzz` or `rznz` is rejected.
- `z` as a destination is rejected, as is the spelling `g31`.
- A `gN` or `gs` as the destination of `readback` is rejected.

## 6. Labels and targets

A label names the instruction it precedes, delta included. Labels are per
unit. Several labels may precede one instruction, and a label may follow the
last instruction.

```
loop:
    20 pulse 0 1
    20 brz l1 loop     # loop while l1 == 0
    10 halt
```

A target is a label or a signed offset in instructions relative to the branch
(`+3`, `-1`). An unsigned number is rejected. The offset range is -8192 to
8191 (-2^13 to 2^13 - 1).

## 7. Sections

| directive          | contents                              | chunk                              |
|--------------------|---------------------------------------|------------------------------------|
| `.unit N qpx-ee`   | the program of unit N                 | UNIT                               |
| `.decoder N model` | the map of the decoder on segment N   | DECODER                            |
| `.end`             | the end of a `.unit` or `.decoder`    |                                    |
| `.unittest`        | the expected outcome of a run         | UNITTEST                           |
| `.meta`            | properties of the program             | META, UNIT_MASK                    |
| `.profile`         | the profile table of the unit         | PROFILES, PROFILE_NOTES, WAVEFORMS |
| `.waveforms`       | the waveform table of the unit        | WAVEFORMS                          |
| `.result`          | the result map of the unit            | RESULTMAP                          |
| `.chunk T`         | a hexdump of a chunk of type T        | T                                  |

The layouts of the generic chunks are given in [../QAB.md](../QAB.md), those
of the `qpx-ee` chunks in [QAB.md](QAB.md).

`.unit N qpx-ee` opens a block, and `.end` closes it. N is 0 to 65535
(2^16 - 1), and the machine is `qpx-ee`. Rejected are a source without `.unit`,
a `.unit` without its machine or for another machine, a block without `.end`, a
`.unit` inside an open block, code or a section outside a block, a duplicate
`.unit`, a duplicate section in a block and an unknown directive.

A decoder is a node like a unit: it has a segment, reads the segments of
the units and writes its own. It executes a decoder model in place of an
instruction stream and drives no channels ([FTQC.md](FTQC.md)).
`.decoder N model` carries the map of the decoder on segment N, which
assigns the syndrome and correction bits to the bits of the segments.

A `.decoder` stands outside every `.unit` block. N is 0 to 65535 (2^16 - 1),
and a duplicate N is rejected. The body is the sequence of the following lines up to its
`.end`: comments and blank lines are removed, each line is trimmed, and the
lines are joined by a newline. `qpxsim` rejects a map whose model differs from
the decoder the system declares on that segment ([../CONFIG.md](../CONFIG.md)).

In a source with several units, a `sel` with a number that is neither a
`.unit` nor a `.decoder` segment of that source produces a warning.

### .unittest

The keys and their numbers are defined in [../QAB.md](../QAB.md). A key
without a name is given as its number; the engine does not compare it.

| key       | value                | compared with                |
|-----------|----------------------|------------------------------|
| `STOP_PC` | a label or a number  | `STOP_PC`                    |
| `PULSES`  | a number             | `PULSE_COUNT`                |
| `CYCLES`  | a number             | `RUN_CYCLES`                 |
| `FAULT`   | a fault name or code | the fault of `ENGINE_STAT`   |

The fault names are `none`, `underrun`, `badopcode`, `wrdenied`, `notready`,
`overflow` and `busy` ([MMIO.md](MMIO.md)).

```
.unittest
STOP_PC = right
PULSES  = 0
CYCLES  = 16
```

The host runner `qpx-ctl` compares the declared keys after a run of one shot.
`qpx-ee test` compares them with the golden model and the RTL.

### .meta

| key         | value                                                    |
|-------------|----------------------------------------------------------|
| `UNIT_ID`   | a number, 0 to 65535 (2^16 - 1)                          |
| `UNIT_MASK` | terms joined by `\|`: `uN`, a decimal or a `0x` number   |

The bits of the terms are combined by OR. In a source with several units,
each `uN` is a `.unit` of that source.

### .profile

A row is `ch prof type fields [note]`. `ch` is 0 to 31 and `prof` 0 to 511.

| type   | `prof`    | fields                                    |
|--------|-----------|-------------------------------------------|
| `xy`   | an index  | `waveform amplitude frequency phase turn` |
| `flux` | an index  | `waveform amplitude duration swap cphase` |
| `ro_o` | the tone  | `frequency gain`                          |

`waveform` is a name; the other fields are of type `float`. `phase`, `turn`,
`swap` and `cphase` are angles in degrees. The field order of a row differs
from the field order of the record in the PROFILES chunk ([QAB.md](QAB.md)).

```
.profile
# ch  prof  type
  0   0     xy    drag20 0.42 5.123e9 0.0 90      "q0.xy x90"
  0   1     xy    drag20 0.84 5.123e9 0.0 180     "q0.xy x180"
  2   0     flux  czflat40 0.6 40e-9 0 180        "cz q0,q1"
  6   0     ro_o  6.742e9 0.3                     "q0 resonator"
  6   1     ro_o  6.815e9 0.3                     "q1 resonator"
```

The note is a quoted field at the end of the row. `qpxsim` checks it against
the layout:

| type   | note                     |
|--------|--------------------------|
| `xy`   | `<qubit>.xy <gate>`      |
| `flux` | `<gate> <qubit>,<qubit>` |
| `ro_o` | `<qubit> resonator`      |

The parser checks the ranges of `ch` and `prof`, the number of fields per type
and duplicate `ch prof` pairs. The PROFILES block of a channel takes the type
of the row with the lowest `prof` on that channel; the types of the other rows
of the channel are not compared with it.

### .waveforms

One name per row, at most 15 bytes, without duplicates. The row index is the
`wave_id` of the profile records. A present section is authoritative: a
`.profile` row naming a waveform outside it is an error. Without the section
the table is the sorted set of the names in the `.profile` rows.

### .result

A row is `lN qubit`: the local bit that stores the measurement of that qubit.
The host reads the local bits from the RESULT snapshot ([MMIO.md](MMIO.md))
and names them through this map. A second row for the same bit is rejected.

### .chunk

A machine chunk the engine does not define, carried verbatim, in the form of
[../QAB.md](../QAB.md): each row is the hex offset of its first byte and up to
16 bytes. T is 0x80 or more, and the types of the `qpx-ee` chunks are
rejected. Lowering rejects `.chunk`.

## 8. The gate schedule

A `.qgs` source has the grammar of a `.qas`. Lowering resolves its symbolic
operands against the layout and the calibration the system file references
([../CONFIG.md](../CONFIG.md)).

| `.qgs`                    | lowers to                                    |
|---------------------------|----------------------------------------------|
| `pulse q0.xy x90`         | `pulse <ch> <prof>` with an `xy` profile     |
| `pulse q0.q1 cz`          | `pulse <ch> <prof>` with a `flux` profile    |
| `probe q0 \| q1`          | `pulse <ro_o ch> <tone mask>`                |
| `measure q0 \| q1`        | `pulse <ro_i ch> <tone mask>`                |
| `readback q1 l1 [result]` | `readback <ch> <d> l1`                       |
| `rz q0.xy <angle>`        | `rz <ch> <phase>`, 16 bits                   |
| `rznz l3 q0.xy <angle>`   | `rznz l3 <ch> <phase>`, 9 bits               |
| `shalt`                   | a branch to the generated ending             |

- `q0.xy` is the line of that role of the qubit. `q0.q1` is the coupler of the
  pair, the qubits in either order. A line or coupler of another unit than the
  unit of the block is rejected.
- An `xy` or `flux` profile is allocated per channel in first-use order, and
  equal values share an entry. A numeric profile operand passes through and
  reserves its index. A gate name on a line of a role other than `xy` is
  rejected.
- `probe` and `measure` take qubits of one channel joined by `|`. Bit i of the
  tone mask selects tone i ([../AWG.md](../AWG.md)). `probe` creates one
  `ro_o` profile per named resonator.
- `readback` takes the qubit; its `ro_i` line determines the channel and the
  discriminator.
- `rz` accepts `q0` for `q0.xy`.
- The predicated forms carry the suffix and the bit as in `.qas`: `pulsenz l3
  q0.q1 cz`, `probez`, `shaltnz`.
- A `readback` marked `result` is added to the result map. The generated map
  is a bijection between local bits and qubits.
- A delta above the range of its instruction, up to 268435455 (2^28 - 1), is
  moved to a generated `nop` in front of the instruction.

An angle is in degrees, or in radians after `rad`, and may be a constant
expression over numbers, `PI`, `+ - * /` and parentheses:

```
rz q0.xy 90
rz q0.xy deg 90
rz q0.xy rad 2*PI/3
```

Lowering generates, per unit block:

| generated            | contents                                                 |
|----------------------|----------------------------------------------------------|
| `.waveforms`         | the waveform names in use, sorted                        |
| `.profile`           | the profile table                                        |
| `.result`            | the readbacks marked `result`                            |
| `.meta UNIT_MASK`    | the active units, the same value in every unit           |
| prologue `__start`   | the reset, the entry barrier, the lead-in                |
| ending `__epilogue`  | `shot __start`, the stop barrier, the halt at `__halt`   |

For every unit of the system without a block in the source, lowering appends a
block with a lone `halt` and the same `UNIT_MASK`.

- The written text starts at `__body`.
- The reset covers every qubit of the unit that has an `ro_i` line and a
  calibrated `x180` amplitude. It probes and measures these qubits, reads them
  into local bits from `d_ro` + 4 ticks after the measure, plays `x180` on
  those that read 1 and clears the bits. The bits are the highest local bits
  the written text does not use. The readbacks of the reset are not part of
  the result map. Lowering requires a positive `d_ro`.
- A unit block is active iff it contains an instruction other than `nop`.
  Lowering evaluates this twice. On the written text it gives the units that
  receive the entry barrier. On the text including the generated reset it
  gives the units of `UNIT_MASK` and the units that receive the stop barrier.
- A barrier is generated iff its set of active units has more than one member
  ([SYNC.md](SYNC.md)); the stop barrier requires a positive `d_pub`. The grid
  period of a barrier is the largest divisor of `d_pub`, not above 127, under
  which the schedule points of all control-flow paths of the units in the set
  are congruent.
- The lead-in is a `nop` of the engine's `window` + 4 ticks, rounded up to the
  grid period.
- `shalt` becomes a branch with the same predicate to a generated stub
  `__padK`, which branches to `__epilogue`. The stubs follow `__halt`.
- The generated labels are `__start`, `__body`, `__epilogue`, `__halt`,
  `__padK`, `__prologue_a`, `__prologue_d`, `__epilogue_a` and `__epilogue_d`.
- `CYCLES` includes the generated code and describes a single shot. The stop
  pc of a lowered program that ends without a fault is `__halt`. `PULSES`
  depends on the measurements of the reset.

Rejected in a `.qgs` are `halt` in every form, `shot`, labels starting with
`__`, the sections `.profile`, `.waveforms`, `.result` and `.meta`, a gate
name on a numeric channel, a `.unit` beyond the unit count of the system and a
`sel` with a number beyond the segment count of the system.

## 9. Tooling

| command                                                  | effect                         |
|----------------------------------------------------------|--------------------------------|
| `qpx-ee asm assemble p.qas -o p.qab`                     | writes the container           |
| `qpx-ee asm lower p.qgs --system system.toml [-o p.qas]` | lowers a gate schedule         |
| `qpx-ee asm disasm p.qab`                                | prints the program as `.qas`   |
| `qpx-ee asm disasm -n p.qab`                             | appends the pc to each line    |

The disassembler restores the labels from SYMTAB and re-emits the sections. A
branch target without a label is printed as a signed offset. The library entry
points are `Asm.assemble`, `Asm.disasm` and `Asm.lower`. An error is reported
as `qpx-ee asm: line N: message`. An error that concerns a whole unit block or
the whole source has no line number.

## 10. Examples

A conditional halt and a conditional pulse:

```
.unit 0 qpx-ee
    100 pulse 2 3
    5   haltnz l2          # stop iff l2 == 1
    0   pulsenz l3 1 2     # plays iff l3 == 1 at fire time
    10  halt
.end
```

Global bits: a publish, a remote bit staged for a pulse predicate, and a wait
on the flags of two units. The executing unit is unit 0.

```
.unit 0 qpx-ee
    set g0              # own segment: the write is the publish
    4  sel 3
    0  mov l7 g5        # unit 3's committed g5 into l7
    20 pulsenz l7 2 4
waita:
    16 sel 0
    0  brz g0 waita     # until the own flag has committed
waitb:
    16 sel 1
    0  brz g0 waitb     # until unit 1's flag has committed
    20 halt
.end
```
