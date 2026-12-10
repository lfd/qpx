# QPX system configuration

A system is described by a configuration bundle, a directory under
`configs/`. The Makefile selects a bundle with `QPX_CONFIG` (default `surface17`)
and derives `QPX_SYSTEM`, the path of its `system.toml`.

```
configs/surface17/
├── system.toml      the system: engine, unit variants, nodes
├── coupling.toml    which qubits can take a two-qubit gate
├── layout.toml      qubit roles and the channels that carry them
├── calib.toml       the calibration
├── code.toml        the error-correcting code
├── demos.mk         optional: programs this bundle generates
└── demos/
    ├── qas/         programs in assembly
    └── qgs/         gate schedules, lowered against this bundle
```

`system.toml` is the entry point. The names `system.toml`, `demos.mk` and
`demos/` are fixed. The other files are named by keys of `system.toml`, with
paths relative to `system.toml`. The Python reader rejects an unknown key.

## Terms

- A unit is one control unit: a board with one execution engine and its
  channels.
- A variant is the channel complement of a unit. Each variant yields one
  netlist.
- A segment is one position of the state mirror
  ([ARCHITECTURE.md](ARCHITECTURE.md)): 32 global bits that one participant
  publishes and all others read.
- A node is the participant on a segment: a unit or a decoder.
- A tick is one period of the QPX clock.
- A slot is the component at the end of one channel, and a tone is one
  resonator of a readout feedline ([AWG.md](AWG.md)).

## system.toml

| key        | required | meaning                                                      |
|------------|----------|--------------------------------------------------------------|
| `name`     | yes      | name of the system                                           |
| `unit`     | yes      | the engine and the unit variants, see `[unit]`               |
| `nodes`    | yes      | the node on each segment, see `[nodes]`                      |
| `control`  | yes      | control channel as `host:port` ([QCP.md](QCP.md))            |
| `tick_hz`  | yes      | QPX clock in Hz, a positive integer                          |
| `d_pub`    | yes      | publish latency D_pub in ticks                               |
| `d_ro`     | yes      | readout latency in ticks, from a capture to its valid result |
| `coupling` | no       | path of the coupling map                                     |
| `layout`   | no       | path of the layout                                           |
| `calib`    | no       | path of the calibration                                      |
| `code`     | no       | path of the error-correcting code                            |
| `qcp_port` | no       | TCP port the host dials on each unit; default 4223           |
| `sim`      | no       | the keys of the simulation, see `[sim]`                      |
| `board`    | no       | the boards of the system, see `[board.<name>]`               |

- The column gives the requirement of the Python reader, which all tools in
  `tools/` share. A tool that needs an optional file fails without it:
  `layout` is required by `qpx-ee gen cheaders`, `qpx-ee asm lower`, qpx-vsim and
  the quantum backends, `calib` by `qpx-ee asm lower`, `coupling` by
  `qpx-layout`, and all four files by `qpx-memory`.
- Latencies are counted in ticks, and `tick_hz` gives the tick its duration.
  A system is one phase-locked clock domain
  ([qpx-ee/SYNC.md](qpx-ee/SYNC.md)).
- D_pub is applied by the link between the units. In the simulation qpx-vsim
  the link is its part `qpxlink`, which requires `d_pub` of at least 2.
  Programs are scheduled against `d_pub`.
- The endpoint of a unit listens on port 4223. `qcp_port` is the port the
  host connects to.
- The host connects to `host:port` of `control`. qpx-vsim listens on that
  port on all addresses.

## Build-time and run-time keys

| key                              | fixed in                                              |
|----------------------------------|-------------------------------------------------------|
| `[unit]`, the variants           | the netlists `qpx_<variant>.v`                        |
| the highest segment of `[nodes]` | the netlists (width of the state mirror)              |
| `[unit] prog_words`              | the devicetree of the kernel                          |
| `tick_hz`                        | the simulator                                         |
| `name`, `layout`                 | `qpx_ee_layout.h`, compiled into qpx-vsim             |
| the variant of each unit node    | `qpx_ee_layout.h` and the simulator                   |

A change of one of these keys requires a rebuild. qpx-vsim compares `tick_hz`
and the segment count with the values of its build and refuses to start on a
difference. All other keys are read at run time.

## [nodes]

A node is keyed by its segment. The segment count of the system is the
highest declared segment plus one, and a segment without a node is unused.

| node    | keys                 | meaning                                         |
|---------|----------------------|-------------------------------------------------|
| unit    | `unit`, `ip`, `mac`  | variant, address and MAC of the unit            |
| decoder | `decoder`, `latency` | decoder model and its answer latency in ticks   |

- A node carries either `unit` or `decoder`. All keys of its row are
  required.
- The units occupy the segments 0 to n-1 without a gap. The segment of a
  unit is its id.
- `unit` names a variant of `[unit.variant]`. `ip` and `mac` are unique
  among the units.
- `latency` is not negative.
- The segment count is at most 65536.

A decoder node publishes into its segment and reads all others, as a unit
does. It has no channels and runs no program.

```toml
[nodes.14]
decoder = "window"
latency = 28
```

| `decoder`   | algorithm                                                       |
|-------------|-----------------------------------------------------------------|
| `lookup`    | table over the whole syndrome                                   |
| `window`    | that table per round increment; the frame is the xor of answers |
| `unionfind` | matching of the whole history on the space-time graph           |

`latency` counts from the arrival of the syndrome of a round. The map a
decoder decodes arrives with the program as a `.decoder` block
([qpx-ee/ASM.md](qpx-ee/ASM.md)). `qpx-memory --decoder <name>@<segment>`
addresses the block to one decoder. qpx-vsim refuses a block whose model
differs from the decoder on that segment. The load of a container clears the
maps of all decoders.

## [sim]

The keys of a simulated system.

| key            | required | meaning                                                    |
|----------------|----------|------------------------------------------------------------|
| `qsim_backend` | yes      | address of the quantum backend, `unix:<path>` or           |
|                |          | `tcp:<host>:<port>` ([QSIM.md](QSIM.md))                   |
| `qsim_seed`    | no       | seed sent to the quantum backend; default 1                |
| `cpu_hz`       | yes      | the clock the kernel on the verilated CPU counts against   |
| `sdram`        | yes      | SDRAM chip of a unit, by its LiteX name; sets `main_ram`   |
| `units`        | no       | one `{ tap }` per unit, keyed by segment                   |
| `bridge`       | no       | `{ name, address }` of the host bridge of the taps         |

`units` has one entry per unit node, and the taps are unique. `address` is
the address of the host on the bridge with its prefix length, as in
`10.42.254.254/16`. `qpx-build sim` creates the taps and the bridge before
it starts the simulator and removes them when it ends. On the bridge it
runs a dnsmasq that leases each unit the address of its node by its MAC and
serves `build/sim/tftp` over TFTP.

## [board.&lt;name&gt;]

An entry describes one board: its bitstream and the units it carries.

| key          | required | meaning                             |
|--------------|----------|-------------------------------------|
| `type`       | yes      | the board, `vcu118`                 |
| `eb_mac`     | yes      | MAC of the board's Etherbone        |
| `nodes`      | yes      | the unit nodes on the board, a list |
| `sys_clk_hz` | yes      | clock of the CPU in Hz              |
| `qpx_clk_hz` | yes      | clock of the engine in Hz           |

- The name is free.
- The unit at position i of `nodes` sits on port i of the board. The nodes
  need not be consecutive.
- Every node of `nodes` is a unit, and is on one board at most.

```toml
[board.board0]
type = "vcu118"
eb_mac = "02:42:23:02:00:00"
nodes = [0]
sys_clk_hz = 125000000
qpx_clk_hz = 125000000
```

## [unit]

The engine of every unit, uniform across the system. All keys are required.

| key          | meaning                                                               |
|--------------|-----------------------------------------------------------------------|
| `window`     | L, the delay-line lookahead in ticks ([qpx-ee/ISA.md](qpx-ee/ISA.md)) |
| `prog_words` | depth of the program store in instructions, a power of two            |
| `mmio_size`  | MMIO window in bytes, a power of two                                  |
| `variant`    | the unit variants, see below                                          |

`window` is at least 1. The address width follows from `mmio_size`, the
channel count from the `slots` of the variant, and the segment count from
`[nodes]`.

## [unit.variant.&lt;variant&gt;]

`slots` is the slot map of the variant: a table keyed by channel number,
dense from 0, with one entry per channel. The channel count is the number of
entries, at least 1 and at most 32.

| key     | required          | meaning                                |
|---------|-------------------|----------------------------------------|
| `type`  | yes               | slot type ([AWG.md](AWG.md))           |
| `tones` | on a readout slot | number of resonators, 1 to 16          |
| `note`  | no                | free text                              |

`tones` belongs to the types `sim_ro_out` and `sim_ro_in` and is refused on
the others.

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

## coupling.toml

The coupling map: which qubits can take a two-qubit gate.

| key      | meaning                                             |
|----------|-----------------------------------------------------|
| `edges`  | list of pairs of qubit names, undirected            |
| `qubits` | list of qubits without an edge                      |

```toml
qubits = []
edges  = [["q0", "q1"], ["q1", "q2"], ["q2", "q3"]]
```

An edge names two different qubits and occurs once. The map names at least
one qubit.

## layout.toml

The layout binds the roles of every qubit and every coupler to channels.

| key                | required | meaning                                            |
|--------------------|----------|----------------------------------------------------|
| `units`            | yes      | number of units; equals the number of unit nodes   |
| `[qubits.<q>]`     | yes      | `unit` and the channels of the roles of qubit q    |
| `[coupling]`       | no       | `"<a>,<b>" = <channel>`, the coupler of the pair   |
| `[wiring]`         | no       | signal-path latencies in seconds                   |

| key of `[qubits.<q>]` | required | meaning                                 | slot type    |
|-----------------------|----------|-----------------------------------------|--------------|
| `unit`                | yes      | the unit of the qubit                   |              |
| `xy`                  | no       | channel of the XY drive                 | `sim_xy`     |
| `z`                   | no       | channel of the flux line                | `sim_flux`   |
| `ro_o`                | no       | channel and tone of the readout drive   | `sim_ro_out` |
| `ro_i`                | no       | channel and tone of the capture         | `sim_ro_in`  |

| key of `[wiring]`           | required | meaning                                      |
|-----------------------------|----------|----------------------------------------------|
| `default_delay`             | yes      | propagation delay of a drive line            |
| `default_tof`               | yes      | time of flight of a readout chain            |
| `channel."<channel>".delay` | no       | delay of that channel                        |
| `channel."<channel>".tof`   | no       | time of flight of that channel               |

- A channel is written `u<unit>.ch<channel>`, a tone of a readout channel
  `u<unit>.ch<channel>/<tone>`. `ro_o` and `ro_i` name a tone, `xy`, `z` and
  a coupler a whole channel.
- A coupler channel is a `sim_flux` slot. The key of an edge is the pair of
  qubit names joined by a comma, in either order.
- `qpx-ee gen cheaders` checks that every reference exists in the variant of
  its unit, that the slot type matches the role, and that no channel or tone
  is bound twice.
- The qubit register of the system is the set of qubit names in natural
  order (`q2` before `q10`). The index of a qubit in that order is its
  number in `qpx_ee_layout.h`.
- `qpx-memory` requires `[wiring]` and schedules a capture `tof` after its
  tone ([AWG.md](AWG.md)).

```toml
units = 1

[qubits]
q0 = { unit = 0, xy = "u0.ch0", z = "u0.ch4", ro_o = "u0.ch6/0", ro_i = "u0.ch7/0" }
q1 = { unit = 0, xy = "u0.ch1", z = "u0.ch5", ro_o = "u0.ch6/1", ro_i = "u0.ch7/1" }

[coupling]
"q0,q1" = "u0.ch2"

[wiring]
default_delay = 0
default_tof = 70e-9
```

`qpx-layout` derives a layout from the coupling map and the variants of the
unit nodes and prints it; `--out` writes it to a file. The derivation assumes
flux-tunable qubits with tunable couplers, one flux line per qubit and one
per coupler (`SimTunableCoupler` in `qpx-layout`):

- A unit hosts one qubit per XY channel. Its k-th qubit takes the k-th XY
  channel, the k-th readout tone and the k-th capture tone.
- The Z lines take the highest flux channels of the unit, the couplers the
  lowest.
- Qubits are placed breadth-first and cut into runs of the unit sizes.
- The coupler of an edge between two units is assigned to one of the two
  units by a search with backtracking that tries the lower-numbered unit
  first.

## calib.toml

| table                      | required | holds                                                |
|----------------------------|----------|------------------------------------------------------|
| `[device]`                 | yes      | `name`                                               |
| `[waveforms.<w>]`          | yes      | `shape`, `duration`, `sigma`                         |
| `[pulses.<p>]`             | yes      | `waveform`, and `turn` or `swap`/`cphase`            |
| `[gates.<g>]`              | yes      | `pulse`, optional `phase`                            |
| `[<q>]`                    | no       | the calibration of qubit q, see below                |
| `[coupling] "<a>,<b>".<p>` | no       | amplitude of pulse p on that edge                    |
| `[readout]`                | no       | `duration`, `depletion`; both required               |
| `[flux]`                   | no       | `buffer`; required                                   |

| key of `[<q>]`        | required | meaning                                           |
|-----------------------|----------|---------------------------------------------------|
| `qubit_frequency`     | yes      | carrier frequency of the XY drive in Hz           |
| `resonator_frequency` | yes      | frequency of the readout tone in Hz               |
| `xy.<p>`              | no       | amplitude of pulse p on the qubit                 |
| `ro.gain`             | no       | gain of the readout tone                          |
| `t1`, `t2`            | no       | decoherence times in seconds                      |

```toml
[device]
name = "sim-example"

[waveforms]
drag20 = { shape = "drag", duration = 20e-9, sigma = 4e-9 }
czflat40 = { shape = "flat_top", duration = 40e-9, sigma = 2e-9 }

[pulses]
pihalf = { waveform = "drag20", turn = 90 }
pi = { waveform = "drag20", turn = 180 }
cz = { waveform = "czflat40", cphase = 180 }

[gates]
x90 = { pulse = "pihalf", phase = 0 }
y90 = { pulse = "pihalf", phase = 90 }
x180 = { pulse = "pi", phase = 0 }
cz = { pulse = "cz" }

[q0]
qubit_frequency = 5.123e9
resonator_frequency = 6.742e9
ro.gain = 0.3
xy.pihalf = 0.42
xy.pi = 0.84
t1 = 33e-6
t2 = 56e-6

[coupling]
"q0,q1".cz = 0.60

[readout]
duration = 500e-9
depletion = 300e-9

[flux]
buffer = 3e-9
```

- `shape` is `drag` or `flat_top`. `duration` is the whole pulse including
  its ramps in seconds; `sigma` is the flank width.
- A pulse carries either `turn` (a drive, calibrated on the `xy` of a qubit)
  or `swap`/`cphase` (a coupler pulse, calibrated on an edge). Angles are in
  degrees.
- `swap` and `cphase` are the angles of fSim(θ, φ): θ swaps excitation
  between the pair, φ is the phase on |11>. An absent key of the two reads 0.
- A gate names a pulse. `phase` is the carrier phase in degrees, 0 when
  absent, and is refused on a coupler pulse. Gates that share a pulse differ
  in carrier phase.
- `[readout] duration` is the length of the readout tone, `depletion` the
  time the resonator takes to empty after it, and `[flux] buffer` the dead
  time on either side of a flux pulse, all in seconds. `[readout]` applies to
  the whole system.
- An absent `t2` reads 2 `t1`. A `t2` above 2 `t1` is refused.

| gate     | `swap` | `cphase` |
|----------|--------|----------|
| CZ       | 0      | 180      |
| iSWAP    | 90     | 0        |
| √iSWAP   | 45     | 0        |
| Sycamore | 90     | 30       |

`qpx-ee asm lower` resolves a `.qgs` program against the layout and the
calibration and writes the profile table into the lowered `.qas`
([qpx-ee/ASM.md](qpx-ee/ASM.md)). The profile records of the container are
described in [qpx-ee/QAB.md](qpx-ee/QAB.md). `qpx-memory` requires
`[readout]` and `[flux]`. qpx-vsim derives the occupation of a channel from
the waveform durations and `[readout] duration` ([AWG.md](AWG.md)), and the
quantum backends with noise per time read `t1` and `t2`
([QSIM.md](QSIM.md)).

## code.toml

The error-correcting code on the coupling map. All keys are required.

| key           | meaning                                                         |
|---------------|-----------------------------------------------------------------|
| `x_parity`    | `even` or `odd`: the measure qubits that measure X              |
| `[grid]`      | `<q> = [row, column]`, the position of every qubit              |
| `[logical] x` | the data qubits of the logical X operator                       |
| `[logical] z` | the data qubits of the logical Z operator                       |

- The grid is doubled. A data qubit has an odd row and an odd column, a
  measure qubit an even row and an even column.
- The data qubits of a measure qubit are its diagonal neighbours. A measure
  qubit has two or four of them, and every data qubit has at least one
  measure qubit.
- A measure qubit at `[row, column]` measures X if the parity of
  (row + column) / 2 equals `x_parity`, and Z otherwise.

```toml
x_parity = "odd"

[grid]
d0 = [1, 1]
d1 = [1, 3]
a0 = [2, 2]
# the remaining qubits of configs/surface17/code.toml

[logical]
x = ["d3", "d4", "d5"]
z = ["d1", "d4", "d7"]
```

## demos

The programs in `demos/qas/` are assembled, the gate schedules in
`demos/qgs/` are lowered against the bundle and then assembled. The results
are `build/qpx/demos/*.qab`.

`configs/Makefile` holds the rules and includes an optional `demos.mk` of
the bundle. The fragment appends the
`.qgs` files it generates to `DEMO_GEN` and provides their rule, using
`QPX_DIR`, `QPX_SYSTEM`, `QPX_LAYOUT` and `QPX_BUNDLE`.
`configs/surface17/demos.mk` generates the surface-code memory experiments
with `qpx-memory`.

## Tools and their inputs

The Python tools take `--system <system.toml>` and fall back to
`$QPX_SYSTEM`. `make` passes the system of `QPX_CONFIG` to `qpx-build`,
whose verbs and steps are the rows named `qpx-build`; `soc`, `overlay` and
`identity` are steps and run as `qpx-build step <name>`.

| consumer              | reads                                           | produces                       |
|-----------------------|-------------------------------------------------|--------------------------------|
| `qpx-layout`          | system, `coupling`                              | a layout                       |
| `qpx-ee asm lower`    | system, `layout`, `calib`                       | `.qas` with the profile table  |
| `qpx gen cheaders`    | nothing                                         | `qpx_qab.h`, `qpx_slots.h`     |
| `qpx gen python`      | nothing                                         | `qpx_qab.py`                   |
| `qpx-ee gen verilog`  | system                                          | `qpx_<variant>.v`              |
| `qpx-ee gen cheaders` | system, `layout`                                | the `qpx_ee_*.h` headers       |
| `qpx-ee gen dts`      | `name`, `[unit] prog_words`                     | `qpx.dtsi`                     |
| `qpx-ee gen python`   | nothing                                         | `qpx_ee_qab.py`                |
| `qpx-build soc`       | system, the netlists                            | `csr.json` of a platform       |
| `qpx-build sim`       | system, the netlists, `[sim]`                   | host network, the simulator    |
| `qpx-build bitstream` | system, one variant's netlist                   | a bitstream                    |
| `qpx-build flash`     | system                                          | the identity record of a board |
| qpx-vsim              | system, `layout`, `coupling`, `calib`           | nothing                        |
| the quantum backends  | system, `layout`, `coupling`, `calib`           | nothing                        |
| `qpx-build overlay`   | `csr.json`, `qpx.dtsi`                          | `qpx.overlay`                  |
| `qpx-build identity`  | system, `csr.json`                              | identity blobs, preload maps   |
| `qpx-ctl`             | system, `layout`                                | nothing                        |
| `qpx-memory`          | system, `coupling`, `layout`, `calib`, `code`   | a memory experiment, `.qgs`    |
| `qpx-logical`         | system, `--code <code.toml>`                    | nothing                        |

Both generators write to `build/generated/c` and `build/generated/python`.
`qpx gen` writes what the platform defines: `qpx_qab.h` holds the container
format, `qpx_slots.h` the slot type ids. `qpx-ee gen` writes the engine's:
`qpx_ee_regs.h`, `qpx_ee_qab.h` with the engine's chunks on top of
`qpx_qab.h`, and `qpx_ee_layout.h` with the slot maps of the variants, the
variant of each unit and the qubit bindings of the layout.

## The build chain

```
                qpx gen cheaders    ──→ qpx_qab.h, qpx_slots.h
                qpx gen python      ──→ qpx_qab.py
system.toml ──→ qpx-ee gen verilog  ──→ qpx_<variant>.v ──┐
system.toml ──→ qpx-ee gen cheaders ──→ qpx_ee_*.h        │
system.toml ──→ qpx-ee gen dts      ──→ qpx.dtsi          │
                qpx-ee gen python   ──→ qpx_ee_qab.py     │
system.toml ──→ soc       ←───────────────────────────────┘
                    └──→ csr.json
csr.json,
qpx.dtsi    ──→ overlay  ──→ qpx.overlay ──→ zephyr ──→ zephyr.bin ──→ tftp
system.toml,
csr.json    ──→ identity ──→ identity_<i>.bin, images_<i>.json
```

- The lower half runs once per platform, in `build/sim` for the simulation
  and in `build/<board>` for a board. A board gets no preload maps.
- LiteX assigns every address. The step `overlay` runs the LiteX
  devicetree generator on `csr.json`, appends the node of `qpx.dtsi` with
  the base address, the size and the interrupt of the engine from
  `csr.json`, and shortens the memory of the kernel by the last page of
  `main_ram`.
- The kernel image is identical for all units. The identity of a unit is a
  12-byte record (the magic `QPXU`, id, MAC) that the step `identity`
  derives. The preload map `images_<i>.json` places it in the last page of
  `main_ram`. The BIOS of the unit netboots the kernel under the MAC: its
  address and the TFTP server come from DHCP, the kernel and `boot.json`
  from `build/sim/tftp`, which the step `tftp` fills. qpxd leases the
  address again.
- The identity of a board is a record at address 0 of its flash: the magic
  `QPXB`, a version, the number of its units, the CRC-32 of what follows,
  `eb_mac`, and the record of each unit of `nodes`, in the order of the
  ports.
  `qpx-build flash` writes it.
