# SPDX-License-Identifier: GPL-2.0-only
"""QCP, the control protocol of an endpoint; a connection is a session."""

import socket
import struct
import time
from collections import namedtuple
from concurrent.futures import ThreadPoolExecutor
from contextlib import contextmanager

from qpx.lib import Histogram, LiveRun, Stopwatch, note, read_system, say

# The wire's fault names by the code a .qab's UNITTEST section stores.
FAULT_NAME = {0: "none", 1: "underrun", 2: "badopcode", 3: "wrdenied",
              4: "notready", 5: "overflow", 6: "busy"}

# Seconds a run-done push is waited for before a stat poll takes over.
PUSH_WAIT = 2.0

# Seconds of silence that end a stream; the simulation stretches a unit's tick.
STREAM_WAIT = 30.0

# Seconds between two samples of a watched run.
WATCH_S = 0.5

SIM_TIMEOUT = 2.0

# Seconds one reply of stop, load or arm is waited for.
CTRL_TIMEOUT = 30.0

# Seconds a run is waited for, per attempt and per shot.
RUN_TIMEOUT = 120.0

# The least patience of a connect, which retries a cold port, ARP or boot.
CONNECT_WAIT = 20.0
RETRY_S = 0.3

# Default ARM lead in ticks; the unit rejects 0.
ARM_LEAD = 10000

# Stands for every unit of the system where one unit's id is expected.
ALL_UNITS = -1


class Stat(namedtuple("Stat", "timebase status fault pc pulses cycles t0 "
                             "result shots")):
    """One engine snapshot."""

    __slots__ = ()

    @property
    def stopped(self):
        return self.status in ("halted", "faulted")

    @property
    def held(self):
        return bool(self.t0)

    def against(self, expected):
        """Where a run disagrees with its .qab's declarations; [] is a pass."""
        fails = []
        if "fault" in expected:
            want = FAULT_NAME.get(expected["fault"], expected["fault"])
            if self.fault != want:
                fails.append(f"fault {self.fault}, expected {want}")
        elif self.status == "faulted":
            fails.append(f"faulted: {self.fault}")
        for key, got in (("stop_pc", self.pc), ("pulses", self.pulses),
                         ("cycles", self.cycles)):
            if key in expected and expected[key] != got:
                fails.append(f"{key} {got}, expected {expected[key]}")
        return fails


def fields(args):
    """A line's trailing name/value pairs as a mapping."""
    return dict(zip(args[0::2], args[1::2]))


def as_stat(args):
    """The Stat a line's fields spell, or None for a malformed line."""
    f = fields(args)
    try:
        return Stat(timebase=int(f["timebase"], 0), status=f["status"],
                    fault=f["fault"], pc=int(f["pc"], 0),
                    pulses=int(f["pulses"], 0), cycles=int(f["cycles"], 0),
                    t0=int(f["t0"], 0), result=int(f["result"], 0),
                    shots=int(f["shots"], 0))
    except (KeyError, ValueError):
        return None


class Reply:
    """One answer line: the verdict, an error's errno name, the rest."""

    def __init__(self, line):
        t = line.split()
        self.line = line
        self.ok = bool(t) and t[0] == "ok"
        self.err = t[1] if not self.ok and len(t) > 1 else None
        self.args = t[1:] if self.ok else t[2:]


class Qcp:
    """A session with one endpoint: answers in order, shots into `words`."""

    def __init__(self, sock, host, timeout):
        self.sock = sock
        self.host = host
        self.buf = b""
        self.pushed = []
        self.words = []
        self.done = False
        self.dead = None
        self.committed = None
        self.unit = None
        self.impl = None
        self.version = None
        self.role = None
        self.pad = 0
        self.sock.settimeout(timeout)

    @property
    def name(self):
        """The endpoint in a message: a unit by id, any other by impl."""
        if self.unit is not None:
            return f"unit {self.unit} at {self.host}"
        return f"{self.impl or 'endpoint'} at {self.host}"

    @property
    def who(self):
        """The name padded to the width the sessions share."""
        return self.name.ljust(self.pad)

    def close(self):
        try:
            self.sock.close()
        except OSError:
            pass

    def alive(self, what):
        """Whether the session is usable; a dead one says `what` fails."""
        if self.dead is None:
            return True
        say(f"{self.who}  {what}: the session is dead ({self.dead})")
        return False

    @contextmanager
    def brief(self, timeout):
        """Set the timeout for one exchange and put the session's own back."""
        saved = self.sock.gettimeout()
        self.sock.settimeout(timeout)
        try:
            yield
        finally:
            self.sock.settimeout(saved)

    def recv_line(self):
        while b"\n" not in self.buf:
            more = self.sock.recv(4096)
            if not more:
                return None
            self.buf += more
        line, self.buf = self.buf.split(b"\n", 1)
        return line.decode(errors="replace")

    def recv_body(self, n):
        while len(self.buf) < n:
            more = self.sock.recv(65536)
            if not more:
                return None
            self.buf += more
        out, self.buf = self.buf[:n], self.buf[n:]
        return out

    def absorb(self, line):
        """Take a shots or result push; False for an answer."""
        if line.startswith("result"):
            st = as_stat(line.split()[1:])
            if st is None:
                say(f"{self.who}  malformed result push: {line!r}")
                return True
            self.pushed.append(st)
            self.committed = st.shots
            self.done = True
            return True
        if line.startswith("shots"):
            t = line.split()
            try:
                first, count = int(t[1]), int(t[2])
            except (IndexError, ValueError):
                return True
            try:
                with self.brief(STREAM_WAIT):
                    raw = self.recv_body(count * 4)
            except OSError:
                raw = None
            if raw is None:
                self.dead = "the stream stopped mid-push"
                say(f"{self.who}  {self.dead}")
                return True
            if first != len(self.words):
                say(f"{self.who}  stream hole: expected shot "
                    f"{len(self.words)}, got {first}")
            self.words.extend(struct.unpack(f"<{count}I", raw))
            return True
        return False

    def ready(self):
        """Whether the buffer holds a whole message, a push's body included."""
        if b"\n" not in self.buf:
            return False
        line, rest = self.buf.split(b"\n", 1)
        t = line.split()
        if not t or t[0] != b"shots":
            return True
        try:
            return len(rest) >= int(t[2]) * 4
        except (IndexError, ValueError):
            return True

    def pump(self):
        """Absorb what has arrived, without waiting; owner thread only."""
        if self.dead is not None:
            return
        saved = self.sock.gettimeout()
        self.sock.setblocking(False)
        try:
            while True:
                more = self.sock.recv(65536)
                if not more:
                    break
                self.buf += more
        except (BlockingIOError, TimeoutError, socket.timeout):
            pass
        except OSError:
            return
        finally:
            self.sock.settimeout(saved)
        while self.ready():
            line, self.buf = self.buf.split(b"\n", 1)
            self.absorb(line.decode(errors="replace"))

    def answer(self):
        """The next line that is an answer, pushes put aside."""
        while True:
            line = self.recv_line()
            if line is None:
                return None
            ret = self.absorb(line)
            if self.dead is not None:
                return None
            if ret:
                continue
            return Reply(line)

    def ask(self, line, body=b""):
        """One line out, one answer back; an unanswered session is dead."""
        op = line.split()[0]
        ret = self.alive(op)
        if not ret:
            return None
        try:
            self.sock.sendall(line.encode() + b"\n" + body)
            return self.answer()
        except (TimeoutError, socket.timeout):
            self.dead = f"{op} was not answered"
            say(f"{self.who}  {op}: no answer")
            return None
        except OSError as err:
            self.dead = f"{op}: {err}"
            say(f"{self.who}  {op}: {err}")
            return None

    def ok(self, reply, what):
        """Whether the reply is an ok; a refusal is said here."""
        if reply is None:
            return False
        if not reply.ok:
            detail = " ".join([reply.err or "?"] + reply.args)
            say(f"{self.who}  {what}: {detail}")
            return False
        return True

    def did(self, line, body=b""):
        """An operation with nothing to report back."""
        reply = self.ask(line, body)
        return self.ok(reply, line.split()[0])

    def ping(self):
        return self.did("ping")

    def halt(self):
        return self.did("halt")

    def stop(self):
        return self.did("stop")

    def load(self, data, units=None):
        line = f"load {len(data)}"
        if units is not None:
            line += " " + ",".join(str(u) for u in sorted(units))
        return self.did(line, data)

    def arm(self, lead, shots):
        """Arm a new run and drop the stream of the one before."""
        ret = self.did(f"arm {lead} {shots}")
        if ret:
            self.words = []
            self.done = False
            self.committed = None
        return ret

    def hold(self):
        return self.did("hold")

    def go(self):
        return self.did("go")

    def seed(self, n):
        return self.did(f"seed {n}")

    def inject_add(self, tick, qubit, pauli):
        """The id the fault got (an opaque name like A3), or None."""
        reply = self.ask(f"inject add {tick} {qubit} {pauli}")
        ret = self.ok(reply, "inject add")
        if not ret:
            return None
        try:
            return reply.args[0]
        except IndexError:
            say(f"{self.who}  inject add: no id in the answer")
            return None

    def inject_list(self):
        """The armed faults, one text line each, or None."""
        reply = self.ask("inject list")
        ret = self.ok(reply, "inject list")
        if not ret:
            return None
        try:
            n = int(reply.args[0], 0)
        except (IndexError, ValueError):
            say(f"{self.who}  inject list: no length")
            return None
        try:
            raw = self.recv_body(n)
        except OSError:
            raw = None
        if raw is None:
            self.dead = "inject list: the body stopped short"
            say(f"{self.who}  {self.dead}")
            return None
        return raw.decode(errors="replace").splitlines()

    def inject_remove(self, fid=None):
        """One fault by id, or all of them."""
        if fid is None:
            return self.did("inject remove")
        return self.did(f"inject remove {fid}")

    def stat(self):
        reply = self.ask("stat")
        ret = self.ok(reply, "stat")
        if not ret:
            return None
        st = as_stat(reply.args)
        if st is None:
            say(f"{self.who}  stat: malformed answer: {reply.line!r}")
        return st

    def shots(self):
        """The run's words once its result has arrived, or None."""
        deadline = time.monotonic() + STREAM_WAIT
        have = len(self.words)
        while not self.done:
            ret = self.alive("shots")
            if not ret:
                return None
            left = deadline - time.monotonic()
            if left <= 0:
                say(f"{self.who}  the stream went quiet at "
                    f"{len(self.words)} word(s)")
                return None
            with self.brief(left):
                try:
                    line = self.recv_line()
                except (TimeoutError, socket.timeout):
                    continue
                except OSError:
                    return None
            if line is None:
                return None
            self.absorb(line)
            if len(self.words) != have:
                have = len(self.words)
                deadline = time.monotonic() + STREAM_WAIT
        if self.committed is not None and len(self.words) != self.committed:
            say(f"{self.who}  stream carried {len(self.words)} of "
                f"{self.committed} committed shot(s)")
        return list(self.words)

    def wait_result(self, deadline):
        """The run-done push, or None if it does not arrive in time."""
        if self.pushed:
            return self.pushed.pop(0)
        if self.dead is not None:
            return None
        left = deadline - time.monotonic()
        if left <= 0:
            return None
        with self.brief(min(PUSH_WAIT, left)):
            try:
                line = self.recv_line()
            except (TimeoutError, socket.timeout):
                return None
            except OSError:
                return None
        if line is None:
            return None
        self.absorb(line)
        self.pump()
        return self.pushed.pop(0) if self.pushed else None

    def poll_stopped(self, deadline):
        """The stopped engine's Stat, pushed or polled, or None."""
        while time.monotonic() < deadline:
            st = self.stat()
            if st is None:
                return None
            if st.stopped:
                return st
            got = self.wait_result(deadline)
            if got is not None:
                return got
        say(f"{self.who}  did not stop in time")
        return None


def _greet(host, port, timeout, expected, want_owner):
    """One attempt: (Qcp, None, False) or (None, why, no retry helps)."""
    try:
        sock = socket.create_connection((host, port), timeout=timeout)
    except OSError as err:
        return None, f"no connection ({err})", False

    s = Qcp(sock, host, timeout)
    reply = s.ask("hello")
    if reply is None:
        s.close()
        return None, "hello was not answered", False
    if not reply.ok:
        s.close()
        return None, "hello refused: " + " ".join([reply.err or "?"] + reply.args), False
    if len(reply.args) < 2:
        s.close()
        return None, f"hello answered with {reply.line!r}", False

    s.impl, s.version = reply.args[0], reply.args[1]
    named = fields(reply.args[2:])
    s.role = named.get("role")
    if "unit" in named:
        try:
            s.unit = int(named["unit"], 0)
        except ValueError:
            s.unit = None

    if expected is not None and s.unit != expected:
        s.close()
        return None, f"answered as unit {s.unit}, expected {expected}", True
    if want_owner and s.role != "owner":
        s.close()
        return None, "owned by another session", False
    return s, None, False


def connect(host, port, timeout=2.0, expected=None, wait=0.0,
            want_owner=True):
    """Open a session; retries for max(wait, CONNECT_WAIT) seconds."""
    deadline = time.monotonic() + max(wait, CONNECT_WAIT)

    while True:
        s, why, hard = _greet(host, port, timeout, expected, want_owner)
        if s is not None:
            return s
        if hard or time.monotonic() >= deadline:
            say(f"{host}:{port}: {why}")
            return None
        time.sleep(RETRY_S)


def _fan(fn, items):
    """fn over every item at once, results in order."""
    items = list(items)
    if len(items) < 2:
        return [fn(i) for i in items]
    with ThreadPoolExecutor(len(items)) as ex:
        return list(ex.map(fn, items))


class System:
    """A command's sessions; `units` is an id, ALL_UNITS or None."""

    def __init__(self, cfg, units=None, control=False,
                 timeout=2.0, patience=0.0, want_owner=True):
        self.cfg = cfg
        self.err = 0
        self.units = []
        self.ctl = None
        # Whether a container must cover exactly the units of this system.
        self.whole = units == ALL_UNITS

        targets = self._targets(units)
        if targets is None:
            self.err = 2
            return

        jobs = [(i, h, cfg.qcp_port, e, patience)
                for i, (h, e) in enumerate(targets)]
        if control:
            jobs.append(("ctl", *cfg.control, None, 0.0))

        t0 = time.monotonic()
        got = _fan(lambda j: (connect(j[1], j[2], timeout, j[3], j[4],
                                      want_owner),
                              time.monotonic()), jobs)
        by = dict(zip([j[0] for j in jobs], (s for s, _ in got)))
        self.units = [by[i] for i in range(len(targets))]
        self.ctl = by.get("ctl")

        live = [s for s in by.values() if s is not None]
        if len(live) != len(by):
            self.err = 1
        pad = max((len(s.name) for s in live), default=0)
        for s in live:
            s.pad = pad
        for s, at in sorted(got, key=lambda g: g[1]):
            if s is not None:
                note(f"{s.who}  connected in {at - t0:.2f}s", at)

    @classmethod
    def from_config(cls, f_system, **kw):
        return cls(read_system(f_system), **kw)

    def _targets(self, units):
        """The (address, id) pairs `units` names; None for an unknown unit."""
        if units is None:
            return []
        if units == ALL_UNITS:
            return [(u.ip, u.id) for u in self.cfg.units]
        for u in self.cfg.units:
            if u.id == units:
                return [(u.ip, units)]
        have = ", ".join(str(u.id) for u in self.cfg.units)
        say(f"unit {units} is not in the system (have: {have or 'none'})")
        return None

    def each(self, fn):
        """fn against every unit at once; results in system order."""
        return _fan(fn, self.units)

    def covers(self, qab):
        """Whether the container holds an image for every targeted unit."""
        for unit in self.units:
            image = qab.for_unit(unit.unit)
            if image is None:
                return False
        if not self.whole:
            return True
        have = {u.unit for u in self.units}
        for image in qab.images:
            if image.unit not in have:
                say(f"{qab.f_qab}: unit {image.unit} is not in the system")
                return False
        return True

    def load_one(self, unit, qab):
        """This unit's share of the container."""
        image = qab.for_unit(unit.unit)
        note(f"{unit.who}  loading {qab.name}, {len(image)} bytes ...")

        sw = Stopwatch()
        ret = unit.load(image.data)
        if not ret:
            say(f"{unit.who}  no load after {sw}")
            return False
        note(f"{unit.who}  loaded in {sw}")
        return True

    def load_sim(self, qab):
        """The whole container to the simulation; True without one."""
        if self.sim is None:
            return True
        units = [u.unit for u in self.units]
        sw = Stopwatch()
        with self.sim.brief(SIM_TIMEOUT):
            ret = self.sim.load(qab.data, units)
        if not ret:
            say("sim: load refused, the units stay as they are")
            return False
        note(f"sim: {qab.name} loaded in {sw}")
        return True

    def load(self, qab):
        """Every targeted unit its share of the container, at once."""
        ret = self.covers(qab)
        if not ret:
            return False
        ret = self.load_sim(qab)
        if not ret:
            return False
        sw = Stopwatch()
        done = self.each(lambda u: self.load_one(u, qab))
        if not all(done):
            say(f"system: {done.count(False)} of {len(done)} unit(s) did not load")
            return False
        note(f"system: {len(self.units)} unit(s) loaded in {sw}")
        return True

    def arm_one(self, unit, qab, shots):
        """Load and arm one unit; the caller holds T=0 around it."""
        with unit.brief(CTRL_TIMEOUT):
            # A load needs a halted engine, and stop clears a standing fault.
            sw = Stopwatch()
            ret = unit.stop()
            if not ret:
                return False
            note(f"{unit.who}  stopped in {sw}")

            ret = self.load_one(unit, qab)
            if not ret:
                return False

            sw = Stopwatch()
            ret = unit.arm(ARM_LEAD, shots)
            if not ret:
                return False
            note(f"{unit.who}  armed for {shots} shot(s) in {sw}")
        return True

    def arm(self, qab, shots):
        """Every unit loaded and armed at once, ready for one T=0 release."""
        ret = self.covers(qab)
        if not ret:
            return False
        ret = self.load_sim(qab)
        if not ret:
            return False
        sw = Stopwatch()
        done = self.each(lambda u: self.arm_one(u, qab, shots))
        if not all(done):
            say(f"system: {done.count(False)} of {len(done)} unit(s) did not arm")
            return False
        note(f"system: {len(self.units)} unit(s) armed in {sw}")
        return True

    @property
    def sim(self):
        """The control session where the system is simulated, else None."""
        if self.cfg.sim is None:
            return None
        return self.ctl

    def hold(self):
        if self.ctl is None:
            return False
        return self.ctl.hold()

    def go(self):
        if self.ctl is None:
            return False
        return self.ctl.go()

    def run(self, qab, shots, timeout, watch=None):
        """Hold, arm, release and wait: the stats in unit order, or None."""
        ret = self.hold()
        if not ret:
            say("control: hold failed")
            return None
        ret = self.arm(qab, shots)
        if not ret:
            say("control: the hub is left holding T=0")
            return None
        ret = self.go()
        if not ret:
            say("control: go failed, the hub is left holding T=0")
            return None
        deadline = time.monotonic() + timeout * shots
        if watch is None:
            stats = self.each(lambda u: u.poll_stopped(deadline))
        else:
            stats = self._watched(deadline, watch)
        if any(st is None for st in stats):
            return None
        return stats

    def _watched(self, deadline, watch):
        """poll_stopped per unit on threads; this one samples the streams."""
        with ThreadPoolExecutor(max(len(self.units), 1)) as ex:
            futs = [ex.submit(u.poll_stopped, deadline) for u in self.units]
            while any(not f.done() for f in futs):
                watch([list(u.words) for u in self.units])
                time.sleep(WATCH_S)
            return [f.result() for f in futs]

    def run_live(self, qab, shots, timeout, frame, live=True):
        """run() with the growing histogram shown through `frame`."""
        view = LiveRun(Histogram.collect(qab, self.units,
                                         [[] for _ in self.units]),
                       shots, frame, live=live)
        stats = self.run(qab, shots, timeout, watch=view.watch)
        view.wipe()
        return stats

    def histogram(self, qab):
        """The finished run's streams as one histogram, or None."""
        runs = self.each(lambda u: u.shots())
        if any(r is None for r in runs):
            return None
        return Histogram.collect(qab, self.units, runs)
