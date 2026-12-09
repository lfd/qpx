# SPDX-License-Identifier: GPL-2.0-only
"""The host network of a simulated system: a tap per unit on one bridge,
and a dnsmasq on the bridge that leases each unit its address and serves
the TFTP root.

The system's [sim] section names the taps and the bridge. Calls sudo itself.
"""

import getpass
import grp
import ipaddress
import os
import shutil
import subprocess
import time
from pathlib import Path

from qpx.lib import die, say


def exists(dev):
    return Path("/sys/class/net", dev).exists()


def sudo(*a, check=True):
    try:
        ret = subprocess.run(["sudo", *a]).returncode
    except OSError as err:
        die(f"sudo: {err.strerror}")
    if check and ret:
        die(f"{' '.join(a)}: failed with {ret}")
    return ret


def ip(*a, check=True):
    return sudo("ip", *a, check=check)


# By its command line: the pid file goes with the build directory.
def dnsmasq_pids(f_net):
    arg = f"--conf-file={(f_net / 'dnsmasq.conf').resolve()}".encode()
    pids = []
    for f_cmd in Path("/proc").glob("[0-9]*/cmdline"):
        try:
            cmd = f_cmd.read_bytes().split(b"\0")
        except OSError:
            continue
        if Path(cmd[0].decode(errors="replace")).name == "dnsmasq" and arg in cmd:
            pids.append(int(f_cmd.parent.name))
    return pids


def dnsmasq_stop(f_net):
    pids = dnsmasq_pids(f_net)
    if not pids:
        return
    sudo("kill", *map(str, pids), check=False)
    for _ in range(50):
        if not dnsmasq_pids(f_net):
            say(f"dnsmasq {' '.join(map(str, pids))} stopped")
            return
        time.sleep(0.1)
    die(f"dnsmasq {' '.join(map(str, pids))} does not stop")


def dnsmasq_start(system, f_net, f_tftp):
    br = system.bridge
    dnsmasq = shutil.which("dnsmasq")
    if dnsmasq is None:
        die("no dnsmasq on the PATH - enter the dev shell first")
    try:
        net = ipaddress.ip_interface(br.address).network
    except ValueError:
        die(f"[sim.bridge] address wants ip/prefix, not {br.address!r}")

    f_net.mkdir(parents=True, exist_ok=True)
    f_tftp.mkdir(parents=True, exist_ok=True)
    f_net = f_net.resolve()
    f_conf = f_net / "dnsmasq.conf"
    conf = [
        "port=0",
        f"interface={br.name}",
        "bind-interfaces",
        f"dhcp-range={net.network_address},static,{net.netmask}",
        "dhcp-authoritative",
        f"dhcp-leasefile={f_net / 'dnsmasq.leases'}",
        "enable-tftp",
        f"tftp-root={f_tftp.resolve()}",
        f"pid-file={f_net / 'dnsmasq.pid'}",
        f"log-facility={f_net / 'dnsmasq.log'}",
        f"user={getpass.getuser()}",
        f"group={grp.getgrgid(os.getgid()).gr_name}",
    ]
    conf += [f"dhcp-host={u.mac},{u.ip}" for u in system.units]
    f_conf.write_text("\n".join(conf) + "\n")
    sudo(dnsmasq, f"--conf-file={f_conf}")
    say(f"dnsmasq {' '.join(map(str, dnsmasq_pids(f_net)))} on {br.name}, "
        f"{len(system.units)} leases, TFTP from {f_tftp}")


def taps(system):
    if system.bridge is None:
        die(f"{system.f_system}: no [sim.bridge] for the taps of the units")
    names = [u.tap for u in system.units]
    if None in names:
        die(f"{system.f_system}: no [sim.units] to name the taps")
    return names


def up(system, f_net, f_tftp):
    """The bridge, the taps and a fresh dnsmasq; what is there is taken over."""
    names = taps(system)
    br = system.bridge
    if not exists(br.name):
        ip("link", "add", br.name, "type", "bridge")
    for t in names:
        if not exists(t):
            ip("tuntap", "add", "mode", "tap", "user", getpass.getuser(),
               "name", t)
        ip("link", "set", t, "master", br.name)
        ip("link", "set", t, "up")
    ip("addr", "replace", br.address, "dev", br.name)
    ip("link", "set", br.name, "up")
    say(f"{br.name} up at {br.address}, {len(names)} taps")
    dnsmasq_stop(f_net)
    dnsmasq_start(system, f_net, f_tftp)


def down(system, f_net):
    dnsmasq_stop(f_net)
    for t in taps(system):
        if exists(t):
            ip("link", "del", t, check=False)
    if exists(system.bridge.name):
        ip("link", "del", system.bridge.name, check=False)
        say(f"{system.bridge.name} and its taps removed")
