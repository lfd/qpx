# QPX AWG backend interface

The interface between the execution engine of a unit and the AWG backend,
the analog side of the unit: the slot types, the channel port, the meaning of
a fire per slot type, the return of readout results and the simulation
components. The engine side is described in
[qpx-ee/ARCHITECTURE.md](qpx-ee/ARCHITECTURE.md) and
[qpx-ee/ISA.md](qpx-ee/ISA.md), the configuration keys in
[CONFIG.md](CONFIG.md).

## Terms

- A channel is one output of the execution engine. An engine has at most 32
  channels, because the channel field of an instruction has 5 bits.
- A slot is the component at the end of one channel. The slot map of a unit
  variant assigns one slot type to every channel ([CONFIG.md](CONFIG.md)).
- A profile is one entry of the calibration table of a channel. A pulse names
  it by a 9-bit index.
- A tone is one resonator frequency of a readout feedline. A readout slot
  has `tones` tones, numbered from 0.
- The phase frame of a channel is a 16-bit fraction of a turn that a slot adds
  to the carrier phase of its pulses.
- The readout latency `d_ro` is the number of ticks from a capture to its
  valid result ([CONFIG.md](CONFIG.md)).
- The counterpart is the component attached behind a slot. The slot reports
  its pulses to it and receives the channel occupation and the readout
  results from it.
- A fire is one act that the engine presents to a slot in one tick.

## Slot types

| `type`       | id | key     | channel                                  | phase frame |
|--------------|----|---------|------------------------------------------|-------------|
| `sim_xy`     | 0  | none    | XY drive of one qubit                    | yes         |
| `sim_flux`   | 1  | none    | flux line, Z of a qubit or a coupler     | no          |
| `sim_ro_out` | 2  | `tones` | readout drive of one feedline            | no          |
| `sim_ro_in`  | 3  | `tones` | capture end of one feedline              | no          |

The declarations are `Slot.scala` (`srcs/qpx-platform/scala/slot`). `tones` is the
number of resonators of the feedline and is accepted from 1 to 16. The ids
are an ABI: `qpx-ee gen cheaders` emits them as `enum qpx_slot_type` in
`qpx_slots.h`. All four types are simulation components.

## The channel port

The normative form of the interface is Scala, in `srcs/qpx-platform/scala`. The
project `slot` holds the slot declarations and has no hardware dependency,
so the assembler and the configuration reader use it. The project `hw` holds
the channel port and the simulation components (`Backend.scala`). Per
channel:

| signal        | width   | direction          | semantic                                                                |
|---------------|---------|--------------------|-------------------------------------------------------------------------|
| `fire.valid`  | 1       | engine → slot      | A fire is presented in this tick.                                       |
| `fire.play`   | 1       | engine → slot      | Selects the act: 1 plays `prof`, 0 advances the phase frame by `phase`. |
| `fire.prof`   | 9       | engine → slot      | Valid with `play` = 1: index of the profile.                            |
| `fire.phase`  | 16      | engine → slot      | Valid with `play` = 0: frame advance as a fraction of a turn.           |
| `arm`         | 1       | engine → slot      | Marks the beginning of a shot; the slot clears its phase frame.         |
| `busy`        | 1       | slot → engine      | Asserted while the channel plays a waveform.                            |
| `event.valid` | 1       | slot → counterpart | The channel played a pulse in this tick.                                |
| `event.prof`  | 9       | slot → counterpart | Index of the profile played.                                            |
| `event.frame` | 16      | slot → counterpart | Phase frame held at the pulse; 0 on slots without a frame.              |

A capture slot (`sim_ro_in`) has two further signals towards the engine:

| signal        | width   | direction     | semantic                                        |
|---------------|---------|---------------|-------------------------------------------------|
| `read.result` | `tones` | slot → engine | One discriminated bit per tone.                 |
| `read.valid`  | `tones` | slot → engine | One validity bit per tone.                      |

The widths 9 and 16 are constants of the interface (`Awg.profWidth`,
`Awg.phaseWidth`). The engine qpx-ee asserts at elaboration that its
instruction encoding has the same widths.

A slot acts on a fire in the tick of its arrival. The schedule of the engine
times every fire, and the engine evaluates the predicate of an instruction in
the tick of the fire: an instruction whose predicate fails produces no fire.
The tick of an event leaves the unit once, as the timebase of the unit, and
applies to all its channels.

Three instructions reach a slot as a fire ([qpx-ee/ISA.md](qpx-ee/ISA.md)):

| instruction | `play` | carries                                           | accepted by    |
|-------------|--------|---------------------------------------------------|----------------|
| `pulse`     | 1      | `prof`                                            | every slot     |
| `rz`        | 0      | `phase`, 16 bits                                  | `sim_xy` slots |
| `rzc`       | 0      | `phase`, its upper 9 bits; the lower 7 are zero   | `sim_xy` slots |

Dispatch raises BADOPCODE for a frame advance addressed to a slot of any
other type.

A `sim_xy` slot holds one phase frame, the frame of the qubit of its line. A
frame advance adds `fire.phase` to the frame, modulo one turn, and plays
nothing. A pulse names a profile and leaves the frame unchanged; its carrier
phase is the phase of that profile plus the frame, modulo one turn. The
engine raises `arm` for one tick when it is armed and at every `shot`, so
each shot starts from frame 0.

On a `sim_ro_out` and on a `sim_ro_in` slot the number `prof` is the tone
mask: bit d selects tone d. The mask is the 9-bit profile field of the fired
pulse, so one pulse selects among the tones 0 to 8.

A pulse fired into a raised `busy` stops the engine with the BUSY fault
([qpx-ee/ISA.md](qpx-ee/ISA.md)). A frame advance is not checked against
`busy`.

## Readout

A measurement consists of two pulses of the program: one on the readout
drive, which plays the tones of the mask, and one on the capture slot, which
is the capture. In a gate schedule the two are `probe` and `measure`
([qpx-ee/ASM.md](qpx-ee/ASM.md)).

The offset between the tone and the capture is a delay that the program
schedules. The interface carries no trigger offset, and a capture slot acts
in the tick of its fire like every other slot. `qpx-memory` schedules the
capture pulse `tof` after the tone pulse, where `tof` is the time of flight
of the readout drive channel from `[wiring]` in the layout
([CONFIG.md](CONFIG.md)), rounded up to ticks. The reset prologue that
`qpx-ee asm lower` generates schedules both pulses in the same tick.

The result of a capture is one discriminated bit per selected tone on
`read.result`. The counterpart supplies the bits and their validity `d_ro`
ticks after the capture. A program reads one bit with `readback`: the engine
selects the addressed capture slot and tone from `read`, and a read of a bit
that is not valid stops the engine with the NOTREADY fault
([qpx-ee/ISA.md](qpx-ee/ISA.md)).

## The simulation components

The simulation of a system is qpx-vsim (`srcs/qpx-vsim`), a module of the
LiteX Verilator simulation. Its part `qpxsim` is the counterpart of every
slot of every unit. The counterpart side of a simulation component:

| signal        | width   | direction          | semantic                                          |
|---------------|---------|--------------------|---------------------------------------------------|
| `chain.busy`  | 1       | counterpart → slot | The level forwarded as `busy`.                    |
| `feed.result` | `tones` | counterpart → slot | `sim_ro_in`: the bits forwarded as `read.result`. |
| `feed.valid`  | `tones` | counterpart → slot | `sim_ro_in`: the bits forwarded as `read.valid`.  |

All four components report `event.valid` for a fire with `play` = 1 and pass
`fire.prof` on as `event.prof`.

`sim_xy` implements the phase frame as an accumulator and reports its value
with every pulse as `event.frame`. The counterpart adds the phase of the
profile.

```
                          sim_xy
                ┌──────────────────────────┐
  fire.valid 1  │                          │  event.valid 1
────────────────┼──→(&)────────────────────┼───────────────→
  fire.play 1   │    ↑                     │
────────────────┼────┘                     │
  fire.prof 9   │                          │  event.prof 9
────────────────┼──────────────────────────┼───────────────→
  fire.phase 16 │         ┌───────┐        │ event.frame 16
────────────────┼──→(+)──→│ frame ├───┬────┼───────────────→
                │    ↑    └───┬───┘   │    │
  arm 1         │    └────────│───────┘    │
────────────────┼─── clear ───┘            │
  busy 1        │                          │  chain.busy 1
←───────────────┼──────────────────────────┼────────────────
                └──────────────────────────┘
```

`sim_flux` and `sim_ro_out` hold no state and are the same circuit.
`fire.phase` and `arm` end at the slot, and `event.frame` is 0.

```
                   sim_flux, sim_ro_out
                ┌──────────────────────────┐
  fire.valid 1  │                          │  event.valid 1
────────────────┼──→(&)────────────────────┼───────────────→
  fire.play 1   │    ↑                     │
────────────────┼────┘                     │
  fire.prof 9   │                          │  event.prof 9
────────────────┼──────────────────────────┼───────────────→
  fire.phase 16 │                          │ event.frame 16
───────────────→│                     0 ───┼───────────────→
  arm 1         │                          │
───────────────→│                          │
  busy 1        │                          │  chain.busy 1
←───────────────┼──────────────────────────┼────────────────
                └──────────────────────────┘
```

`sim_ro_in` is that circuit with the capture results passed through.

```
                         sim_ro_in
                ┌──────────────────────────┐
  fire.valid 1  │                          │  event.valid 1
────────────────┼──→(&)────────────────────┼───────────────→
  fire.play 1   │    ↑                     │
────────────────┼────┘                     │
  fire.prof 9   │                          │  event.prof 9
────────────────┼──────────────────────────┼───────────────→
  fire.phase 16 │                          │ event.frame 16
───────────────→│                     0 ───┼───────────────→
  arm 1         │                          │
───────────────→│                          │
  busy 1        │                          │  chain.busy 1
←───────────────┼──────────────────────────┼────────────────
  read.result   │                          │  feed.result
←───────────────┼──────────────────────────┼────────────────
  read.valid    │                          │  feed.valid
←───────────────┼──────────────────────────┼────────────────
                └──────────────────────────┘
```

## qpxsim

The engine forwards the 9-bit profile index on the event port. `qpxsim`
resolves it in the tables of the container the units are loaded with:

```
container (.qab) ── load on each unit ──────────→ engine: program
     │
     └───────────── load on the control channel ─→ qpxsim: profiles,
                                                   profile notes,
                                                   waveform table

engine ─── fire ──→ slot ─── event (prof, frame) ──→ qpxsim ──→ quantum backend
   ↑                                                    │
   └──────────────── busy, results ─────────────────────┘
```

The host sends the container to `qpxsim` with `load` on the control channel
([QCP.md](QCP.md)). `qpxsim` reads the chunks PROFILES, PROFILE_NOTES and
WAVEFORMS of every unit image it installs
([qpx-ee/QAB.md](qpx-ee/QAB.md)). The binding of channels and tones to qubits
is the layout of the system, compiled in as `qpx_ee_layout.h`
([CONFIG.md](CONFIG.md)). The quantum backend is the service that holds the
qubit register ([QSIM.md](QSIM.md)).

A profile reaches the quantum backend only through its profile note. The
note names the qubits, and `qpxsim` compares them with the layout:

| channel         | note           | condition on the record        | sent to the quantum backend            |
|-----------------|----------------|--------------------------------|----------------------------------------|
| XY drive        | `q.xy <gate>`  | `turn` is not 0                | a rotation by `turn`                   |
| coupler         | `<gate> qA,qB` | `swap` = 0, `cphase` = 180°    | `cz` on the pair                       |
| readout drive   | `q resonator`  | none                           | nothing                                |

- The axis of an XY rotation lies in the equatorial plane at the angle
  `phase` of the profile plus `event.frame`.
- A profile without a note and a profile that fails the condition send
  nothing; their pulses are reported and occupy the channel.
- A note that names other qubits than the layout binds to the channel
  terminates the simulation when the container is installed.

On an event of a capture channel `qpxsim` takes `event.prof` as the tone mask
and measures the qubit of each selected tone in the quantum backend. It
clears `feed.valid` in the tick of the capture. `d_ro` ticks later it places
the bits on `feed.result` and raises all bits of `feed.valid`.

The occupation of a channel follows from the same tables. The profile of an
XY or flux channel names a waveform, the WAVEFORMS chunk gives its name, and
the calibration gives the duration under that name
([CONFIG.md](CONFIG.md)). `qpxsim` raises `chain.busy` for that span, rounded
up to ticks. On a readout drive the span is `[readout] duration` of the
calibration. A capture channel is never occupied. Asserting the T=0 line
clears the occupation of all channels.
