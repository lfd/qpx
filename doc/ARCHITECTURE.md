# QPX Architecture

A system consists of n control units, U0 … Un-1. Each unit, an FPGA board in
practice, carries a VexiiRiscv control processor and an execution engine. The
engine drives the channels of an AWG backend, which in turn controls a set of
qubits. The reference engine is the QPX Execution Engine, QPX-EE
([qpx-ee/ARCHITECTURE.md](qpx-ee/ARCHITECTURE.md)), a Wishbone peripheral of
the LiteX SoC built around the control processor.

The engines exchange classical data over a shared deterministic interconnect.
The control processor is control plane only and is not on the hard real-time
path.

---

## 1. Global synchronization

A hub distributes the QPX clock and the T=0 line to every unit.

1. Clock: all engines run from one global clock, the QPX clock. One period
   of it is a tick, and `tick_hz` in the system configuration gives its
   frequency ([CONFIG.md](CONFIG.md)). The control processor of a unit runs
   in a clock domain of its own and is off the real-time path.
2. Timebase: every engine holds a 64-bit timebase counter in ticks. While
   the T=0 line is held, the counter reads zero. When the hub releases the
   line, all counters start on the same edge. The synchronization criterion
   is that the timebase counters are equal at every instant, which the
   shared clock and the shared line give by construction.

The T=0 line resets the timebase and nothing else. A program starts at an
absolute tick T0 of the timebase, written at arm time. A run is the sequence:

1. the hub holds the T=0 line,
2. every unit is loaded and armed against a lead tick T0,
3. the hub releases the line.

Arming is refused while the line is not held. On the edge that asserts the
line, every engine latches the value its timebase had reached. The control
plane reads the latched value while the line is held, and equal values on all
units show that no unit has drifted. The host side of the sequence is in
[QCP.md](QCP.md), the engine side in [qpx-ee/MMIO.md](qpx-ee/MMIO.md).

## 2. The interconnect: the state mirror

All cross-unit classical traffic is published state. A participant on the
interconnect is a node, and a node is a control unit or a decoder. There is
logically one global bitmap of state bits, partitioned into one segment of 32
bits per node. The state mirror keeps a replica of the whole bitmap at every
node, the local view of that node.

Each node is the unique writer of its own segment and a reader of all
segments, so write conflicts and arbitration do not exist. On a unit, every
write to the bitmap is a scheduled instruction that writes an own global bit,
and the write is the publish ([qpx-ee/SYNC.md](qpx-ee/SYNC.md)). A
measurement result is local to its unit and reaches the bitmap through such a
write.

The publish latency D_pub is the one timing parameter of the state mirror: a
write to an own global bit is visible in the local view of every node, the
writer's included, D_pub ticks later. The value is the key `d_pub` of the
system configuration ([CONFIG.md](CONFIG.md)), at least 2. A segment therefore
changes when the schedule of its writer says so, changes at the same tick in
every local view, and is stable between publishes. Every publish instant is
known when the programs are written, on every unit.

A decoder is a node without channels and without a program. It reads the
segments that carry syndromes and publishes corrections into its own segment
after a configured latency. Its parameterisation, the mapping of published
syndrome bits onto the stabilisers of the code and the correction mode,
travels with the program image.

The link is the module that implements the state mirror. Its interface
toward a node is the segment of that node and the local view, and D_pub is
its property.

## 3. Modularity

The architecture separates component interfaces from their implementations.
Each seam below is an explicitly defined interface, and the component behind
it is replaced or refined without a change to the rest of the system.

- The execution engine. The interface consists of the QPX clock, the T=0
  line, the own segment and the local view of the state mirror, the window
  of the control processor and the channels of the AWG backend
  ([AWG.md](AWG.md)). QPX-EE is the reference implementation behind it.
- The node. Units and decoders use the same interface of the state mirror.
  The decoder models are selected per node in the system configuration
  ([CONFIG.md](CONFIG.md)).
- The quantum model. `qpxsim` resolves a fired pulse into a gate. The
  quantum register is held by an out-of-process service behind the protocol
  of [QSIM.md](QSIM.md), so the model is exchanged by the choice of a
  binary, and the translation of pulses into gates is unaffected.
- The link. The interface toward a node is committed state bits and the
  publish latency, independent of the implementation of the link.
- The toolchain. A gate schedule names operations symbolically. Lowering
  against the layout and the calibration of the configuration bundle, and
  assembling, yield the container that the control system executes
  ([qpx-ee/ASM.md](qpx-ee/ASM.md), [QAB.md](QAB.md)). The chain belongs to
  the reference engine, and another engine brings its own formats.
- The parameters. The tick frequency, the publish latency, the readout
  latency `d_ro` and the calibration data are system configuration
  ([CONFIG.md](CONFIG.md)), with values for superconducting transmons.
  Another modality changes the numbers and not the execution model.
- The control plane. One protocol ([QCP.md](QCP.md)) loads, arms and
  manages units. Simulated units are reached through a TAP device per unit,
  and the same tools serve hardware.

## 4. Aspects of FTQC

The FTQC workload is the QEC cycle repeating every few microseconds:
entangle, measure ancillas, pass syndromes to the decoder, apply corrections
and decisions, start the next cycle, with lattice-surgery logical operations
on top. `if (measure(q)) …` decomposes into requirements that an engine on
the platform has to meet. [qpx-ee/FTQC.md](qpx-ee/FTQC.md) describes how the
reference engine meets them.

- Mid-circuit measurement: a measurement acts like a gate, its result is
  available at a known time, and execution never stalls on it.
- Deterministic feed-forward: a measurement outcome steers later
  operations, local or on another unit, without disturbing the timing of
  anything else.
- Pauli frames: most corrections need no pulse. They are bookkeeping folded
  into later results, and only the physically required remainder reaches a
  qubit.
- Data-dependent control flow: branches and loops whose course depends on
  measurements, without loss of the predictability of the schedule.
- The decoder loop: syndromes reach a decoder and corrections return within
  a hard latency budget, and the throughput of the decoder exceeds the
  syndrome rate.

## 5. Simulation methodology

Development is simulation-first, on LiteX and Verilator. The simulator is one
flattened Verilator model with the units `unit_0` … `unit_{n-1}`, sized by
the system configuration (`--qpx-config`, [CONFIG.md](CONFIG.md)). The QPX
clock is one net shared by all units, and every control processor has a
clocker of its own. A run is therefore bit-identical from run to run, with
the signals of all units on a single timebase.

The host-side module `qpx` (`srcs/qpx-vsim`) binds the pads of all engines.
Its parts model the environment at the interfaces of the engine:

- Hub: the hub part drives the shared `qpx_t0` pad. `qpx-ctl hub hold`
  holds the line and `qpx-ctl hub go` releases it, and every unit samples
  the same edge.
- Link: `qpxlink` delays every segment by `d_pub` ticks in one ring for the
  system and drives the same local view into every unit.
- Channels: the simulation components of the slot map report every played
  pulse with its 9-bit profile index ([AWG.md](AWG.md)). `qpxsim` resolves
  the index in the profile tables of the loaded container.
- Readout: `qpxsim` answers a capture with the measurement results of the
  quantum model `d_ro` ticks later.
- Quantum model: `qpxsim` resolves a fired pulse into a gate and applies it
  to one register for the whole system ([QSIM.md](QSIM.md)). A blocking
  model costs wall-clock time only: `d_ro` counts simulated ticks, so a slow
  model slows the run and does not change its result.
- Decoder: the decoder models read the local view and publish into their
  segments inside the same tick loop.

The regression anchor is the `.unittest` declaration of a program
([qpx-ee/ASM.md](qpx-ee/ASM.md)): `qpx-ctl … run` judges the stop pc, the
pulse count and the cycle count of every unit against it, and over a system
it compares the stop cycle counts of the units.
