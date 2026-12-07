# SPDX-License-Identifier: GPL-2.0-only
"""The .qab container; the constants come from the generated qpx_ee_qab module."""

import struct
from pathlib import Path

from qpx.lib import die, say

try:
    import qpx_ee_qab as QAB
except ImportError:
    die("qpx_ee_qab.py has not been generated; run 'make qpx'")


_UNIT_HEADER = struct.Struct(f"<I{QAB.QAB_MACHINE_LEN}sI")


def _chunks(data, at, end):
    """Walk a chunk stream: (type, payload offset, size) in order."""
    while at + 8 <= end:
        typ, size = struct.unpack_from("<II", data, at)
        body = at + 8
        if body + size > end:
            return
        yield typ, body, size
        at = body + size
        at += -at % 4


class QabImage:
    """One unit's program: the bytes a LOAD carries and their sections."""

    def __init__(self, unit, data, name):
        self.unit = unit
        self.data = data
        self.name = name
        self.expected = self._unittest()
        self.results = self._resultmap()

    def __len__(self):
        return len(self.data)

    def named(self, result):
        """The result word as named qubit bits, '' without a map."""
        if not self.results:
            return ""
        return ", " + " ".join(f"{q}={result >> b & 1}"
                               for b, q in sorted(self.results.items()))

    def _unittest(self):
        """The declared expectations, {name: value}; {} if none."""
        for typ, off, _ in _chunks(self.data, _UNIT_HEADER.size,
                                   len(self.data)):
            if typ != QAB.SEC_UNITTEST:
                continue
            count = struct.unpack_from("<I", self.data, off)[0]
            entries = (struct.unpack_from("<II", self.data, off + 4 + i * 8)
                       for i in range(count))
            return {QAB.UT_NAME[k].lower(): v for k, v in entries
                    if k in QAB.UT_NAME}
        return {}

    def _resultmap(self):
        """The l-bit -> qubit map, {} if none."""
        for typ, off, _ in _chunks(self.data, _UNIT_HEADER.size,
                                   len(self.data)):
            if typ != QAB.SEC_RESULTMAP:
                continue
            count = struct.unpack_from("<I", self.data, off)[0]
            at, out = off + 4, {}
            for _ in range(count):
                bit, ln = struct.unpack_from("<II", self.data, at)
                out[bit] = self.data[at + 8:at + 8 + ln].decode()
                at = (at + 8 + ln + 3) & ~3
            return out
        return {}


class Qab:
    """The container file at f_qab: `data` as read, `images` by unit."""

    def __init__(self, f_qab):
        self.f_qab = f_qab
        self.name = Path(f_qab).name
        try:
            self.data = Path(f_qab).read_bytes()
        except OSError as err:
            die(f"{f_qab}: {err.strerror}")
        try:
            images = self._images(self.data, self.name)
        except (struct.error, UnicodeDecodeError):
            die(f"{f_qab}: truncated or corrupt qab container")
        self.images = sorted(images, key=lambda i: i.unit)
        if not self.images:
            die(f"{f_qab}: not a qab container")

    def for_unit(self, expected):
        """The image for unit `expected`; None selects a lone image."""
        if expected is None:
            if len(self.images) != 1:
                say(f"{self.f_qab} covers {len(self.images)} units; "
                    f"address a unit by id")
                return None
            return self.images[0]
        for img in self.images:
            if img.unit == expected:
                return img
        covered = ", ".join(str(i.unit) for i in self.images)
        say(f"{self.f_qab} has no program for unit {expected} "
            f"(covers {covered})")
        return None

    @staticmethod
    def _image(data, name):
        """The unit image `data` is, or None."""
        if len(data) < _UNIT_HEADER.size:
            return None
        magic, machine, unit = _UNIT_HEADER.unpack_from(data)
        if magic != QAB.QAB_UNIT_MAGIC:
            return None
        machine = machine.rstrip(b"\0").decode(errors="replace")
        if machine != QAB.QAB_MACHINE:
            die(f"{name}: unit {unit} is built for machine '{machine}', "
                f"not '{QAB.QAB_MACHINE}'")
        return QabImage(unit, data, name)

    @staticmethod
    def _images(data, name):
        """A system's unit images, or the one the file is."""
        if len(data) < 4:
            return []
        magic = struct.unpack_from("<I", data)[0]
        if magic == QAB.QAB_UNIT_MAGIC:
            image = Qab._image(data, name)
            return [] if image is None else [image]
        if magic != QAB.QAB_MAGIC:
            return []
        out = []
        for typ, off, size in _chunks(data, 4, len(data)):
            if typ != QAB.SYS_UNIT:
                continue
            image = Qab._image(data[off:off + size], name)
            if image is not None:
                out.append(image)
        return out
