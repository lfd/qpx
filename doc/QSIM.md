# QPX Quantum Model Protocol (QSIM)

QSIM connects the simulation of a system to its quantum backend. The
simulation is qpx-vsim (`srcs/qpx-vsim`); its part `qpxsim` receives the
pulses that the units fire and resolves each into a gate
([AWG.md](AWG.md)). The quantum backend is the service that holds the qubit
register (`srcs/qpx-qsim`). `qpxsim` is the client, and one service holds the
register of one simulated system. Each model is one binary:

| service               | register                              | noise          |
|-----------------------|---------------------------------------|----------------|
| `qpx-qsim-libquantum` | state vector (libquantum, float)      | none           |
| `qpx-qsim-qutip`      | state vector (numpy, QuTiP gates)     | per gate       |
| `qpx-qsim-stim`       | Stim tableau, Clifford gates          | per gate, time |
| `qpx-qsim-clifft`     | Clifft, near-Clifford at any angle    | per gate, time |
| `qpx-qsim-fixed`      | none, every measurement reads 1       | none           |

- Every service takes `--system <system.toml>`, falling back to
  `$QPX_SYSTEM`, and `-l <address>`, the address it listens on: `unix:<path>`
  or `tcp:<host>:<port>`, default `unix:/tmp/qpx-qsim.sock`. It reads the
  name of the system, the qubits of the layout and the edges of the coupling
  map ([CONFIG.md](CONFIG.md)).
- `qpx-qsim-qutip` takes `--depolarize`, `--damping` and `--readout`.
- `qpx-qsim-stim` takes `--depolarize1`, `--depolarize2`, `--depolarize` and
  `--readout`. Noise per time is the Pauli twirl of amplitude and phase
  damping over the idle spans of each qubit, from the `dt` lines and the
  `t1` and `t2` of the calibration. `--no-noise` disables all of it. An
  angle off a multiple of π/2 is answered `err`.
- `qpx-qsim-clifft` takes the options of `qpx-qsim-stim`. It draws each noise
  event itself and inserts the Pauli into the circuit as a gate.

`QPX_QSIM` names the service and its options for `tools/qpx-tmux`, which
starts the simulation and the service together.

## Framing

- A line is ASCII, newline-terminated and at most 256 bytes. A longer line is
  answered `err` and a close.
- Server lines begin with `ok`, `bit` or `err`.
- An angle is in radians, written as a C99 hex float (`%a`, `strtod`, Python
  `float.fromhex`).
- A qubit is its name in the layout (`d0`, `a3`).

## Operations

| direction | line             | reply                |
|-----------|------------------|----------------------|
| C -> S    | `hello`          | `ok <impl> <system>` |
| C -> S    | `seed <n>`       | `ok`                 |
| C -> S    | `reset`          | `ok`                 |
| C -> S    | `dt <ns>`        | none                 |
| C -> S    | `rx <q> <angle>` | none                 |
| C -> S    | `rz <q> <angle>` | none                 |
| C -> S    | `cz <q> <r>`     | none                 |
| C -> S    | `measure <q>`    | `bit <0\|1>`         |
| S -> C    | `err <text>`     | replaces any reply   |

```
C->S  hello
S->C  ok libquantum-1.1.1 surface17
C->S  seed 1
S->C  ok
C->S  reset
S->C  ok
C->S  dt 21324
C->S  rz d0 -0x1.921fb54442d18p-1
C->S  rx d0 0x1.921fb54442d18p+0
C->S  dt 180
C->S  cz a0 d0
C->S  dt 182
C->S  measure a0
S->C  bit 1
```

- `hello` is the first line of a session and occurs once. The reply names the
  implementation and the system the service was started on.
- `seed` seeds the randomness of the model.
- `reset` clears the register and zeroes the clock of the model.
- `dt` advances the clock of the model by nanoseconds. Lines between two
  `dt` share one instant. A model without a clock ignores the line.
- `rx` and `rz` are rotations about fixed axes.
- `cz` acts on an edge of the coupling map of the system. Any other pair is
  answered `err`.
- `measure` measures one qubit and answers its bit.
- Gates are not acknowledged. An invalid line, an unknown qubit and an
  operation the model cannot serve are answered `err`, and the service
  closes the connection after every `err`.

## The session

- A connection is a session. The state of the model is fresh on `accept` and
  dropped at end-of-file.
- The service serves one client at a time. A second connection is answered
  `err busy` and closed.
- The register is the set of qubits the layout names, and it persists across
  shots. Programs reset it actively, in the prologue that lowering generates
  ([qpx-ee/ASM.md](qpx-ee/ASM.md)).

## The client

`qpxsim` connects to the address `qsim_backend` of the system configuration
when qpx-vsim starts ([CONFIG.md](CONFIG.md)).

- After `hello` the client compares the system of the reply with its own and
  terminates the simulation on a difference. It then sends `seed` with
  `qsim_seed` of the system configuration and `reset`.
- Without a connection the client retries every 2 seconds whenever it has a
  line to send, and the simulation waits. A connection that is lost is
  replaced in the same way, with a new `hello`, `seed` and `reset`.
- A `hello` that is not answered `ok` is retried. A reply to `seed`, `reset`
  or `measure` other than the expected one terminates the simulation.
- An XY pulse is sent as `rz`, `rx`, `rz`: a rotation by the angle of the
  profile about the axis given by the phase of the profile and the phase
  frame of the channel ([AWG.md](AWG.md)).
- The client derives each `dt` from the timebase as the difference of
  rounded absolute times.
- The client emits in unit order, then channel order. The measurements of a
  capture follow the gates of its unit in the same tick.
- A tone that the layout binds to no qubit is not measured.
- `seed` on the control channel sends `seed` and `reset`
  ([QCP.md](QCP.md)).
- A blocking `measure` costs wall-clock time and no simulated ticks.
