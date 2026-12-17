# SPDX-License-Identifier: GPL-2.0-only
"""QSIM, the line protocol a quantum model answers on.

What the Python model services share: socket, framing, session, the
serving loop and the Pauli noise of the stabilizer models.
"""

import contextlib
import math
import os
import select
import socket
import stat
import sys
import traceback

from qpx.lib import add_system_arg, die

LINE_MAX = 256
DEFAULT_LISTEN = "unix:/tmp/qpx-qsim.sock"
LISTEN_BACKLOG = 4

# Every connection starts its stream on this seed.
DEFAULT_SEED = 1

QUARTER = math.pi / 2


def say(msg):
    print(f"[qsim] {msg}", flush=True)


def err(msg):
    print(f"[qsim] {msg}", file=sys.stderr, flush=True)


class Fatal(Exception):
    """An err the client sees, after which the connection is done."""


class Register:
    """The layout's qubit names, mapped to a model's own indices."""

    def __init__(self, qubits, edges=frozenset()):
        self.index = {n: i for i, n in enumerate(qubits)}
        self.width = len(qubits)
        self.edges = edges

    def _q(self, name):
        q = self.index.get(name)
        if q is None:
            raise Fatal(f"no qubit '{name}' in the register")
        return q

    def _pair(self, a, b):
        pair = self._q(a), self._q(b)
        if frozenset((a, b)) not in self.edges:
            raise Fatal(f"no coupling between '{a}' and '{b}'")
        return pair


def span(values):
    """A range of numbers, as the startup line reports it."""
    lo, hi = min(values), max(values)
    return f"{lo:g}" if lo == hi else f"{lo:g}..{hi:g}"


def angle_of(text):
    """What strtod reads; fromhex alone takes "1.5708" for hexadecimal."""
    try:
        return float(text)
    except ValueError:
        return float.fromhex(text)


def quarter_turns(angle):
    """The angle in quarter turns, or None off a multiple of pi/2."""
    k = round(angle / QUARTER)
    if abs(angle - k * QUARTER) > 1e-9 * max(1.0, abs(angle)):
        return None
    return k


def check_seed(n):
    if not 0 <= n < 1 << 64:
        raise Fatal("seed out of range")


class PauliNoise:
    """Depolarizing, readout and idle noise as Stim's Pauli channels."""

    def __init__(self, p1=0.0, p_cz1=0.0, p2=0.0, readout=0.0, t1t2=None):
        self.p1 = p1
        self.p_cz1 = p_cz1
        self.p2 = p2
        self.readout = readout
        self.t1t2 = t1t2 or {}

    def __bool__(self):
        return bool(self.p1 or self.p_cz1 or self.p2 or self.readout or
                    self.t1t2)

    def __str__(self):
        if not self:
            return "none"
        parts = [f"{k} {v:g}" for k, v in
                 (("DEPOLARIZE1 after rx/rz", self.p1),
                  ("DEPOLARIZE1 after cz", self.p_cz1),
                  ("DEPOLARIZE2 after cz", self.p2),
                  ("readout", self.readout)) if v]
        if self.t1t2:
            parts.append(f"T1 {span([t for t, _ in self.t1t2.values()])} s, "
                         f"T2 {span([t for _, t in self.t1t2.values()])} s")
        return ", ".join(parts)


class PauliRegister(Register):
    """A register with a clock and the Pauli noise it suffers."""

    def __init__(self, qubits, edges=frozenset(), noise=None):
        super().__init__(qubits, edges)
        self.noise = noise or PauliNoise()
        self.t1t2 = [self.noise.t1t2.get(n, (0.0, 0.0)) for n in qubits]
        self.now = 0
        self.last = {}

    def advance(self, ns):
        self.now += ns

    def rewind(self):
        self.now = 0
        self.last.clear()

    def twirls(self, *qubits):
        """(q, px, py, pz) of the T1/T2 twirl over each qubit's idle time."""
        for q in qubits:
            dt = self.now - self.last.get(q, self.now)
            self.last[q] = self.now
            t1, t2 = self.t1t2[q]
            if dt <= 0 or not (t1 or t2):
                continue
            t = dt * 1e-9
            fx = -math.expm1(-t / t1) if t1 else 0.0
            fz = -math.expm1(-t / t2) if t2 else 0.0
            px = py = fx / 4
            pz = fz / 2 - px
            yield q, px, py, pz


class Session:
    """One client. The connection is the session."""

    def __init__(self, model, name, system, verbose):
        self.model = model
        self.name = name
        self.system = system
        self.verbose = verbose
        self.greeted = False

    def trace(self, msg):
        if self.verbose:
            say(msg)

    def handle(self, line):
        """The reply to send, or None where the protocol has none."""
        op, _, rest = line.partition(" ")
        args = rest.split()

        if op == "hello":
            if self.greeted:
                raise Fatal("hello twice")
            self.greeted = True
            say(f"client up, {self.name}")
            return f"ok {self.name} {self.system}"
        if not self.greeted:
            raise Fatal("hello first")

        if op == "seed":
            if not args:
                raise Fatal("seed wants a number")
            self.model.seed(int(args[0], 10))
            say(f"seeded {args[0]}")
            return "ok"

        if op == "reset":
            self.model.reset()
            say(f"reset, {self.model.width} qubit(s)")
            return "ok"

        if op == "dt":
            if not args:
                raise Fatal("dt wants nanoseconds")
            advance = getattr(self.model, "advance", None)
            if advance is not None:
                advance(int(args[0], 10))
            return None

        if op in ("rx", "rz"):
            if len(args) < 2:
                raise Fatal("rotation wants a qubit and an angle")
            q, angle = args[0], angle_of(args[1])
            self.model.rotate(op, q, angle)
            self.trace(f"{op} {q} {angle:+.4f}")
            return None

        if op == "cz":
            if len(args) < 2:
                raise Fatal("cz wants two qubits")
            a, b = args[0], args[1]
            self.model.cz(a, b)
            self.trace(f"cz {a} {b}")
            return None

        if op == "measure":
            if not args:
                raise Fatal("measure wants a qubit")
            q = args[0]
            bit = self.model.measure(q)
            self.trace(f"measured {q} -> {bit}")
            return f"bit {bit}"

        raise Fatal("unknown operation")


def bind_to(s, address):
    try:
        s.bind(address)
    except (OSError, OverflowError) as e:
        err(f"bind: {getattr(e, 'strerror', None) or e}")
        s.close()
        return None
    return s


def listen_unix(f_sock):
    """Only a socket nobody accepts on is stale and is unlinked."""
    probe = socket.socket(socket.AF_UNIX, socket.SOCK_STREAM)
    try:
        probe.connect(f_sock)
    except OSError:
        live = False
    else:
        live = True
    finally:
        probe.close()
    if live:
        err(f"a service already listens on {f_sock}")
        return None
    try:
        mode = os.stat(f_sock).st_mode
    except OSError:
        mode = None
    if mode is not None:
        if not stat.S_ISSOCK(mode):
            err(f"{f_sock} exists and is not a socket")
            return None
        with contextlib.suppress(OSError):
            os.unlink(f_sock)
    return bind_to(socket.socket(socket.AF_UNIX, socket.SOCK_STREAM), f_sock)


def listen_tcp(hostport):
    host, _, port = hostport.rpartition(":")
    if not port.isdecimal():
        err("tcp wants host:port")
        return None
    s = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
    s.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
    return bind_to(s, (host, int(port, 10)))


def listen_url(url):
    if url.startswith("unix:"):
        s = listen_unix(url[len("unix:"):])
    elif url.startswith("tcp:"):
        s = listen_tcp(url[len("tcp:"):])
    else:
        err("listen wants unix:<path> or tcp:<host>:<port>")
        return None
    if s is None:
        return None
    try:
        s.listen(LISTEN_BACKLOG)
    except OSError as e:
        err(f"listen: {e.strerror}")
        s.close()
        return None
    return s


def send_err(conn, why):
    """err is the last line a connection sees."""
    err(why)
    with contextlib.suppress(OSError):
        conn.sendall(f"err {why}\n".encode())


def converse(conn, server, session):
    """The session's lines, until the client leaves or is sent an err."""
    buf = b""

    while True:
        ready, _, _ = select.select([conn, server], [], [])

        if server in ready:
            try:
                second, _ = server.accept()
            except OSError:
                second = None
            if second is not None:
                with second, contextlib.suppress(OSError):
                    second.sendall(b"err busy\n")
                err("refused a second client")

        if conn not in ready:
            continue
        try:
            chunk = conn.recv(LINE_MAX)
        except OSError:
            return
        if not chunk:
            return

        buf += chunk
        while True:
            line, sep, rest = buf.partition(b"\n")
            if not sep:
                # Only a partial line sits in the buffer.
                if len(buf) >= LINE_MAX:
                    send_err(conn, "line too long")
                    return
                break
            buf = rest
            if len(line) >= LINE_MAX:
                send_err(conn, "line too long")
                return
            try:
                text = line.rstrip(b"\r").decode()
                reply = session.handle(text)
            except Fatal as e:
                send_err(conn, str(e))
                return
            except (ValueError, OverflowError) as e:
                send_err(conn, f"unreadable argument: {e}")
                return
            except Exception:
                traceback.print_exc()
                send_err(conn, f"{text.partition(' ')[0]} failed")
                return
            if reply is not None:
                try:
                    conn.sendall(f"{reply}\n".encode())
                except OSError:
                    return


def serve_one(server, make_model, name, system, verbose):
    """One client to the end; a second is turned away, not queued."""
    try:
        conn, _ = server.accept()
    except OSError as e:
        err(f"accept: {e.strerror}")
        return
    with conn:
        converse(conn, server, Session(make_model(), name, system, verbose))
    say("client gone")


def add_common_args(p):
    """What serve() reads out of the namespace again."""
    add_system_arg(p)
    p.add_argument("-l", "--listen", default=DEFAULT_LISTEN,
                   help=f"unix:<path> or tcp:<host>:<port> (default: "
                        f"{DEFAULT_LISTEN})")
    p.add_argument("-v", "--verbose", action="store_true",
                   help="log every gate, not just the answered operations")


def probabilities(args, *knobs):
    """Every knob named has to be one, or the service does not start."""
    for knob in knobs:
        if not 0.0 <= getattr(args, knob) <= 1.0:
            err(f"--{knob} wants a probability in 0..1")
            return False
    return True


def add_noise_args(p):
    p.add_argument("--depolarize", type=float, default=0.0, metavar="P",
                   help="qpx-qsim-qutip's knob: DEPOLARIZE1(P) after every "
                        "rx, rz and cz on each qubit it touched")
    p.add_argument("--depolarize1", type=float, default=0.0, metavar="P",
                   help="DEPOLARIZE1(P) after every rx and rz")
    p.add_argument("--depolarize2", type=float, default=0.0, metavar="P",
                   help="DEPOLARIZE2(P) on the pair after every cz")
    p.add_argument("--readout", type=float, default=0.0, metavar="P",
                   help="M(P): this chance that a measurement is reported "
                        "wrongly; the register keeps what it collapsed to")
    p.add_argument("--no-idle", action="store_true",
                   help="no idle noise: the calibration's t1/t2 stay unread, "
                        "the knobs above apply")
    p.add_argument("--no-noise", action="store_true",
                   help="a clean register: the calibration's t1/t2 stay "
                        "unread")


def noise_args_ok(args):
    if not probabilities(args, "depolarize", "depolarize1", "depolarize2",
                         "readout"):
        return False
    if args.depolarize and (args.depolarize1 or args.depolarize2):
        err("--depolarize is the one knob for every gate; give it or "
            "--depolarize1/--depolarize2, not both")
        return False
    if args.no_noise and (args.depolarize or args.depolarize1 or
                          args.depolarize2 or args.readout):
        err("--no-noise contradicts the noise knobs")
        return False
    return True


def pauli_noise(args, t1t2):
    if args.no_noise:
        return PauliNoise()
    if args.no_idle:
        t1t2 = None
    if args.depolarize:
        return PauliNoise(args.depolarize, args.depolarize, 0.0, args.readout,
                          t1t2)
    return PauliNoise(args.depolarize1, 0.0, args.depolarize2, args.readout,
                      t1t2)


def serve(name, args, system, make_model, noise, qubits_max):
    """The service's run; make_model takes the layout's qubit names."""
    qubits = system.qubits
    if not qubits:
        die(f"{system.f_system}: no layout to take the register from")
    if len(qubits) > qubits_max:
        err(f"{name} does not hold the system's {len(qubits)} qubits")
        return 1

    server = listen_url(args.listen)
    if server is None:
        return 1
    say(f"{name} listening on {args.listen}, system {system.name}, "
        f"{len(qubits)} qubit(s), noise: {noise}")
    try:
        while True:
            serve_one(server, lambda: make_model(qubits), name,
                      system.name, args.verbose)
    except KeyboardInterrupt:
        pass
    finally:
        server.close()
        if args.listen.startswith("unix:"):
            try:
                os.unlink(args.listen[len("unix:"):])
            except FileNotFoundError:
                pass
    return 0
