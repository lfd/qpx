# SPDX-License-Identifier: GPL-2.0-only
"""Shared ground for the qpx tools: messages, the system config, histograms."""

import io
import json
import os
import re
import struct
import sys
import time
import tomllib
import zlib
from contextlib import redirect_stdout
from pathlib import Path

# The name every line a tool prints carries.
NAME = Path(sys.argv[0]).name

SYSTEM_ENV = "QPX_SYSTEM"

# The last page of main_ram holds a unit's identity blob.
IDENTITY_PAGE = 0x1000

_started = time.monotonic()


def stamp(msg, at=None):
    """Prefix msg with the seconds since the tool started, or up to `at`."""
    return f"[{(time.monotonic() if at is None else at) - _started:7.3f}] {msg}"


class Stopwatch:
    """Elapsed time, read where it is formatted: f"{sw}" is '1.23s'."""

    def __init__(self):
        self.t0 = time.monotonic()

    def __format__(self, spec):
        return format(time.monotonic() - self.t0, spec or ".2f") + "s"


def tag(msg):
    return f"{NAME}: {msg}"


def note(msg, at=None):
    """A result line on stdout; diagnostics go through say()."""
    print(stamp(msg, at), flush=True)


def say(msg):
    print(stamp(tag(msg)), file=sys.stderr)


def die(msg):
    sys.exit(tag(msg))


def add_system_arg(p):
    p.add_argument("--system", default=os.environ.get(SYSTEM_ENV),
                   help=f"the system config; falls back to ${SYSTEM_ENV}")


def read_system(f_system):
    if f_system is None:
        die(f"no system: pass --system or set {SYSTEM_ENV}")
    return SystemConfig(Path(f_system))


def read_toml(f_toml):
    try:
        with open(f_toml, "rb") as f:
            return tomllib.load(f)
    except OSError as err:
        die(f"{f_toml}: {err.strerror}")
    except tomllib.TOMLDecodeError as err:
        die(f"{f_toml}: {err}")


def read_json(f_json):
    try:
        return json.loads(Path(f_json).read_text())
    except OSError as err:
        die(f"{f_json}: {err.strerror}")
    except ValueError as err:
        die(f"{f_json}: {err}")


def natural_key(name):
    """Sort q2 before q10: digit runs compare by value, as in qpx-ee gen."""
    return re.sub("[0-9]+",
                  lambda m: m.group().lstrip("0").rjust(9, "0"), name)


def reject_unknown(where, got, known):
    unknown = sorted(set(got) - set(known))
    if unknown:
        die(f"{where}: unknown key '{unknown[0]}' "
            f"({', '.join(sorted(known))})")


def require(where, cfg, keys):
    for key in keys:
        if key not in cfg:
            die(f"{where}: no '{key}'")


def whole(where, cfg, key, unit):
    n = cfg[key]
    if isinstance(n, bool) or not isinstance(n, int) or n <= 0:
        die(f"{where}: {key} is a positive whole number of {unit}, not {n!r}")
    return n


def indexed(where, table):
    """A table keyed by position as a list; the keys are dense from 0."""
    out = []
    for i in range(len(table)):
        if str(i) not in table:
            die(f"{where} skips {i}: positions run 0..{len(table) - 1}")
        out.append(table[str(i)])
    stray = sorted(set(table) - {str(i) for i in range(len(table))})
    if stray:
        die(f"{where}: '{stray[0]}' is not a position 0..{len(table) - 1}")
    return out


class Decoder:
    """A decoder in a node: it publishes into its segment, runs no program."""

    def __init__(self, segment, name, latency):
        self.segment = segment
        self.name = name
        self.latency = latency


def mac_bytes(where, mac):
    """The six bytes of a MAC written as aa:bb:cc:dd:ee:ff."""
    try:
        raw = bytes(int(b, 16) for b in mac.split(":"))
    except (AttributeError, ValueError):
        raw = b""
    if len(raw) != 6:
        die(f"{where}: {mac!r} is not a MAC")
    return raw


class Unit:
    """One board of the system; the tap is None for a real board."""

    def __init__(self, uid, ip, mac, variant, tap=None):
        self.id = uid
        self.ip = ip
        self.mac = mac
        self.variant = variant
        self.tap = tap

    def identity(self):
        """The unit's identity blob: the magic, its id and its MAC."""
        mac = mac_bytes(f"unit {self.id}", self.mac)
        return struct.pack("<4sH6s", b"QPXU", self.id, mac)

    def images(self, f_out_dir):
        return Path(f_out_dir) / f"images_{self.id}.json"


class UnitConfig:
    """[unit]: the MMIO window and the slots of every variant of board."""

    REQUIRED = ("variant", "mmio_size")

    def __init__(self, where, cfg):
        require(where, cfg, self.REQUIRED)
        self.mmio_size = cfg["mmio_size"]
        if (isinstance(self.mmio_size, bool)
                or not isinstance(self.mmio_size, int)
                or self.mmio_size <= 0
                or self.mmio_size & (self.mmio_size - 1)):
            die(f"{where}: mmio_size is a power of two in bytes, "
                f"not {self.mmio_size!r}")
        self.variants = {}
        for variant, board in cfg["variant"].items():
            require(f"{where}.variant.{variant}", board, ("slots",))
            self.variants[variant] = indexed(
                f"{where}.variant.{variant}.slots", board["slots"])


class CouplingConfig:
    """coupling.toml: which qubits can take a two-qubit gate."""

    KEYS = {"qubits", "edges"}

    def __init__(self, f_coupling):
        self.f_coupling = f_coupling
        cfg = read_toml(f_coupling)
        reject_unknown(f_coupling, cfg, self.KEYS)

        edges, seen = [], set()
        for e in cfg.get("edges", []):
            if not (isinstance(e, list) and len(e) == 2
                    and all(isinstance(q, str) for q in e)):
                die(f"{f_coupling}: an edge is a pair of qubit names, "
                    f"not {e!r}")
            if e[0] == e[1]:
                die(f"{f_coupling}: {e[0]} couples to itself")
            pair = tuple(sorted(e, key=natural_key))
            if pair in seen:
                die(f"{f_coupling}: duplicate edge {pair[0]},{pair[1]}")
            seen.add(pair)
            edges.append(pair)

        qubits = set(cfg.get("qubits", []))
        for a, b in edges:
            qubits |= {a, b}
        if not qubits:
            die(f"{f_coupling}: no qubits")
        self.qubits = sorted(qubits, key=natural_key)
        self.edges = edges


class CalibConfig:
    """calib.toml: waveforms, pulses, gates and the measured amplitudes."""

    TOP = {"device", "waveforms", "pulses", "gates", "coupling",
           "readout", "flux"}
    QUBIT = {"qubit_frequency", "resonator_frequency", "t1", "t2", "xy", "ro"}
    READOUT = ("duration", "depletion")
    FLUX = ("buffer",)
    WAVEFORM = ("shape", "duration", "sigma")
    PULSE = ("waveform", "turn", "swap", "cphase")
    GATE = ("pulse", "phase")
    SHAPES = ("drag", "flat_top")

    def __init__(self, f_calib):
        self.f_calib = f_calib
        cfg = read_toml(f_calib)
        require(f_calib, cfg, ("device", "waveforms", "pulses", "gates"))

        self.waveforms = {}
        for w, t in cfg["waveforms"].items():
            where = f"{f_calib}: [waveforms.{w}]"
            reject_unknown(where, t, self.WAVEFORM)
            require(where, t, self.WAVEFORM)
            if t["shape"] not in self.SHAPES:
                die(f"{where}: unknown waveform shape '{t['shape']}' "
                    f"({', '.join(self.SHAPES)})")
            self.waveforms[w] = t

        self.pulses = {}
        for p, t in cfg["pulses"].items():
            where = f"{f_calib}: [pulses.{p}]"
            reject_unknown(where, t, self.PULSE)
            require(where, t, ("waveform",))
            if t["waveform"] not in self.waveforms:
                die(f"{where}: unknown waveform '{t['waveform']}' "
                    f"({', '.join(sorted(self.waveforms))})")
            coupler = "swap" in t or "cphase" in t
            if ("turn" in t) == coupler:
                die(f"{where} drives a qubit with a turn or phases a pair "
                    f"with swap/cphase, and this one does "
                    f"{'both' if coupler else 'neither'}")
            if coupler:
                t = dict(t, swap=t.get("swap", 0), cphase=t.get("cphase", 0))
            self.pulses[p] = dict(
                t, span=self.waveforms[t["waveform"]]["duration"])

        self.gates = {}
        for g, t in cfg["gates"].items():
            where = f"{f_calib}: [gates.{g}]"
            reject_unknown(where, t, self.GATE)
            require(where, t, ("pulse",))
            pulse = self.pulses.get(t["pulse"])
            if pulse is None:
                die(f"{where}: unknown pulse '{t['pulse']}' "
                    f"({', '.join(sorted(self.pulses))})")
            if "turn" not in pulse and "phase" in t:
                die(f"{where}: '{t['pulse']}' is a coupler pulse and has no "
                    f"carrier to put an axis on")
            self.gates[g] = dict(t, phase=t.get("phase", 0))

        ro = cfg.get("readout")
        if ro is not None:
            where = f"{f_calib}: [readout]"
            reject_unknown(where, ro, self.READOUT)
            require(where, ro, self.READOUT)
        self.ro_duration = ro["duration"] if ro else None
        self.ro_depletion = ro["depletion"] if ro else None

        fx = cfg.get("flux")
        if fx is not None:
            where = f"{f_calib}: [flux]"
            reject_unknown(where, fx, self.FLUX)
            require(where, fx, self.FLUX)
        self.flux_buffer = fx["buffer"] if fx else None

        self.t1 = {}
        self.t2 = {}
        self.xy = {}
        for q in sorted(set(cfg) - self.TOP, key=natural_key):
            t = cfg[q]
            where = f"{f_calib}: [{q}]"
            reject_unknown(where, t, self.QUBIT)
            self.t1[q] = t.get("t1")
            self.t2[q] = t.get("t2")
            self.xy[q] = {}
            for p, amp in t.get("xy", {}).items():
                at = f"{where}.xy.{p}"
                self._pulse(at, p)
                if "turn" not in self.pulses[p]:
                    die(f"{at}: '{p}' phases a pair, so it belongs on an "
                        f"edge and not on a qubit")
                self.xy[q][p] = amp

        self.couplings = {}
        for k, et in cfg.get("coupling", {}).items():
            pair = [q.strip() for q in k.split(",")]
            if len(pair) != 2:
                die(f"{f_calib}: coupling key '{k}' is not a pair 'qa,qb'")
            key = tuple(sorted(pair, key=natural_key))
            self.couplings[key] = {}
            for p, amp in et.items():
                at = f"{f_calib}: [coupling.\"{k}\".{p}]"
                self._pulse(at, p)
                if "turn" in self.pulses[p]:
                    die(f"{at}: '{p}' turns one qubit, so it belongs on a "
                        f"qubit and not on an edge")
                self.couplings[key][p] = amp

    def _pulse(self, where, p):
        if p not in self.pulses:
            die(f"{where}: no pulse '{p}' "
                f"({', '.join(sorted(self.pulses))})")


class CodeConfig:
    """code.toml: the measure qubits' stabilizers and the logical operators."""

    KEYS = {"grid", "x_parity", "logical"}
    PARITIES = ("even", "odd")
    BASES = ("x", "z")
    # Data qubits sit on odd grid coordinates, measure qubits on even ones.
    COMPASS = {(-1, -1): "NW", (-1, 1): "NE", (1, -1): "SW", (1, 1): "SE"}

    def __init__(self, f_code):
        self.f_code = f_code
        cfg = read_toml(f_code)
        reject_unknown(f_code, cfg, self.KEYS)
        require(f_code, cfg, self.KEYS)

        x_parity = cfg["x_parity"]
        if x_parity not in self.PARITIES:
            die(f"{f_code}: x_parity is 'even' or 'odd', not {x_parity!r}")

        at = {}
        self.pos = {}
        self.data = []
        self.measure = []
        for q, p in cfg["grid"].items():
            if not (isinstance(p, list) and len(p) == 2
                    and all(isinstance(v, int) and v >= 0 for v in p)):
                die(f"{f_code}: {q} sits at a row and a column, not {p!r}")
            r, c = p
            if r % 2 != c % 2:
                die(f"{f_code}: {q} at {r},{c} is neither data (odd, odd) "
                    f"nor measure (even, even)")
            if at.setdefault((r, c), q) != q:
                die(f"{f_code}: {q} and {at[(r, c)]} both sit at {r},{c}")
            self.pos[q] = (r, c)
            (self.data if r % 2 else self.measure).append(q)
        self.data.sort(key=natural_key)
        self.measure.sort(key=natural_key)

        self.basis = {}
        self.neighbours = {}
        for a in self.measure:
            r, c = self.pos[a]
            nb = {name: at[(r + dr, c + dc)]
                  for (dr, dc), name in self.COMPASS.items()
                  if (r + dr, c + dc) in at}
            if len(nb) not in (2, 4):
                die(f"{f_code}: {a} touches {len(nb)} data qubits; a "
                    f"stabilizer is weight 2 or 4")
            self.neighbours[a] = nb
            # Adjacent faces differ in the parity of (row + col) / 2.
            self.basis[a] = ("X" if ((r + c) // 2 % 2 == 1)
                             == (x_parity == "odd") else "Z")

        data = set(self.data)
        held = {q for nb in self.neighbours.values() for q in nb.values()}
        loose = sorted(data - held, key=natural_key)
        if loose:
            die(f"{f_code}: no stabilizer touches {loose[0]}")

        where = f"{f_code}: [logical]"
        reject_unknown(where, cfg["logical"], self.BASES)
        require(where, cfg["logical"], self.BASES)
        self.logical = {}
        for b in self.BASES:
            for q in cfg["logical"][b]:
                if q not in data:
                    die(f"{where}: {b} names '{q}', which is not a data qubit")
            self.logical[b] = list(cfg["logical"][b])


class Bridge:
    """The host bridge of the simulated units, at the controller's address."""

    KEYS = ("name", "address")

    def __init__(self, where, cfg):
        reject_unknown(where, cfg, self.KEYS)
        require(where, cfg, self.KEYS)
        self.name = cfg["name"]
        self.address = cfg["address"]


class Board:
    """[board.<name>]: a board, its bitstream and the units it carries."""

    TYPES = ("vcu118",)
    KEYS = ("type", "eb_mac", "nodes", "sys_clk_hz", "qpx_clk_hz")

    def __init__(self, where, name, cfg, units):
        reject_unknown(where, cfg, self.KEYS)
        require(where, cfg, self.KEYS)
        self.name = name
        self.type = cfg["type"]
        if self.type not in self.TYPES:
            die(f"{where}: no type of board '{self.type}' "
                f"({', '.join(self.TYPES)})")
        self.eb_mac = mac_bytes(where, cfg["eb_mac"])
        self.sys_clk_hz = whole(where, cfg, "sys_clk_hz", "hertz")
        self.qpx_clk_hz = whole(where, cfg, "qpx_clk_hz", "hertz")
        self.units = self._units(where, cfg["nodes"], units)

    def _units(self, where, nodes, units):
        """The units on the board; unit i sits on port i."""
        by_id = {u.id: u for u in units}
        if not isinstance(nodes, list) or not nodes:
            die(f"{where}: nodes is not a list of unit nodes")
        if len(set(nodes)) != len(nodes):
            die(f"{where}: nodes names a node twice")
        for node in nodes:
            if node not in by_id:
                die(f"{where}: node {node!r} is not a unit")
        return [by_id[node] for node in nodes]

    def identity(self):
        """The board's identity record: a header, Etherbone's MAC, each unit's blob."""
        body = self.eb_mac + b"".join(u.identity() for u in self.units)
        return struct.pack("<4sHHI", b"QPXB", 1, len(self.units),
                           zlib.crc32(body)) + body


class SystemConfig:
    """A system and every file it pins, checked here; a missing pin is None."""

    REQUIRED = ("name", "unit", "nodes", "control", "tick_hz", "d_pub",
                "d_ro")
    UNIT = ("unit", "ip", "mac")
    PINNED = ("coupling", "layout", "calib", "code")
    OPTIONAL = ("qcp_port", "sim", "board")
    DECODER = ("decoder", "latency")

    # The defaults of a system that names neither.
    QCP_PORT = 4223
    QSIM_SEED = 1

    SIM = ("units", "bridge", "qsim_backend", "qsim_seed", "cpu_hz", "sdram")
    SIM_REQUIRED = ("qsim_backend", "cpu_hz", "sdram")
    SIM_UNIT = ("tap",)

    def __init__(self, f_system):
        self.f_system = f_system
        self.cfg = read_toml(f_system)
        reject_unknown(f_system, self.cfg,
                       self.REQUIRED + self.PINNED + self.OPTIONAL)
        require(f_system, self.cfg, self.REQUIRED)

        self.name = self.cfg["name"]
        if not isinstance(self.name, str) or not self.name:
            die(f"{f_system}: name is a non-empty string, not {self.name!r}")
        self.qcp_port = self.cfg.get("qcp_port", self.QCP_PORT)
        self.control = self._endpoint(self.cfg, "control")
        self.tick_hz = self._whole("tick_hz", "hertz")
        self.d_pub = self._whole("d_pub", "ticks")
        self.d_ro = self._whole("d_ro", "ticks")

        self.sim = self.cfg.get("sim")
        if self.sim is not None:
            reject_unknown(f"{f_system}: [sim]", self.sim, self.SIM)
            require(f"{f_system}: [sim]", self.sim, self.SIM_REQUIRED)
        self.qsim_backend = self._qsim_backend()
        self.qsim_seed = self._qsim_seed()
        self.sim_cpu_hz = self._sim_whole("cpu_hz", "hertz")
        self.sim_sdram = self._sim_sdram()
        self.bridge = (Bridge(f"{f_system}: [sim.bridge]", self.sim["bridge"])
                       if self.sim and "bridge" in self.sim else None)
        self.unit = UnitConfig(f"{f_system}: [unit]", self.cfg["unit"])
        nodes = self._nodes()
        self.segments = max(nodes) + 1
        self.units = self._units(nodes)
        self.decoders = self._decoders(nodes)
        self.boards = self._boards()

        self.f_coupling = self.pin("coupling")
        self.coupling = (CouplingConfig(self.f_coupling)
                         if self.f_coupling is not None else None)

        self.f_calib = self.pin("calib")
        self.calib = (CalibConfig(self.f_calib)
                      if self.f_calib is not None else None)

        self.f_code = self.pin("code")
        self.code = (CodeConfig(self.f_code)
                     if self.f_code is not None else None)

        # A pinned layout that does not exist reads as None.
        self.f_layout = self.pin("layout")
        self.layout = (read_toml(self.f_layout)
                       if self.f_layout is not None and self.f_layout.exists()
                       else None)

        self.qubits = self._qubits()
        self.edges = (frozenset(frozenset(e) for e in self.coupling.edges)
                      if self.coupling is not None else frozenset())
        self.t1t2 = self._t1t2()

    def _qubits(self):
        """The layout's qubit names in natural order; the rank is the index."""
        if self.layout is None:
            return None
        qubits = self.layout.get("qubits")
        if not qubits:
            die(f"{self.f_layout}: no [qubits]")
        return tuple(sorted(qubits, key=natural_key))

    def _t1t2(self):
        """name -> (t1, t2) in seconds; a missing t2 is 2*t1."""
        if self.calib is None:
            return {}
        times = {}
        for q in sorted(set(self.calib.t1) | set(self.calib.t2),
                        key=natural_key):
            t1 = self.calib.t1.get(q) or 0.0
            t2 = self.calib.t2.get(q) or 0.0
            if not (t1 or t2):
                continue
            where = f"{self.f_calib}: [{q}]"
            if self.qubits is not None and q not in self.qubits:
                die(f"{where} is not a qubit of the layout")
            if t1 < 0 or t2 < 0:
                die(f"{where}: decoherence times are positive seconds")
            if t1 and not t2:
                t2 = 2 * t1
            if t1 and t2 > 2 * t1:
                die(f"{where}: t2 beyond 2*t1 is unphysical")
            times[q] = (t1, t2)
        return times

    def _nodes(self):
        """The node map, by segment; gaps are allowed."""
        nodes = {}
        if not self.cfg["nodes"]:
            die(f"{self.f_system}: [nodes] is empty")
        for key, row in self.cfg["nodes"].items():
            where = f"{self.f_system}: [nodes.{key}]"
            try:
                node = int(key)
            except ValueError:
                die(f"{where}: '{key}' is not a segment")
            if node < 0:
                die(f"{where}: a segment is not negative")
            if ("unit" in row) == ("decoder" in row):
                die(f"{where}: a node holds a unit or a decoder, and this "
                    f"one holds {'both' if 'unit' in row else 'neither'}")
            nodes[node] = (where, row)
        return nodes

    def _decoders(self, nodes):
        """The nodes a decoder sits in, in segment order."""
        out = []
        for node, (where, row) in sorted(nodes.items()):
            if "decoder" not in row:
                continue
            reject_unknown(where, row, self.DECODER)
            require(where, row, self.DECODER)
            if row["latency"] < 0:
                die(f"{where}: latency {row['latency']} is not a tick count")
            out.append(Decoder(node, row["decoder"], row["latency"]))
        return out

    def _units(self, nodes):
        """The nodes a board sits in; a unit's node is its id, dense from 0."""
        mine = sorted(s for s, (_, row) in nodes.items() if "unit" in row)
        if mine != list(range(len(mine))):
            die(f"{self.f_system}: units take nodes 0..{len(mine) - 1} with "
                f"no gap, which node {mine[len(mine) - 1]} breaks")

        sims = (self.sim or {}).get("units")
        if sims is None:
            sims = [None] * len(mine)
        else:
            sims = indexed(f"{self.f_system}: [sim.units]", sims)
            if len(sims) != len(mine):
                die(f"{self.f_system}: [sim.units] describes {len(sims)} "
                    f"units, the system holds {len(mine)}")

        units = []
        for uid, sim in zip(mine, sims):
            where, row = nodes[uid]
            reject_unknown(where, row, self.UNIT)
            require(where, row, self.UNIT)
            if row["unit"] not in self.unit.variants:
                die(f"{where}: no variant of unit '{row['unit']}' "
                    f"({', '.join(sorted(self.unit.variants))})")
            tap = None
            if sim is not None:
                swhere = f"{self.f_system}: [sim.units] {uid}"
                reject_unknown(swhere, sim, self.SIM_UNIT)
                require(swhere, sim, self.SIM_UNIT)
                tap = sim["tap"]
            units.append(Unit(uid, row["ip"], row["mac"], row["unit"], tap))

        for what, got in (("address", [u.ip for u in units]),
                          ("tap", [u.tap for u in units]),
                          ("MAC", [u.mac for u in units])):
            dupes = [x for x in got if x is not None and got.count(x) > 1]
            if dupes:
                die(f"{self.f_system}: {dupes[0]} is the {what} of two units")
        return units

    def pin(self, key):
        ref = self.cfg.get(key)
        return None if ref is None else self.f_system.parent / ref

    def _whole(self, key, unit):
        return whole(self.f_system, self.cfg, key, unit)

    def _boards(self):
        """The boards of the system, by name."""
        boards = {}
        seen = {}
        for name, cfg in self.cfg.get("board", {}).items():
            where = f"{self.f_system}: [board.{name}]"
            boards[name] = Board(where, name, cfg, self.units)
            for u in boards[name].units:
                if u.id in seen:
                    die(f"{where}: node {u.id} is on board "
                        f"'{seen[u.id]}' already")
                seen[u.id] = name
        return boards

    def _qsim_backend(self):
        if self.sim is None:
            return None
        backend = self.sim["qsim_backend"]
        if not isinstance(backend, str) or not backend:
            die(f"{self.f_system}: [sim] qsim_backend is an address, "
                f"not {backend!r}")
        return backend

    def _qsim_seed(self):
        seed = (self.sim or {}).get("qsim_seed", self.QSIM_SEED)
        if isinstance(seed, bool) or not isinstance(seed, int):
            die(f"{self.f_system}: [sim] qsim_seed is a whole number, "
                f"not {seed!r}")
        return seed

    def _sim_whole(self, key, unit):
        if self.sim is None:
            return None
        return whole(f"{self.f_system}: [sim]", self.sim, key, unit)

    def _sim_sdram(self):
        if self.sim is None:
            return None
        sdram = self.sim["sdram"]
        if not isinstance(sdram, str) or not sdram:
            die(f"{self.f_system}: [sim] sdram is the name of a chip, "
                f"not {sdram!r}")
        return sdram

    def _endpoint(self, cfg, key):
        """`host:port` as (host, port), or None without the key."""
        ref = cfg.get(key)
        if ref is None:
            return None
        host, sep, port = ref.rpartition(":")
        if not sep or not port.isdigit():
            die(f"{self.f_system}: {key} wants host:port, not {ref!r}")
        return host, int(port)


def printed(fn, *args, **kwargs):
    """What fn prints, as text."""
    buf = io.StringIO()
    with redirect_stdout(buf):
        fn(*args, **kwargs)
    return buf.getvalue()


class LiveView:
    """One block of lines, repainted in place; silent off a terminal."""

    def __init__(self):
        self.lines = 0
        self.live = sys.stdout.isatty()

    def paint(self, text):
        if not self.live:
            return
        if self.lines:
            sys.stdout.write(f"\x1b[{self.lines}F\x1b[J")
        sys.stdout.write(text)
        sys.stdout.flush()
        self.lines = text.count("\n")

    def wipe(self):
        """Erase the block."""
        self.paint("")


class LiveRun:
    """A streaming run: `frame(hist)` repainted on a terminal, else a note."""

    def __init__(self, hist, target, frame, live=True):
        self.hist = hist
        self.target = target
        self.frame = frame
        self.view = LiveView()
        self.view.live = self.view.live and live

    def watch(self, runs):
        new = self.hist.update(runs)
        if self.view.live:
            text = f"  {len(self.hist)} of {self.target} shot(s)\n"
            if len(self.hist):
                text += self.frame(self.hist)
            self.view.paint(text)
        elif new:
            note(f"{len(self.hist)} of {self.target} shot(s)")

    def wipe(self):
        self.view.wipe()


def qubit_filter(keep):
    """`keep` as a predicate: a predicate, qubit names, or None for all."""
    if keep is None:
        return lambda q: True
    if callable(keep):
        return keep
    names = frozenset(keep)
    return lambda q: q in names


class Shot:
    """One shot across the system: the units' words and the named bits."""

    def __init__(self, raw, bits):
        self.raw = tuple(raw)
        self.qubits = tuple(self.raw[u] >> b & 1 for _, u, b in bits)


def tally(c, total, top, width=40):
    """A histogram row's tail: count, share and a bar scaled to `top`."""
    bar = "#" * max(1, round(width * c / top)) if c else ""
    return f"{c:>6}  {100 * c / total:5.1f}%  {bar}"


class Histogram:
    """Every shot of a run; counting happens per view."""

    def __init__(self, bits, units):
        self.shots = []
        self.bits = bits
        self.units = units

    def __len__(self):
        return len(self.shots)

    def update(self, runs):
        """Join the shots every unit of `runs` has; return how many are new."""
        have = len(self.shots)
        n = min((len(r) for r in runs), default=0)
        for k in range(have, n):
            self.shots.append(Shot((r[k] for r in runs), self.bits))
        return n - have if n > have else 0

    @classmethod
    def collect(cls, qab, units, runs):
        """A finished run; a unit that committed nothing reads 0."""
        images = [None if qab is None else qab.for_unit(u.unit) for u in units]
        bits = sorted(((q, i, b)
                       for i, image in enumerate(images)
                       if image is not None
                       for b, q in image.results.items()),
                      key=lambda t: natural_key(t[0]))
        counts = {u.unit: len(got) for u, got in zip(units, runs)}
        live = [n for n in counts.values() if n]
        if len(set(live)) > 1:
            say("units committed different shot counts: "
                + ", ".join(f"u{u}={n}" for u, n in sorted(counts.items())))
        n = min(live) if live else 0
        h = cls(bits, list(counts))
        h.update([r if len(r) else [0] * n for r in runs])
        return h

    def columns(self, keep=None):
        """The (name, position) of every qubit `keep` selects."""
        want = qubit_filter(keep)
        return [(q, i) for i, (q, _, _) in enumerate(self.bits) if want(q)]

    def counts(self, keep=None):
        """{outcome: shots}, the outcome over `columns(keep)` or the words."""
        cols = self.columns(keep)
        counts = {}
        for s in self.shots:
            key = tuple(s.qubits[i] for _, i in cols) if self.bits else s.raw
            counts[key] = counts.get(key, 0) + 1
        return counts

    def ranked(self, keep=None):
        """The outcomes, most frequent first, ties by outcome."""
        return sorted(self.counts(keep).items(),
                      key=lambda kv: (-kv[1], kv[0]))

    def show(self, keep=None, rows=None, width=40):
        """Print it, every outcome unless `rows` caps them."""
        if not self.shots:
            return
        cols = self.columns(keep)
        if self.bits:
            head = [q for q, _ in cols]
            cell = str
        else:
            head = [f"u{u}" for u in self.units]
            cell = hex

        ranked = self.ranked(keep)
        pad = [max([len(head[c])] + [len(cell(k[c])) for k, _ in ranked])
               for c in range(len(head))]
        top = max(c for _, c in ranked)
        shown = len(ranked) if rows is None else rows

        print("  " + " ".join(h.rjust(w) for h, w in zip(head, pad)))
        for key, c in ranked[:shown]:
            row = " ".join(cell(v).rjust(w) for v, w in zip(key, pad))
            print(f"  {row}  {tally(c, len(self), top, width)}")
        rest = ranked[shown:]
        if rest:
            print(f"  ... {len(rest)} more outcomes, "
                  f"{sum(c for _, c in rest)} shots")

    def write(self, f_out):
        """The run as text: every committed word and the qubit map."""
        head = [f"u{u}" for u in self.units]
        pad = max([len(h) for h in head]
                  + [len(f"0x{w:x}") for s in self.shots for w in s.raw])
        with open(f_out, "w") as f:
            f.write("# qpx shots: the words as the units committed them, and\n"
                    "# where each named qubit's bit sits. One row is one\n"
                    "# shot; shot k is the same shot on every unit.\n\n")
            f.write(".qubits\n# name  unit  bit\n")
            for q, u, b in self.bits:
                f.write(f"  {q:<6}{self.units[u]:<6}{b}\n")
            f.write("\n.shots\n# "
                    + " ".join(h.rjust(pad) for h in head) + "\n")
            for s in self.shots:
                f.write("  " + " ".join(f"0x{w:x}".rjust(pad)
                                        for w in s.raw) + "\n")
