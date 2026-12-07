# QPX Control Protocol (QCP)

QCP connects the host to the endpoints of a system over TCP. There are two
kinds of endpoint. Every unit runs `qpxd`, the endpoint of its execution
engine, on port 4223; the host connects to the port `qcp_port` of the system
configuration ([CONFIG.md](CONFIG.md)). The system has one control channel,
the endpoint named by `control` in the system configuration. `tools/qpx-ctl`
is the host-side client. The server half shared by all endpoints is
`srcs/qpx-platform/qcp`.

## Terms

- The status of an engine is HALTED, ARMED, RUN or FAULTED
  ([qpx-ee/MMIO.md](qpx-ee/MMIO.md)).
- The T=0 line is the system-wide line that defines tick 0 of the timebase
  of every unit ([ARCHITECTURE.md](ARCHITECTURE.md)).
- A shot is one execution of the program body. The instruction `shot`
  commits the 31 local bits of the state register as the result word of the
  shot ([qpx-ee/ISA.md](qpx-ee/ISA.md)).
- A unit image is the part of a `.qab` container that holds the program of
  one unit ([QAB.md](QAB.md)).
- The owner is the session that may change the state of an endpoint.

## Framing

- A line is ASCII, newline-terminated and at most 256 bytes including the
  newline. It is a keyword followed by space-separated arguments.
- Server lines begin with `ok`, `err`, `result` or `shots`.
- A keyword that takes a body states its byte count, and that many raw bytes
  follow the newline.
- A reply with its body is atomic, as is a push.
- An endpoint writes numbers in decimal and the `result` field in
  hexadecimal with an `0x` prefix.
- An endpoint reads a byte count in decimal or, with an `0x` prefix, in
  hexadecimal. It reads the arguments of `arm` in decimal, with an `0x`
  prefix in hexadecimal and with a leading `0` in octal. It reads the
  arguments of the simulation lines in decimal.
- An empty line is ignored.

## Sessions

A connection is a session. An endpoint holds at most two sessions and
answers a further connection `err EBUSY` and a close.

The role of a session is fixed when the connection is accepted. A session is
the owner if the endpoint has no owner at that moment, and an observer
otherwise. An observer stays an observer after the owner has closed; the
next connection is then the owner.

| role     | may                     |
|----------|-------------------------|
| owner    | everything              |
| observer | `hello`, `ping`, `stat` |

`hello` is the first line of every session and occurs once. Any other first
line and a second `hello` are answered `err EPROTO` and a close. The reply
names the implementation, its version, on a unit endpoint the unit, and the
role of the session:

| endpoint        | reply to `hello`                           |
|-----------------|--------------------------------------------|
| unit            | `ok qpxd <ver> unit <id> role <role>`      |
| control channel | `ok qpx <ver> role <role>`                 |

The engine continues when the owner disconnects. Shot results that the unit
drains without an owner are discarded.

## Errors

An error is `err <NAME> <text>`.

| name       | cause                                                        | closes |
|------------|--------------------------------------------------------------|--------|
| `EPROTO`   | a line before `hello`, a second `hello`, an overlong line    | yes    |
| `EMSGSIZE` | a body larger than the endpoint holds, a reply that does not | yes    |
|            | fit its buffer                                               |        |
| `ENOSYS`   | an unknown keyword                                           | no     |
| `EINVAL`   | a wrong number of arguments, an argument that does not parse | no     |
|            | or is out of range, an image that is not accepted            |        |
| `EBUSY`    | a line of the owner sent by an observer, a body while        | no     |
|            | another session sends one, an engine that is not HALTED      |        |
| `EPERM`    | `arm` while the T=0 line is not held                         | no     |
| `EIO`      | `stat` without an answer of the engine                       | no     |
| `ENOSPC`   | `inject add` with 128 faults armed                           | no     |
| `ENOMEM`   | `inject add` without memory                                  | no     |
| `ENOENT`   | `inject remove` of an unknown id                             | no     |

## The unit endpoint

| line                  | reply                                   | role     |
|-----------------------|-----------------------------------------|----------|
| `hello`               | see above                               | any      |
| `ping`                | `ok`                                    | any      |
| `stat`                | `ok` and the fields of the snapshot     | any      |
| `load <bytes>`, body  | `ok loaded <n> words`                   | owner    |
| `arm <lead> <shots>`  | `ok`                                    | owner    |
| `stop`                | `ok`                                    | owner    |
| `halt`                | `ok`                                    | owner    |
| push                  | `shots <first> <count>`, body           | to owner |
| push                  | `result` and the fields of the snapshot | to owner |

```
C->S  hello
S->C  ok qpxd 0.3 unit 1 role owner

C->S  stat
S->C  ok timebase 0 status halted fault none pc 0 pulses 0 cycles 0 \
         t0 1 result 0x0 shots 0

C->S  load 14238
      <14238 bytes of a unit image>
S->C  ok loaded 912 words

C->S  arm 100 1024
S->C  ok

S->C  shots 0 32
      <128 bytes>
S->C  shots 32 64
      <256 bytes>
      ...
S->C  shots 992 32
      <128 bytes>
S->C  result timebase 128000 status halted fault none pc 42 pulses 400 \
         cycles 1280 t0 0 result 0x5 shots 1024
```

The `\` wraps the line in this document; on the wire it is one line.

`load` carries one unit image of a `.qab` container in its body
([QAB.md](QAB.md)). The host selects the image of a unit by the unit field
of the unit image header, and the endpoint compares that field with its own
unit. The endpoint loads the chunk CODE into the program store and the chunk
UNIT_MASK into the engine ([qpx-ee/QAB.md](qpx-ee/QAB.md)); the engine stays
HALTED.

| condition                                                         | reply          |
|-------------------------------------------------------------------|----------------|
| the body exceeds the staging buffer, 16384 bytes by default       | `err EMSGSIZE` |
| the body is a container or no image, names another engine type or | `err EINVAL`   |
| another unit, or has no CODE of whole words                       |                |
| the engine is not HALTED, or CODE is empty or exceeds the         | `err EBUSY`    |
| `prog_words` instructions of the program store                    |                |

`arm` arms the loaded program at the absolute start tick `lead` for `shots`
shots. `lead` is a 32-bit number.

| condition                     | reply        |
|-------------------------------|--------------|
| `lead` or `shots` is 0        | `err EINVAL` |
| the engine is not HALTED      | `err EBUSY`  |
| the T=0 line is not held      | `err EPERM`  |

All units of a system are armed with the same `shots`
([qpx-ee/SYNC.md](qpx-ee/SYNC.md)).

`stat` reads a snapshot of the engine:

| field      | meaning                                                         |
|------------|-----------------------------------------------------------------|
| `timebase` | the timebase of the unit; while the T=0 line is held, the tick  |
|            | at which the line was asserted                                  |
| `status`   | `halted`, `armed`, `run`, `faulted`                             |
| `fault`    | `none`, `underrun`, `badopcode`, `wrdenied`, `notready`,        |
|            | `overflow`, `busy`                                              |
| `pc`       | the stop pc                                                     |
| `pulses`   | pulses fired                                                    |
| `cycles`   | run cycles                                                      |
| `t0`       | the sampled T=0 line, `0` or `1`                                |
| `result`   | the result word of the last committed shot, in hexadecimal; 0   |
|            | after `arm` and for a program that commits no shot              |
| `shots`    | shots committed                                                 |

The fields are named, and a reader ignores the names it does not know.

`shots` streams the result words as the unit drains them from the result
queue of the engine ([qpx-ee/MMIO.md](qpx-ee/MMIO.md)). `first` is the index
of the first shot of the body, and `count` 32-bit little-endian words follow,
at most 256 per push. Pushes arrive in shot order and are contiguous. Results
are not retained. An owner that stops reading ends the run with the OVERFLOW
fault, reported in `result`.

`result` carries the fields of `stat`. It is pushed to the owner when a run
ends, after the last `shots` push, and marks the end of the stream.

`stop` forces the engine to HALTED: a software stop and the fault
acknowledge. It is accepted while the engine runs.

`halt` shuts the unit down. The endpoint replies, closes the write half of
the connection and halts the unit; in simulation this ends the simulator
process. End-of-file after the reply is success.

## The control channel

In the simulation qpx-vsim (`srcs/qpx-vsim`) the endpoint of the control
channel is the `qpx` module, the part of qpx-vsim that connects all units.
Two of its parts are addressed here: the hub part, which drives the T=0
line, and `qpxsim`, which stands behind the channels of all units and holds
the connection to the quantum backend ([AWG.md](AWG.md),
[QSIM.md](QSIM.md)).

| line                                | reply                    | role  |
|-------------------------------------|--------------------------|-------|
| `hello`                             | see above                | any   |
| `ping`                              | `ok`                     | any   |
| `hold`                              | `ok`                     | owner |
| `go`                                | `ok`                     | owner |
| `load <bytes> [i,j,...]`, body      | `ok`                     | owner |
| `seed <n>`                          | `ok`                     | owner |
| `inject add <at> <qubit> <X\|Y\|Z>` | `ok <id>`                | owner |
| `inject list`                       | `ok <bytes>`, body       | owner |
| `inject remove [<id>\|A\|D]`        | `ok`                     | owner |

### The T=0 line

`hold` asserts the T=0 line and `go` releases it. While the line is held,
the timebase of every unit is held at 0 and the snapshot reports the tick at
which the line was asserted; after the release all timebases count from 0
([ARCHITECTURE.md](ARCHITECTURE.md), [qpx-ee/MMIO.md](qpx-ee/MMIO.md)).
Arming requires the line to be held, and an armed engine starts at its lead
after the release.

### The simulation lines

`load` hands `qpxsim` a container and the units the host loads from it.
`qpxsim` installs the unit images of those units, or of all units without a
list, and the decoder maps of the container ([AWG.md](AWG.md),
[CONFIG.md](CONFIG.md)). The body is limited as on a unit endpoint.

`seed` seeds the quantum backend and clears its register.

`inject add` arms a Pauli fault on a qubit of the register. `<qubit>` is the
index of the qubit in the register, the position of its name in the natural
order of the layout ([CONFIG.md](CONFIG.md)). `<at>` names the place:

| `<at>`       | place                                                              |
|--------------|--------------------------------------------------------------------|
| `<tick>`     | that tick of the timebase, before the pulses of the tick           |
| `@<r>`       | the completion of round `r` of the decoder, in every shot          |
| `@<r>+<off>` | `off` ticks after the completion of round `r`, in every shot       |
| `@*`         | the completion of every round                                      |
| `@*+<off>`   | `off` ticks after the completion of every round                    |

Rounds count from 1. A fault at a tick is an absolute fault with the id
`A<n>`, a fault at a round a decoder fault with the id `D<n>`; the reply
carries the id. At most 128 faults are armed.

`inject list` answers `ok <bytes>` and a body with one line per fault,
`A<n> <tick> <name> <pauli>` or `D<n> <at> <name> <pauli>`. `<name>` is the
name of the qubit, and `<at>` is printed without `+<off>` for an offset
of 0.

`inject remove` takes an id for one fault, the letter `A` or `D` for all
faults of that kind, or nothing for all faults.

The faults stay armed across runs and across `seed`. The absolute faults are
bound to a run when `hold` asserts the T=0 line, and a change during a run
applies to the next. The decoder faults are evaluated as each round
completes. A decoder fault that is pending when the next shot begins is
dropped with a message.

## The host

`qpx-ctl` addresses one unit, all units, the T=0 line or the simulation:

```
qpx-ctl unit <id> <op> [arg]
qpx-ctl system <op> [arg]
qpx-ctl hub hold|go
qpx-ctl sim reseed [seed]
qpx-ctl sim inject add <at> <qubit> <X|Y|Z>
qpx-ctl sim inject list
qpx-ctl sim inject remove [<id>|A|D]
```

`<op>` is `ping`, `id`, `stat`, `load <qab>`, `arm [lead]`, `stop`, `halt`,
`run <qab>` or `wait_online`. `ping`, `id`, `stat` and `wait_online` accept
the observer role; the other operations retry the connection until the
session is the owner. `sim inject add` takes the name of a qubit and sends
its index. `sim reseed` without an argument sends `qsim_seed` of the system
configuration.

`run` performs a run of the addressed units:

1. `hold` on the control channel
2. in a simulated system, `load` of the whole container with the list of
   the addressed units on the control channel
3. on every unit `stop`, `load` of its unit image, and `arm` with the lead
   10000 and the shot count of `--shots`
4. `go` on the control channel
5. on every unit `stat`, alternating with a wait for the `result` push,
   until the engine has stopped

A unit image carries a UNITTEST chunk with the expected stop pc, pulses,
cycles and fault of a single shot ([QAB.md](QAB.md)). `run` with one shot
compares the snapshot of every unit against it. A batch (`--shots N`) is
reported as a histogram of the result words. `system run` also compares the
`cycles` of the units that ran.

```
qpx-ctl sim reseed                     the qsim_seed of the system
qpx-ctl sim reseed 7
qpx-ctl sim inject add 12800 d4 X      answers the id of the fault, A0
qpx-ctl sim inject add @3+50 d4 X      50 ticks past round 3, D0
qpx-ctl sim inject add @* d7 Z         at the completion of every round
qpx-ctl sim inject list
qpx-ctl sim inject remove D0           one fault
qpx-ctl sim inject remove D            all decoder faults
```
