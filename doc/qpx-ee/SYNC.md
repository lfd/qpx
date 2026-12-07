# QPX-EE Cross-Unit Control Flow and Synchronization

n units that are phase-locked and execute static schedules are implicitly
synchronized: a running program involves no handshake and no runtime
negotiation. This document states the preconditions of that property, the
state-register model, the rules that preserve the property under
data-dependent control flow, the barrier, and the grid rendezvous as the
fork-join solution. [ISA.md](ISA.md) describes the encoding of the same
mechanisms (`setb`, `sel`, the sreg names), [MMIO.md](MMIO.md) the arm
protocol.

---

## 1. Preconditions of implicit synchronization

The property holds for steady-state execution of the schedule under four
preconditions:

- Time establishment is a one-time, explicit synchronization step. All
  units share one physical, phase-locked clock. They are armed with the
  same start tick T0 while the common T=0 line holds every timebase at 0,
  and they start counting on the same edge when the line is released
  ([MMIO.md](MMIO.md)). This corresponds to TTP/TTA: the static schedule
  does not remove clock synchronization but makes it the single
  foundational service. The step is one-time only because the clock is
  physically shared.
- Cross-unit data relies on latency bounds instead of a handshake. Two
  latencies are system configuration ([../CONFIG.md](../CONFIG.md)): the
  readout latency `d_ro`, after which a measurement result is valid, and
  the publish latency D_pub (config key `d_pub`), after which a write to
  global state is readable. A program places every consumer at or after
  these deadlines.
- Visibility is scheduled, not arrival-ordered. A write to global state
  becomes readable on every unit, the writer included, on the same tick.
  Two units that read the same global bit at the same tick read the same
  value. Without this, predicated control flow diverges.
- Faults are outside the schedule. A fault stops the unit on which it
  occurs, and the other units continue.

## 2. The state register: local bits, global segments, the selector

State-bit semantics are software-defined. A bit is a one-bit condition
register with no hardwired meaning: the program allocates bits, assigns
meaning, and reuses them across program phases. Bit numbers are not bound
to qubits.

Each unit's state register (sreg) consists of `z`, 31 local bits and 32
global bits per segment ([ISA.md](ISA.md)):

- `z`: the hardwired zero (id 0), which makes an instruction
  unconditional.
- `l0-l30`: private local bits. `set`/`clear`, `mov` and `readback` write
  them. A local write is readable one tick later and is never distributed.
  Unit 0's `l5` and unit 1's `l5` are different bits.
- `g0-g30`, `gs`: one global segment per node, a system-wide namespace
  segmented by ownership. Unit i writes segment i only. The selector, set
  by `sel` and reset to the unit's own id at arm, names the segment that
  the `g` references of an instruction denote. A write is legal only when
  the selector equals the writer's own id and raises the WRDENIED fault
  otherwise, so cross-unit write races cannot be expressed. The segment's
  top bit is `gs`, the protocol sync bit, outside the `gN` namespace.

Results are local-only: `readback` writes a measurement result into the
local bit that the instruction names. A result is published by a `mov` to
an own global bit.

Write-is-publish. There is no publish instruction. A write to an own `g`
bit changes the unit's segment. State mirroring delivers every segment to
every unit: each unit holds a local view of every segment, its own
included, and the link delays every segment by D_pub for every unit. A
write at tick T is readable in every local view from tick T + D_pub, on
the writer at the same tick as elsewhere. Every read is a local read of a
local bit or of a local view. The schedule fixes the visibility of a
write, not the latency of a read.

Spin loops on different units whose read ticks are congruent modulo the
spin period are called congruent spins. Because the writer has no earlier
view of its own write, congruent spins on one bit exit on the same tick.

The simulation contains two links with this contract: `IdealLink`
(`srcs/qpx-ee/scala/src/main/scala/qpx/Link.scala`) in the engine test benches
and the `qpxlink` module (`srcs/qpx-vsim/qpxlink.c`) in the system
simulation. Both are a fixed delay, and both require D_pub of at least 2.

Consequences:

- Not every state change is distributed. Local bits do not use the link,
  and their deadline is `d_ro` alone, so a loop on a local herald closes
  faster than a loop on a published bit. Every global write is a scheduled
  instruction, so the link traffic is statically enumerable.
- A pulse predicate names local bits only ([ISA.md](ISA.md)). A pulse is
  predicated on a global bit by staging: one `mov` copies the bit from the
  local view into a local bit at a scheduled tick.
- The selector is statically known at every global reference: `sel` is
  never predicated, and control-flow merges whose predecessors disagree
  require a `sel` at the merge ([ISA.md](ISA.md)). The assembler does not
  check these rules; a write under a foreign selector raises WRDENIED at
  run time.
- Arming clears the state register, the unit's own segment included
  ([MMIO.md](MMIO.md)).

The global space grows with the system (n × 32 bits), and every unit holds
a local view of every segment.

## 3. Data-dependent duration: lockstep control flow

A repeat-until-success loop makes the absolute tick of everything after it
unknown at compile time. The resolution is that the system executes one
control-flow graph: every unit runs the same branch skeleton, firing its
own pulses (or none) at the leaves. Units remain in lockstep for any trip
count because they take the same decisions at the same ticks. Three rules
make this sound:

1. Shared branches condition only on global bits, read from the local
   views, never on a local bit.
2. Visibility at the deadline tick: all units read the branch bit at the
   same tick, at or after the tick at which its write is readable.
3. Branch congruence: the branch ticks and loop periods match across
   units. Strictly only the branches must align in time; emitting an
   instruction-identical skeleton (nops for remote actions) is the simplest
   discipline.

The cost: every unit spins through every system-wide loop, and D_pub of
the branch bit sets the loop's minimum period for the whole system.

## 4. Combined predicates and the barrier

Under the reserved selectors a global read combines a bit across units:
`sel all` returns the AND, `sel any` the OR, of that bit across the local
views of the units in `UNIT_MASK`. A unit outside the mask is neutral: it
contributes 1 under `sel all` and 0 under `sel any`. The mask is the
participant set from the `.meta` section of the program
([ASM.md](ASM.md): a unit participates iff it is active), which the loader
writes to the `UNIT_MASK` register ([MMIO.md](MMIO.md)). One branch then
tests all units or any unit, for any global bit. The combiners are local
logic over the local views and inherit D_pub and the determinism of the
state register.

The two-phase barrier builds on the combiners. It is the synchronization
primitive for every condition of the form "all units done". The `barrier`
demo (`configs/demo/demos/qas/barrier.qas`) is its executable form, here
unit 0:

```
    10 pulse 0 1          # the unit's work, here one pulse
    2  set gs             # arrive: the write is the publish
    2  sel all
w1: 20 brz gs w1          # until all arrived
    4  sel 0              # the clear writes the unit's own segment
    2  clear gs           # depart
    2  sel any
w2: 20 brnz gs w2         # until all departed
done:
    8  halt
```

The first spin exits when the AND of all `gs` bits is 1, the second when
their OR is 0. Two phases are required. With the arrive-wait alone, a fast
unit can reach the next barrier while the stale flag of a slower unit is
set, and pass it spuriously. The depart-wait guarantees that every flag is
cleared before any unit sets one again, so one `gs` bit serves unbounded
repetitions without epoch bookkeeping.

The joint exit is exact under the grid discipline: the last write is
readable everywhere at one tick, and when every unit samples the combined
view at ticks congruent mod the spin period P, with D_pub a multiple of P,
all units run the same check at the same tick against the same view, so
all exits occur on one tick. Early units spin longer. In the demo unit 1
arrives 60 ticks late, the spin period is 20, D_pub is 100, and both units
halt after the same 290 cycles.

Lowering generates the barrier at two places of a program with more than
one active unit ([ASM.md](ASM.md)). The first is the stop: the program
ends in a barrier, so the halt of the system is joint. The second is the
shot boundary: the entry barrier is inside the shot loop, so a batch
realigns the system to its slowest unit once per shot and the units do not
drift apart over the batch. The shot count of the arm is therefore a
system-wide parameter: a unit with a smaller count leaves the loop early
and does not arrive again, and the remaining units spin at the entry
barrier. The `shots` demo (`configs/demo/demos/qas/shots.qas`) is the
executable form: the body is 60 ticks longer on one unit and each shot
absorbs the difference. The system test
(`srcs/qpx-ee/scala/src/main/scala/qpx/sim/SystemSim.scala`) arms it with three
shots and asserts that each unit commits three results and that both units
halt after the same number of cycles.

A fault bypasses the protocol. The faulted unit does not arrive, and the
other units spin at the next barrier. The host's run waits for every unit
until its timeout and then fails; the `stop` that precedes the next load
halts the spinning units ([../QCP.md](../QCP.md)).

## 5. Fork-join: the grid rendezvous

Two regions with independently data-dependent durations, then a
cross-region gate: region A loops on q0,q1 (unit 0), region B loops on
q2,q6 (unit 1), and a cz(q1,q2) joins them across the unit boundary. The
circuit consists of two heralded state preparations and the join. B is one
gate longer than A, so the natural periods differ:

```qasm
OPENQASM 3;
include "stdgates.inc";
qubit[7] q;
bit a = 1;
bit b = 1;

while (a) {              // region A on unit 0: herald a pair on q0,q1
    h q[1];
    cx q[1], q[0];
    a = measure q[1];    // 0 = success
}
while (b) {              // region B on unit 1: same on q2,q6, one gate longer
    h q[6];
    cx q[6], q[2];
    x q[2];
    b = measure q[6];
}
cz q[1], q[2];           // the join, crossing the unit boundary
```

The QASM is textually sequential but the loops are data-independent, and
the program runs them concurrently. The rendezvous has no single
control-flow graph. Each unit runs its own loop, unpredicated, at its
natural period, under one contract:

1. every loop period is a multiple of a global grid period p,
2. every region entry is grid-aligned,
3. D_pub is a multiple of p.

Under the contract, exit_tick = entry_tick + n·period keeps every loop exit
on the grid for any trip count: the units may diverge arbitrarily in the
instructions they execute, while every cross-unit interaction remains on
the same absolute grid, independent of data. A flag written on the grid is
readable on the grid, because D_pub is a multiple of p.

The heralds are local, so the loop deadline is `d_ro` alone. A held
instruction (a branch, a `set`, a `readback`) is followed by a lead-in,
the delay that dispatch requires before the next schedule point
([ISA.md](ISA.md)); the lead-in is part of the period. Each loop executes
its body before the first test of its herald, which corresponds to the
initial value 1 of `a` and `b`.

The join is an idiom, not a mechanism: each region sets its own done flag
(`set g0`, the write being the publish), then spins on both flags, its own
included: first unit 0's, then unit 1's, in two sequential spin loops of
period p. The spin code is textually identical on both units, and every
read tick lies on one common grid phase, so both units leave the second
spin on the same tick, the first on-grid read at or after the tick at
which the later flag is readable. The join therefore follows the end of
the later region by at most D_pub plus one grid period. A spin on the
other unit's flag alone is incorrect: the two flags become readable at
different ticks, and the early finisher exits at a tick that the late one
does not share. The spin bodies carry dynamical-decoupling echoes on the
waiting unit's qubits, so the wait is a scheduled operation and not idle
time.

The `rendezvous` demo (`configs/demo/demos/qgs/rendezvous.qgs`) is the
executable form, a gate schedule ([ASM.md](ASM.md)) with p = 20. `l1` is
the unit's herald and `g0` its published done flag. An H is
`Z(90) · X90 · Z(90)` and takes three ticks, and `cx a,b` is
`h(b) · cz(a,b) · h(b)`. The period of region A is 200 ticks and that of
region B 220:

```
.unit 0 qpx-ee
aloop:
    8   rz    q1.xy deg 90       # h q1, bundled with cx's first h on q0
    0   rz    q0.xy deg 90
    1   pulse q1.xy x90
    0   pulse q0.xy x90
    1   rz    q1.xy deg 90
    0   rz    q0.xy deg 90
    20  pulse q0.q1 cz       # their coupler, u0.ch2
    40  rz    q0.xy deg 90       # cx's second h on q0
    1   pulse q0.xy x90
    1   rz    q0.xy deg 90
    20  probe q1             # readout tone comb
    0   measure q1           # arm the capture
    104 readback q1 l1 result # past d_ro; natural period 200 = 10p
    4   brnz l1 aloop
    4   set g0               # A done: the write is the publish
waita:
    0   sel 0
    8   pulse q1.xy echo     # the wait is DD, not idle
    0   pulse q0.xy echo
    12  brz g0 waita         # A's flag, in the unit's own segment
waitb:
    0   sel 1
    8   pulse q1.xy echo
    0   pulse q0.xy echo
    12  brz g0 waitb         # B's flag
    8   pulse q1.q2 cz       # the join: the boundary coupler, u0.ch3
.end

.unit 1 qpx-ee
bloop:
    8   rz    q6.xy deg 90       # h q6, bundled with cx's first h on q2
    0   rz    q2.xy deg 90
    1   pulse q6.xy x90
    0   pulse q2.xy x90
    1   rz    q6.xy deg 90
    0   rz    q2.xy deg 90
    20  pulse 2 1            # cz, region B's local gate
    40  rz    q2.xy deg 90       # cx's second h on q2
    1   pulse q2.xy x90
    1   rz    q2.xy deg 90
    20  pulse q2.xy x180     # x q2
    20  probe q6             # readout tone comb
    0   measure q6           # arm the capture
    104 readback q6 l1 result # past d_ro; natural period 220 = 11p
    4   brnz l1 bloop
    4   set g0               # B done
waita:
    0   sel 0
    8   pulse q6.xy echo
    0   pulse q2.xy echo
    12  brz g0 waita
waitb:
    0   sel 1
    8   pulse q6.xy echo
    0   pulse q2.xy echo
    12  brz g0 waitb
    8   pulse 3 1            # join cz(q1,q2): the far side waits
.end
```

The wait blocks are textually identical on both units, each unit's own
flag and the other's are both `g0` under the respective selector, and the
`sel` at each spin head satisfies the merge rule. After the common
fall-through tick both units execute the same 8-tick tail, so the join's
two pulses fire on one tick without runtime negotiation.

Lowering adds the reset, the barriers, the `shot` and the halt to the
listing ([ASM.md](ASM.md)). The system test
(`srcs/qpx-ee/scala/src/main/scala/qpx/sim/SystemSim.scala`) runs the lowered
program on two units with D_pub = 100 and scripted heralds, three rounds
in region A and four in region B. It asserts that each unit fires exactly
one join pulse and that both join pulses fire on the same tick.

The structure corresponds to the TTP cluster cycle and the BSP superstep:
independent computation between statically known synchronization points,
with the grid in the role of the cluster cycle.
