#!/usr/bin/env python3
# SPDX-License-Identifier: GPL-2.0-only
"""Conformance for a QCP endpoint: ./test.py ../../build/qcp-generic/qcp-stub

The argument is a command that takes --port; it runs on a private port.
"""

import socket
import struct
import subprocess
import sys
import time

PORT = 14223
# "QAB2", the magic of one unit's image.
QAB_MAGIC = 0x32424151

passed = 0
failed = 0


def check(name, want, got):
    global passed, failed
    if want == got:
        passed += 1
        print(f"  ok    {name}")
    else:
        failed += 1
        print(f"  FAIL  {name}: expected [{want}], got [{got}]")


class Session:
    """One connection, which is one session."""

    def __init__(self, port=PORT, greet=True):
        self.sock = socket.create_connection(("127.0.0.1", port), timeout=2)
        self.buf = b""
        self.greeting = self.ask("hello") if greet else None

    def close(self):
        self.sock.close()

    def line(self):
        while b"\n" not in self.buf:
            more = self.sock.recv(4096)
            if not more:
                return None
            self.buf += more
        line, self.buf = self.buf.split(b"\n", 1)
        return line.decode()

    def body(self, n):
        while len(self.buf) < n:
            more = self.sock.recv(4096)
            if not more:
                break
            self.buf += more
        out, self.buf = self.buf[:n], self.buf[n:]
        return out

    def ask(self, line, body=b""):
        self.sock.sendall(line.encode() + b"\n" + body)
        return self.line()

    def raw(self, data):
        self.sock.sendall(data)
        return self.line()


def qab(words=4, magic=QAB_MAGIC, unit=0):
    return struct.pack("<I8sI", magic, b"stub", unit) + b"\x00" * (words * 4)


def field(line, name):
    """One named field out of a stat or result line."""
    t = line.split()
    return t[t.index(name) + 1] if name in t else None


def head(line, n=2):
    return " ".join(line.split()[:n]) if line else line


def stream(s):
    """Read pushes up to the result: (words, contiguous, the result line)."""
    got, nxt, contiguous = 0, 0, True
    while True:
        line = s.line()
        t = line.split() if line else []
        if not t or t[0] != "shots":
            return got, contiguous, line
        contiguous &= int(t[1]) == nxt
        nxt = int(t[1]) + int(t[2])
        got += len(s.body(int(t[2]) * 4)) // 4


def cases():
    s = Session()
    check("hello names the implementation", "ok qcp-stub", head(s.greeting))
    check("hello names the unit", "0", field(s.greeting, "unit"))
    check("the first session owns", "owner", field(s.greeting, "role"))

    check("ping answers bare", "ok", s.ask("ping"))
    check("an unknown keyword is ENOSYS", "err ENOSYS", head(s.ask("nosuchop")))

    st = s.ask("stat")
    check("stat is answered", "ok", st.split()[0])
    check("stat names a status", "halted", field(st, "status"))
    check("stat names a fault", "none", field(st, "fault"))
    check("stat reports t0", "1", field(st, "t0"))

    image = qab(words=0, magic=0)
    check("a bad image is EINVAL", "err EINVAL",
          head(s.ask(f"load {len(image)}", image)))
    image = qab(words=16)
    check("load reports the words", "ok loaded 16 words",
          s.ask(f"load {len(image)}", image))

    check("arm checks its arguments", "err EINVAL", head(s.ask("arm 100")))
    check("arm is answered", "ok", s.ask("arm 100 8"))
    got, contiguous, pushed = stream(s)
    check("a run streams its shots", 8, got)
    check("a run pushes its result", "result", head(pushed, 1))
    check("the push carries the shot count", "8", field(pushed, "shots"))

    # A batch longer than one drain arrives as several pushes, in order.
    check("a full batch arms", "ok", s.ask("arm 100 1024"))
    got, contiguous, pushed = stream(s)
    check("a long run streams every word", 1024, got)
    check("the stream is contiguous", True, contiguous)
    check("the result ends the stream", "1024", field(pushed, "shots"))

    o = Session()
    check("a second session observes", "observer", field(o.greeting, "role"))
    check("an observer may ping", "ok", o.ask("ping"))
    check("an observer may stat", "ok", o.ask("stat").split()[0])
    check("an observer may not arm", "err EBUSY", head(o.ask("arm 100 8")))

    s.ask("arm 100 8")
    stream(s)
    check("the stream goes to the owner alone", "ok", o.ask("ping"))

    third = Session(greet=False)
    check("a third session is turned away", "err EBUSY", head(third.line()))
    third.close()
    o.close()

    check("an oversized body is EMSGSIZE", "err EMSGSIZE",
          head(s.ask("load 99999")))
    s.close()

    s = Session()
    check("an overlong line is EPROTO", "err EPROTO",
          head(s.raw(b"a" * 300 + b"\n")))
    s.close()

    s = Session(greet=False)
    check("an op before hello is EPROTO", "err EPROTO", head(s.ask("ping")))
    s.close()

    s = Session()
    check("a second hello is EPROTO", "err EPROTO", head(s.ask("hello")))
    s.close()

    s = Session()
    check("halt is answered", "ok", s.ask("halt"))
    check("and then the session ends", None, s.line())
    s.close()


def run(cmd):
    srv = subprocess.Popen(cmd + ["--port", str(PORT)],
                           stderr=subprocess.DEVNULL)
    for _ in range(50):
        try:
            socket.create_connection(("127.0.0.1", PORT), timeout=0.2).close()
            break
        except OSError:
            time.sleep(0.1)
    else:
        print("endpoint did not listen")
        srv.kill()
        return 1

    try:
        cases()
    finally:
        srv.terminate()
        try:
            srv.wait(timeout=5)
        except subprocess.TimeoutExpired:
            srv.kill()

    print(f"\n{passed} passed, {failed} failed")
    return 1 if failed else 0


if __name__ == "__main__":
    if len(sys.argv) < 2:
        print(f"usage: {sys.argv[0]} <endpoint command>", file=sys.stderr)
        sys.exit(2)
    sys.exit(run(sys.argv[1:]))
