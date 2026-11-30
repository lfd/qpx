# Fault tolerance on QPX-EE

The mechanisms of the execution engine that serve fault-tolerant
operation, and their use in the surface-code memory experiment.
[ISA.md](ISA.md) describes the instructions, [ASM.md](ASM.md) the assembly
and the gate schedule, [SYNC.md](SYNC.md) the state register, the state
mirror and cross-unit control flow.

Two latencies are system configuration ([../CONFIG.md](../CONFIG.md)): the
readout latency `d_ro`, after which a measurement result is valid, and the
publish latency D_pub (config key `d_pub`), after which a write to a
global bit is readable on every unit.

## 1. Mid-circuit measurement

A measurement is scheduled like a gate and consists of two pulses:
`probe` plays the readout tones on the readout output channel, and
`measure` arms the capture on the readout input channel
([ASM.md](ASM.md)). The discriminated result is valid `d_ro` ticks after
the capture is armed.

`readback` copies the result into a local bit at its schedule point. The
engine does not wait for a result. A `readback` whose predicate holds and
whose result is not valid raises the NOTREADY fault. A `readback` whose
predicate does not hold has no effect and raises no fault.

Results are local-only. A result is published by a `mov` to a global bit
of the unit's own segment and is readable on every unit D_pub ticks later.

## 2. Predication

A `pulse` carries a predicate: a state bit and a polarity. Dispatch
inserts the pulse into the delay line of its channel in either case, and
the channel evaluates the predicate at the fire tick. The pulse plays or
does not play, and the schedule is the same for both outcomes.

A pulse predicate names a local bit. A global bit in the predicate raises
the BADOPCODE fault. Feed-forward on a global bit is staged: one `mov`
copies the bit from the local view into a local bit, and the pulse is
predicated on that local bit.

The generated reset is the standard use ([ASM.md](ASM.md)): it measures
every qubit of the unit, reads the results back into local bits, and
plays `x180` under `pulsenz` on the qubits that read 1.

## 3. The phase frame as Z correction

Every XY channel holds a phase frame. `rz` advances it unconditionally by
a 16-bit fraction of a turn. `rzc` (assembly `rzz`/`rznz`) advances it
under a local-bit predicate that the channel evaluates at the fire tick,
by the top nine bits of the turn. Neither plays a waveform. A Z correction
is therefore a predicated frame advance at a fixed schedule point, without
a pulse and without a branch.

The phase frame is reset at arm and at every `shot`.

## 4. The memory experiment and its two correction modes

`tools/qpx-memory` generates a surface-code memory experiment as one
`.qgs`: a number of syndrome rounds, then a readout of the data qubits. A
program is generated for one decoder (`--decoder NAME@SEGMENT`) and one
mode (`--mode`). In both modes each unit reads its measure qubits back in
every round and publishes the results with `mov` into its own segment.
Every round has the same length on every unit, a multiple of D_pub, so the
units remain in lockstep without a barrier inside the round loop.

In the mode `physical` (the default) the corrections are applied in every
round. A round is a four-phase handshake on a ready bit per unit and the
valid bit of the decoder:

1. the unit sets its ready bit after the syndrome bits,
2. it polls the valid bit of the decoder's segment with period D_pub,
3. it copies the X and the Z correction bit of each of its data qubits
   into local bits and clears its ready bit,
4. it applies `pulsenz lN <qubit>.xy x180` and `rznz lN <qubit>.xy 180`
   per data qubit.

The decoder clears its segment when every ready bit is 0. A later answer
extends the round by the same number of polls on every unit. The decoder
model of this mode is `lookup`.

In the mode `frame` no correction is applied during the rounds. Each unit
toggles its ready bit with `xor` and continues with the next round without
reading the answer. The units count the rounds in local bits with a
branch-free decrement. The decoder keeps the accumulated correction, the
Pauli frame, in its segment. After the last round the units read the data
qubits out, publish the raw results, toggle the ready bit once more and
poll the run bit of the decoder with period D_pub. Then one `xor` per data
qubit folds the X correction bit of the decoder's segment into the result
bit of that qubit. The decoder models of this mode are `window` and
`unionfind`.

`qpx-memory` prints the round length of a configuration. The models refuse
the other mode: `lookup` refuses `frame`, `window` and `unionfind` refuse
`physical`.

## 5. The decoder

A decoder is a node of the state mirror. The system configuration declares
it under `[nodes.N]` with `decoder = "<model>"` and a `latency` in ticks
([../CONFIG.md](../CONFIG.md)). The node has a segment, no channels and no
program. The engines do not distinguish its segment from that of a unit:
they read it under `sel N`.

In the system simulation the decoders are C models that the `qpxlink`
module evaluates on every tick (`srcs/qpx-vsim/decoder/`). A decoder reads
the segments of the units from its local view and writes its own segment,
which the link delays by D_pub like every other segment. The map that
assigns syndrome and correction bits arrives with the program as a
`.decoder` block ([ASM.md](ASM.md)).

Per round the decoder forms the parity of each stabilizer as the change of
its raw bit against the preceding round. The X-stabilizer parities of the
first round of a shot are the reference, and the syndrome is the parity
XOR the reference. The answer stands on the segment `latency` ticks after
the ready bits reach the expected level: the valid bit, the run bit while
rounds remain, and one X and one Z correction bit per data qubit.

| Model       | Mode       | Input per round                           |
|-------------|------------|-------------------------------------------|
| `lookup`    | `physical` | the standing syndrome                     |
| `window`    | `frame`    | the increment of the syndrome             |
| `unionfind` | `frame`    | the increments of all rounds of the shot  |
