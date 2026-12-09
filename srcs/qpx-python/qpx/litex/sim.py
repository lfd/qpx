#
# The simulated QPX system, derived from LiteX's litex_sim.py.
#
# Copyright (c) 2015-2020 Florent Kermarrec <florent@enjoy-digital.fr>
# Copyright (c) 2020 Antmicro <www.antmicro.com>
# Copyright (c) 2017 Pierre-Olivier Vauboin <po@lambdaconcept>
# Copyright (c) 2023 Victor Suarez Rovere <suarezvictor@gmail.com>
# Copyright (c) 2026 Aoba Fujino <41146f@gmail.com>
# SPDX-License-Identifier: BSD-2-Clause

import os
import subprocess

from migen import *

from litex.build.generic_platform import *
from litex.build.sim              import SimPlatform
from litex.build.sim.platform     import SimFinish
from litex.build.sim.config       import SimConfig
from litex.build.sim.qemu.cosim   import qemu_add_args, qemu_configure, qemu_add_sim_modules
from litex.build.sim.qemu.cosim   import qemu_add_shared_ram, qemu_command, qemu_spawn_when_bridge_ready

from litex.soc.integration.common   import *
from litex.soc.integration.builder  import *
from litex.soc.integration.soc      import *

from liteeth.phy.model import LiteEthPHYModel
from liteeth.mac       import LiteEthMAC

from qpx.litex        import cpu as qpx_cpu
from qpx.litex.engine import add_qpx, add_qpx_sources, qpx_ro_in_slots
from qpx.lib          import IDENTITY_PAGE, add_system_arg, read_system

# IOs ----------------------------------------------------------------------------------------------

def _make_io(system, variant):
    slots = system.unit.variants[variant]
    qpx_channels = len(slots)
    qpx_ro_count = len(qpx_ro_in_slots(slots))
    io = [
        ("qpx_clk", 0, Pins(1)),
        ("qpx_t0", 0, Pins(1)),
        ("sys_clk", 0, Pins(1)),
        ("sys_rst", 0, Pins(1)),

        # QPX state mirror: this unit's own global segment out, and the
        # committed view of every unit's segment in. The qpx C module
        # exchanges them with the configured D_pub; slices beyond the system
        # read zero.
        ("qpx_link", 0,
            Subsignal("seg_out", Pins(32)),
            *[Subsignal(f"shadow_{u}", Pins(32))
              for u in range(system.segments)],
        ),

        # The per-unit channel seam: what played and what each channel is,
        # outward; the discriminated results, inward. One group, because a
        # capture's arm is the fire reported here. Every field is 32 bits
        # so the C module's pointer type is stable: Verilator picks
        # uint8/16/32 by width, and a narrower pad reads its neighbours.
        ("qpx_chan", 0,
            Subsignal("valid", Pins(32)),
            *[Subsignal(f"prof_{c}", Pins(32))
              for c in range(qpx_channels)],
            *[Subsignal(f"frame_{c}", Pins(32))
              for c in range(qpx_channels)],
            Subsignal("tick_lo", Pins(32)),
            Subsignal("tick_hi", Pins(32)),
            Subsignal("busy", Pins(32)),
            *[Subsignal(f"ro_result_{k}", Pins(32))
              for k in range(qpx_ro_count)],
            *[Subsignal(f"ro_valid_{k}", Pins(32))
              for k in range(qpx_ro_count)],
        ),

        ("serial", 0,
            Subsignal("source_valid", Pins(1)),
            Subsignal("source_ready", Pins(1)),
            Subsignal("source_data",  Pins(8)),
            Subsignal("sink_valid",   Pins(1)),
            Subsignal("sink_ready",   Pins(1)),
            Subsignal("sink_data",    Pins(8)),
        ),

        # A second serial line, so the host bridge does not have to take
        # the console's. A board has one wire and must choose; here the
        # pads cost nothing.
        ("uartbone", 0,
            Subsignal("source_valid", Pins(1)),
            Subsignal("source_ready", Pins(1)),
            Subsignal("source_data",  Pins(8)),
            Subsignal("sink_valid",   Pins(1)),
            Subsignal("sink_ready",   Pins(1)),
            Subsignal("sink_data",    Pins(8)),
        ),

        # Ethernet (Stream Endpoint).
        ("eth", 0,
            Subsignal("source_valid", Pins(1)),
            Subsignal("source_ready", Pins(1)),
            Subsignal("source_data",  Pins(8)),
            Subsignal("sink_valid",   Pins(1)),
            Subsignal("sink_ready",   Pins(1)),
            Subsignal("sink_data",    Pins(8)),
        ),

        # JTAG.
        ("jtag", 0,
            Subsignal("tck", Pins(1)),
            Subsignal("tms", Pins(1)),
            Subsignal("tdi", Pins(1)),
            Subsignal("tdo", Pins(1)),
            Subsignal("ntrst", Pins(1)),
        ),
    ]
    return io

# Platform -----------------------------------------------------------------------------------------

class Platform(SimPlatform):
    def __init__(self, system, variant):
        SimPlatform.__init__(self, "SIM", _make_io(system, variant))

# Simulation SoC -----------------------------------------------------------------------------------

class SimSoC(SoCCore):
    def __init__(self,
        platform               = None,
        with_sdram             = False,
        with_ethernet          = False,
        with_uartbone          = False,
        sdram_module           = "MT48LC16M16",
        sdram_init             = [],
        sdram_data_width       = 32,
        sdram_verbosity        = 0,
        with_jtag              = False,
        min_l2_data_width      = 128,
        l2_bursting            = False,
        l2_refill_bypass       = False,
        qpx_clk                = None,
        qpx_t0                 = None,
        qpx_system             = None,
        qpx_variant            = None,
        sys_clk_freq           = None,
        **kwargs):

        if (not isinstance(min_l2_data_width, int) or min_l2_data_width < 32 or
            min_l2_data_width & (min_l2_data_width - 1)):
            raise ValueError("min_l2_data_width must be a power of two of at least 32 bits.")

        # Platform ---------------------------------------------------------------------------------
        if platform is None:
            raise ValueError("SimSoC needs a platform; its pad counts come "
                             "from the system, never from a default")

        # Parameters -------------------------------------------------------------------------------
        # Derived from the system's tick_hz in main(), never defaulted here: it
        # reaches the DTS as clock-frequency and timebase-frequency, so a
        # guess would put a wrong second into the kernel's hands.
        if sys_clk_freq is None:
            raise ValueError("SimSoC needs sys_clk_freq; it comes from "
                             "the system and --qpx-clk-ratio")

        # CRG --------------------------------------------------------------------------------------
        self.crg = CRG(platform.request("sys_clk", 0))

        # QPX clock domain -------------------------------------------------------------------------
        # The clock is one net shared by every unit. The engine generates its
        # own power-on reset; the hub's T=0 line is separate (qpx_t0, wired
        # to the cpu after SoCCore).
        if qpx_clk is not None:
            self.clock_domains.cd_qpx = ClockDomain("qpx")
            self.comb += self.cd_qpx.clk.eq(qpx_clk)

        # SoCCore ----------------------------------------------------------------------------------
        SoCCore.__init__(self, platform, clk_freq=sys_clk_freq,
            ident = "LiteX Simulation",
            uart_pads = platform.request("serial", 0),
            **kwargs)

        # UARTBone ---------------------------------------------------------------------------------
        # A host bridge, on its own line so the console keeps hers: reach it
        # with litex_server --uart --uart-port=socket://localhost:<port>.
        if with_uartbone:
            from litex.soc.cores.uart import RS232PHYModel, UARTBone
            self.uartbone_phy = RS232PHYModel(platform.request("uartbone", 0))
            self.uartbone     = UARTBone(
                phy           = self.uartbone_phy,
                clk_freq      = sys_clk_freq,
                address_width = self.bus.address_width)
            self.bus.add_master(name="uartbone", master=self.uartbone.wishbone)

        # BIOS Config ------------------------------------------------------------------------------
        # Trimmed for simulation. --sdram-init already sets SDRAM_TEST_DISABLE
        # to skip the memtest, so the remaining boot-time cost is the BIOS's
        # own waits:
        #   NO_DELAYS   - zero the serialboot ACK/CMD timeouts (a quarter-second
        #                 of simulated cycles each) so it falls straight through
        #                 to netboot.
        #   NO_CRC      - skip the BIOS ROM CRC pass.
        #   NO_BUILD_TIME - reproducible BIOS (no timestamp), avoids rebuilds.
        # NO_PROMPT is left off so the BIOS prompt stays available on a boot
        # failure; the success path never reaches it.
        #self.add_config("BIOS_NO_PROMPT")
        self.add_config("BIOS_NO_DELAYS")
        self.add_config("BIOS_NO_BUILD_TIME")
        self.add_config("BIOS_NO_CRC")

        # QPX Execution Engine --------------------------------------------------------------------
        # This unit's engine: the window as a Wishbone slave, run done on the
        # PLIC, and the seams routed to this unit's pads, where the qpx C
        # module exchanges them. The C module owns the delays, so nothing is
        # cross-wired in the gateware top.
        if qpx_variant is not None:
            # Where nothing drives an engine clock of its own, the engine
            # runs in the sys domain: the netlist's crossings then have the
            # same net on both sides, which is sound.
            add_qpx(self, qpx_system, qpx_variant,
                qpx_cd = "qpx" if qpx_clk is not None else "sys")

            link = platform.request("qpx_link", 0)
            self.comb += link.seg_out.eq(self.qpx.seg_out)
            for u, shadow in enumerate(self.qpx.shadows_in):
                self.comb += shadow.eq(getattr(link, f"shadow_{u}"))
            if qpx_t0 is not None:
                self.comb += self.qpx.t0.eq(qpx_t0)

            ev = platform.request("qpx_chan", 0)
            self.comb += [
                ev.valid[c].eq(v)
                for c, v in enumerate(self.qpx.event_valid)]
            self.comb += [
                getattr(ev, f"prof_{c}").eq(p)
                for c, p in enumerate(self.qpx.event_prof)]
            self.comb += [
                getattr(ev, f"frame_{c}").eq(p)
                for c, p in enumerate(self.qpx.event_frame)]
            self.comb += ev.tick_lo.eq(self.qpx.event_tick[:32])
            self.comb += ev.tick_hi.eq(self.qpx.event_tick[32:])

            # The results and busy lines the qpx module drives back.
            self.comb += [self.qpx.ro_result[k].eq(getattr(ev, f"ro_result_{k}"))
                for k in range(len(self.qpx.ro_result))]
            self.comb += [self.qpx.ro_valid[k].eq(getattr(ev, f"ro_valid_{k}"))
                for k in range(len(self.qpx.ro_valid))]
            self.comb += self.qpx.busy.eq(ev.busy)

        # SDRAM ------------------------------------------------------------------------------------
        if not self.integrated_main_ram_size and with_sdram:
            from litedram           import modules as litedram_modules
            from litedram.phy.model import sdram_module_nphases
            from litedram.phy.model import SDRAMPHYModel

            sdram_clk_freq = int(100e6) # FIXME: use 100MHz timings
            sdram_module_cls = getattr(litedram_modules, sdram_module)
            sdram_rate       = "1:{}".format(sdram_module_nphases[sdram_module_cls.memtype])
            sdram_module     = sdram_module_cls(sdram_clk_freq, sdram_rate)
            self.sdrphy = SDRAMPHYModel(
                module     = sdram_module,
                data_width = sdram_data_width,
                clk_freq   = sdram_clk_freq,
                verbosity  = sdram_verbosity,
                init       = sdram_init)
            self.add_sdram("sdram",
                phy                     = self.sdrphy,
                module                  = sdram_module,
                l2_cache_size           = kwargs.get("l2_size", 8192),
                l2_cache_min_data_width = min_l2_data_width,
                l2_cache_bursting       = l2_bursting,
                l2_cache_refill_bypass  = l2_refill_bypass,
                l2_cache_reverse        = False,
            )

        if sdram_init != []:
            # Skip the memtest to avoid corrupting pre-initialized contents.
            self.add_constant("SDRAM_TEST_DISABLE")
        else:
            # Reduce memtest size for simulation speedup
            self.add_constant("MEMTEST_DATA_SIZE", 8*1024)
            self.add_constant("MEMTEST_ADDR_SIZE", 8*1024)

        # Ethernet ---------------------------------------------------------------------------------
        if with_ethernet:
            self.ethphy = LiteEthPHYModel(self.platform.request("eth", 0))
            self.add_constant("HW_PREAMBLE_CRC");

            self.ethmac = ethmac = LiteEthMAC(
                phy        = self.ethphy,
                dw         = 32,
                interface  = "wishbone",
                endianness = self.cpu.endianness,
                nrxslots   = 8,
            )
            ethmac_rx_region_size = ethmac.rx_slots.constant*ethmac.slot_size.constant
            ethmac_tx_region_size = ethmac.tx_slots.constant*ethmac.slot_size.constant
            ethmac_region_size    = ethmac_rx_region_size + ethmac_tx_region_size
            self.bus.add_region("ethmac", SoCRegion(
                origin = self.mem_map.get("ethmac", None),
                size   = ethmac_region_size,
                linker = True,
                cached = False,
            ))
            # Not linker regions: VexiiRiscv only generates PMAs for regions
            # forwarded to it, and linker regions are filtered out. Without a
            # PMA every buffer access raises a store/load access fault.
            ethmac_rx_region = SoCRegion(
                origin = self.bus.regions["ethmac"].origin + 0,
                size   = ethmac_rx_region_size,
                cached = False,
            )
            self.bus.add_slave(name="ethmac_rx", slave=ethmac.bus_rx, region=ethmac_rx_region)
            ethmac_tx_region = SoCRegion(
                origin = self.bus.regions["ethmac"].origin + ethmac_rx_region_size,
                size   = ethmac_tx_region_size,
                cached = False,
            )
            self.bus.add_slave(name="ethmac_tx", slave=ethmac.bus_tx, region=ethmac_tx_region)

            # Add IRQs (if enabled).
            if self.irq.enabled:
                self.irq.add("ethmac", use_loc_if_exists=True)

            # Avoid software reset of the simulated Ethernet PHY.
            self.add_constant("ETH_PHY_NO_RESET")

            self.add_constant("ETH_UDP_BROADCAST")
            self.add_constant("ETH_WITH_DHCP")

        # Sim Finish -------------------------------------------------------------------------------
        # Software-triggered $finish; any unit ends the whole simulation.
        self.sim_finish = SimFinish()

        # JTAG -------------------------------------------------------------------------------------
        if with_jtag:
            jtag_pads = platform.request("jtag", 0)
            self.cpu.add_jtag(jtag_pads)

# Build --------------------------------------------------------------------------------------------

def generate_gtkw_savefile(builder, vns, trace_fst):
    from litex.build.sim import gtkwave as gtkw
    dumpfile = os.path.join(builder.gateware_dir, "sim.{}".format("fst" if trace_fst else "vcd"))
    savefile = os.path.join(builder.gateware_dir, "sim.gtkw")
    soc = builder.soc

    with gtkw.GTKWSave(vns, savefile=savefile, dumpfile=dumpfile) as save:
        save.clocks()
        save.fsm_states(soc)
        if "main_ram" in soc.bus.slaves.keys():
            save.add(soc.bus.slaves["main_ram"], mappers=[gtkw.wishbone_sorter(), gtkw.wishbone_colorer()])

        if hasattr(soc, "sdrphy"):
            # all dfi signals
            save.add(soc.sdrphy.dfi, mappers=[gtkw.dfi_sorter(), gtkw.dfi_in_phase_colorer()])

            # each phase in separate group
            with save.gtkw.group("dfi phaseX", closed=True):
                for i, phase in enumerate(soc.sdrphy.dfi.phases):
                    save.add(phase, group_name="dfi p{}".format(i), mappers=[
                        gtkw.dfi_sorter(phases=False),
                        gtkw.dfi_in_phase_colorer(),
                    ])

            # only dfi command/data signals
            def dfi_group(name, suffixes):
                save.add(soc.sdrphy.dfi, group_name=name, mappers=[
                    gtkw.regex_filter(gtkw.suffixes2re(suffixes)),
                    gtkw.dfi_sorter(),
                    gtkw.dfi_per_phase_colorer(),
                ])

            dfi_group("dfi commands", ["cas_n", "ras_n", "we_n"])
            dfi_group("dfi commands", ["wrdata"])
            dfi_group("dfi commands", ["wrdata_mask"])
            dfi_group("dfi commands", ["rddata"])

def sim_args(parser):
    # ROM / RAM.
    parser.add_argument("--rom-init",             default=None,            help="ROM init file (.bin or .json).")
    parser.add_argument("--ram-init",             default=None,            help="RAM init file (.bin or .json).")

    # Unit count, d_pub, the hub port and the QPX clock come from the system.
    add_system_arg(parser)
    parser.add_argument("--build-dir", default="build", help="Where the engine's netlists are and the simulator lands.")
    parser.add_argument("--qpx-clk-ratio", type=int, default=4, help="QPX clock as a multiple of the sys clock. The QPX clock is the system's tick_hz, so this is what the sys clock is divided down from it; it also sets the simulation timebase, so every step costs proportionally (default: 4).")
    parser.add_argument("--cpu-hz", type=int, default=None, help="The rate the simulation reaches, which the BIOS counts its waits and timeouts against; the clock of the SoC if unset.")
    parser.add_argument("--qpx-vsim", default=None, help="Directory holding the qpx sim module (see the qpx tree's srcs/qpx-vsim); it is built from there rather than from LiteX.")

    # UART.
    parser.add_argument("--uart-tcp",      action="store_true",            help="Use serial2tcp external module for UART.")
    parser.add_argument("--uart-tcp-port", type=int, default=2000,         help="TCP base port for the consoles; unit i listens on base+i (default: 2000).")
    parser.add_argument("--uartbone-tcp-port", type=int, default=3000,     help="TCP base port for the host bridges; unit i listens on base+i (default: 3000).")
    parser.add_argument("--uart-pty",      action="store_true",            help="Create a PTY bridged to the UART TCP port (requires socat); with --uart-name=crossover+uartbone, litex_server --uart on this PTY is a host bridge.")
    parser.add_argument("--uart-pty-path", default="/tmp/litex_pty0",      help="Path for UART PTY (default: /tmp/litex_pty0).")

    # DRAM.
    parser.add_argument("--with-sdram",           action="store_true",     help="Enable SDRAM support.")
    parser.add_argument("--sdram-module",         default="MT48LC16M16",   help="Select SDRAM chip.")
    parser.add_argument("--sdram-data-width",     default=32,              help="Set SDRAM chip data width.")
    parser.add_argument("--sdram-init",           default=None,            help="SDRAM init file (.bin or .json).")
    parser.add_argument("--sdram-verbosity",      default=0,               help="Set SDRAM checker verbosity.")
    parser.add_argument("--min-l2-data-width",    default=128, type=int,   help="Minimum SDRAM L2 refill width in bits (power of two, at least 32).")
    parser.add_argument("--l2-bursting",          action="store_true",     help="Enable the same-line SDRAM L2 read-burst fast path.")
    parser.add_argument("--l2-refill-bypass",     action="store_true",     help="Acknowledge SDRAM L2 read misses directly from refill data.")

    # Ethernet.
    parser.add_argument("--with-ethernet",        action="store_true",     help="Enable Ethernet support.")

    # JTAG
    parser.add_argument("--with-jtagremote",      action="store_true", help="Enable jtagremote support")

    # QEMU co-simulation.
    qemu_add_args(parser)

    # Debug/Waveform.
    parser.add_argument("--sim-debug",            action="store_true",     help="Add simulation debugging modules.")
    parser.add_argument("--sim-speed",            action="store_true",     help="Report effective simulated sys_clk speed.")
    parser.add_argument("--sim-speed-interval",   default=5.0, type=float, help="Set simulation speed report interval in seconds.")
    parser.add_argument("--non-interactive",      action="store_true",     help="Run simulation without user input.")

def main():
    from litex.build.parser import LiteXArgumentParser
    qpx_cpu.register()
    parser = LiteXArgumentParser(description="LiteX SoC Simulation utility")
    parser.set_platform(SimPlatform)
    sim_args(parser)
    args = parser.parse_args()

    args.output_dir = os.path.abspath(args.output_dir or os.path.join(args.build_dir, "sim"))

    if args.with_sdram and args.integrated_main_ram_size is None and args.ram_init is not None:
        parser.error("--ram-init cannot be used with --with-sdram; use --sdram-init.")
    if args.sim_speed_interval <= 0:
        parser.error("--sim-speed-interval must be greater than 0.")

    soc_kwargs = soc_core_argdict(args)
    qemu_enabled = qemu_configure(args, parser, soc_kwargs)

    sim_config           = SimConfig()
    sim_speed_interfaces = []
    sim_speed_console    = False
    uart_pty_cmd         = None

    # Configuration --------------------------------------------------------------------------------

    # UART.
    uart_name     = soc_kwargs["uart_name"]
    with_uartbone = soc_kwargs.pop("with_uartbone", False) or uart_name in ["uartbone", "crossover+uartbone"]
    # The bridge has a line of its own here, so the console is never the one
    # that has to move: upstream's crossover is for a board with one wire.
    if uart_name in ["uartbone", "crossover+uartbone"]:
        soc_kwargs["uart_name"] = "sim"
    elif uart_name == "serial":
        soc_kwargs["uart_name"] = "sim"
    # The serial modules are bound per unit, in the unit loop below.


    system = read_system(args.system)
    f_verilog = os.path.join(args.build_dir, "qpx", "verilog")
    variant_names = [unit.variant for unit in system.units]
    unit_count = len(system.units)
    sim_config.unit_count = unit_count
    sim_config.unit_variant = variant_names

    # The system states the QPX clock (tick_hz), and the ratio says how the
    # sys clock sits under it. Only the ratio costs simulation time, so it
    # stays a knob; what the two of them pin is what the CPU is then told it
    # is, all the way into the DTS. An inexact division would be a sys clock
    # the system does not describe.
    tick_hz = system.tick_hz
    if tick_hz % args.qpx_clk_ratio:
        parser.error(f"tick_hz {tick_hz} is not a multiple of "
                     f"--qpx-clk-ratio {args.qpx_clk_ratio}")
    sys_clk_freq = tick_hz // args.qpx_clk_ratio
    soc_kwargs["sys_clk_freq"] = sys_clk_freq

    def make_platform(idx=0):
        return Platform(system, variant_names[idx])

    # A resource can only be requested once, so this throwaway gets its own.
    conf_soc = SimSoC(platform=make_platform(), **soc_kwargs)

    # ROM.
    if args.rom_init:
        soc_kwargs["integrated_rom_init"] = get_mem_data(args.rom_init,
            data_width = conf_soc.bus.data_width,
            endianness = conf_soc.cpu.endianness
        )

    # RAM / SDRAM.
    ram_boot_address = None
    main_ram_init = []

    def read_sdram_init(path):
        return get_mem_data(path,
            data_width = conf_soc.bus.data_width,
            endianness = conf_soc.cpu.endianness,
            offset     = conf_soc.mem_map["main_ram"]
        )
    shared_sdram_init = None
    if args.sdram_init is not None and "{unit}" not in args.sdram_init:
        shared_sdram_init = read_sdram_init(args.sdram_init)

    if args.integrated_main_ram_size:
        if args.ram_init is not None:
            main_ram_init = get_mem_data(args.ram_init,
                data_width = conf_soc.bus.data_width,
                endianness = conf_soc.cpu.endianness,
                offset     = conf_soc.mem_map["main_ram"]
            )
            if not args.qemu_shared_ram_enabled:
                soc_kwargs["integrated_main_ram_init"] = main_ram_init
            ram_boot_address = get_boot_address(args.ram_init)
    elif args.with_sdram:
        soc_kwargs["sdram_module"]     = args.sdram_module
        soc_kwargs["sdram_data_width"] = int(args.sdram_data_width)
        soc_kwargs["sdram_verbosity"]  = int(args.sdram_verbosity)
        soc_kwargs["min_l2_data_width"] = args.min_l2_data_width
        soc_kwargs["l2_bursting"] = args.l2_bursting
        soc_kwargs["l2_refill_bypass"] = args.l2_refill_bypass

    # Simulation speed reporting.
    if args.sim_speed:
        sim_config.add_clocker(("sim_perf_clk", -1), freq_hz=tick_hz)
        sim_config.add_module("sim_perf", sim_speed_interfaces, clocks=("sim_perf_clk", -1), args={
            "freq_hz"    : tick_hz,
            "interval_s" : args.sim_speed_interval,
            "console"    : sim_speed_console,
        })

    # Units -----------------------------------------------------------------------------------------
    # One port per unit, base plus unit id, so nothing has to be looked up:
    # by default the console of unit i is 2000+i and its host bridge 3000+i.
    JTAG_BASE_PORT             = 44853

    units     = []
    platforms = []

    for i in range(unit_count):
        platform = make_platform(i)
        # Only this unit's own variant of netlist.
        add_qpx_sources(platform, f_verilog, variant_names[i])
        qpx_clk  = platform.request("qpx_clk", 0)
        qpx_t0   = platform.request("qpx_t0", 0)

        # QEMU co-simulation bridge.
        if qemu_enabled:
            qemu_add_sim_modules(sim_config, args, parser, i)
        if args.sdram_init is not None and "{unit}" in args.sdram_init:
            unit_sdram_init = read_sdram_init(args.sdram_init.format(unit=i))
        elif shared_sdram_init is not None:
            unit_sdram_init = shared_sdram_init
        else:
            unit_sdram_init = []
        unit = SimSoC(
            platform               = platform,
            qpx_clk                = qpx_clk,
            qpx_t0                 = qpx_t0,
            qpx_system             = system,
            qpx_variant            = variant_names[i],
            sdram_init             = unit_sdram_init,
            with_sdram             = args.with_sdram,
            with_ethernet          = args.with_ethernet,
            with_uartbone          = with_uartbone,
            with_jtag              = args.with_jtagremote,
            **soc_kwargs,
        )
        if args.qemu_shared_ram_enabled:
            qemu_add_shared_ram(
                soc        = unit,
                args       = args,
                init_data  = unit_sdram_init,
                data_width = conf_soc.bus.data_width,
                idx        = i,
            )
        # QEMU's shared RAM is main_ram only from here on.
        if args.with_ethernet:
            ram = unit.bus.regions["main_ram"]
            unit.add_constant("QPX_IDENTITY_ADDR",
                              ram.origin + ram.size - IDENTITY_PAGE)
        if args.cpu_hz:
            unit.add_config("WALL_CLOCK_FREQUENCY", args.cpu_hz)
        sim_config.add_clocker(("sys_clk", i), freq_hz=sys_clk_freq)
        sim_config.add_clocker(("qpx_clk", i), freq_hz=tick_hz)

        if i == 0 and not (args.uart_tcp or args.uart_pty):
            sim_config.add_module("serial2console", ("serial", i))
            sim_speed_interfaces.append(("serial", i))
            sim_speed_console = True
        else:
            port = args.uart_tcp_port + i
            sim_config.add_module("serial2tcp", ("serial", i), clocks=("sys_clk", i), args={"port": port})
            # PTY (socat started when the simulation runs, stopped on exit).
            if i == 0 and args.uart_pty:
                pty_path = args.uart_pty_path
                uart_pty_cmd = ["socat", f"pty,link={pty_path},raw,echo=0", f"tcp:127.0.0.1:{port},forever,interval=0.1"]

        if with_uartbone:
            sim_config.add_module("serial2tcp", ("uartbone", i), clocks=("sys_clk", i),
                args={"port": args.uartbone_tcp_port + i})

        if args.with_jtagremote:
            sim_config.add_module("jtagremote", ("jtag", i), clocks=("sys_clk", i),
                args={"port": JTAG_BASE_PORT + i})

        if args.with_ethernet:
            tap = system.units[i].tap
            if tap is None:
                parser.error(f"{args.system}: no [sim.units] tap for unit {i}")
            # No address: the taps are bridged and the bridge carries it.
            sim_config.add_module("ethernet", ("eth", i), clocks=("sys_clk", i),
                args={"interface": tap})

        units.append(unit)
        platforms.append(platform)

    # One qpx module for the whole system: the T=0 line, every unit's link
    # seam (the state mirror, D_pub commit latency) and every unit's channel
    # seam (the played pulses leave Verilator through a single reader, so
    # the stream is ordered across units; readouts answer D_ro after their
    # arm). tickfirst, so T=0 is coherent before eval at the edge. One
    # control channel routes to the parts inside (doc/QCP.md).
    if hasattr(units[0], "qpx"):
        # The C module reads the system itself; the rest is what was built.
        qpx_args = {"config":   os.path.abspath(args.system),
                    "segments": system.segments,
                    "tick_hz":  tick_hz}
        sim_config.add_clocker(("qpx_clk", -1), freq_hz=tick_hz)
        sim_config.add_module("qpx",
            [("qpx_t0", i) for i in range(unit_count)] +
            [("qpx_link", i) for i in range(unit_count)] +
            [("qpx_chan", i) for i in range(unit_count)],
            clocks=("qpx_clk", -1), tickfirst=True,
            args=qpx_args)

    soc = units[0]

    if args.qemu_shared_ram_enabled and args.ram_init is not None:
        qemu_add_shared_ram(
            soc        = soc,
            args       = args,
            init_data  = main_ram_init,
            data_width = conf_soc.bus.data_width,
        )
    if ram_boot_address is not None:
        if ram_boot_address == 0:
            ram_boot_address = conf_soc.mem_map["main_ram"]
        soc.add_constant("ROM_BOOT_ADDRESS", ram_boot_address)
    # Build ------------------------------------------------------------------------------------------
    first_unit_of_variant = {}
    for i, name in enumerate(variant_names):
        first_unit_of_variant.setdefault(name, i)
    extra_variants = [
        (name, platforms[i], units[i])
        for name, i in first_unit_of_variant.items()
        if name != variant_names[0]
    ]

    platform  = platforms[0]
    qemu_proc = None
    socat_proc = None

    def pre_run_callback(vns):
        nonlocal qemu_proc, socat_proc
        if args.trace:
            generate_gtkw_savefile(builder, vns, args.trace_fst)
        if uart_pty_cmd is not None:
            try:
                socat_proc = subprocess.Popen(uart_pty_cmd)
                print(f"[qpx_sim] UART PTY created at: {args.uart_pty_path}")
            except FileNotFoundError:
                print("[qpx_sim] ERROR: 'socat' not found. Install socat or disable --uart-pty.")
            except Exception as e:
                print(f"[qpx_sim] ERROR: Failed to start socat for UART PTY: {e}")
        if qemu_enabled and not args.qemu_no_run:
            for i in range(unit_count):
                qemu_cmd = qemu_command(builder, units[i], args, i)
                print("[qpx_sim] QEMU command: {}".format(" ".join(qemu_cmd)))
                qemu_proc = qemu_spawn_when_bridge_ready(
                    cmd     = qemu_cmd,
                    host    = args.qemu_bind,
                    port    = args.qemu_port + i,
                    timeout = args.qemu_wait_timeout,
                )

    builder = Builder(soc, **parser.builder_argdict)
    try:
        builder.build(build=False, run=False)
        for unit in units[1:]:
            unit.init_rom(name="rom", contents=soc.rom.mem.init, auto_size=False)

        if args.sim_debug:
            trace_reset_on = int(float(args.trace_start)) > 0 or int(float(args.trace_end)) > 0
            platform.add_debug(soc, reset=1 if trace_reset_on else 0)
        else:
            soc.comb += platform.trace.eq(1)

        from litex.gen import LiteXContext
        LiteXContext.top = soc

        vsim = os.path.abspath(args.qpx_vsim) if args.qpx_vsim else None

        soc.platform.build(soc,
            build_dir        = builder.gateware_dir,
            build_name       = "sim",
            variant          = variant_names[0],
            extra_variants   = extra_variants,
            unit_designs     = [(i, variant_names[i], platforms[i], units[i]) for i in range(unit_count)],
            global_pads      = (["qpx_clk"] if hasattr(units[0].cpu, "qpx_event_valid") or hasattr(units[0], "qpx") else []) +
                                (["sim_perf_clk"] if args.sim_speed else []),
            sim_config       = sim_config,
            extra_mods       = [os.path.basename(vsim)] if vsim else None,
            extra_mods_path  = os.path.dirname(vsim) if vsim else "",
            interactive      = not args.non_interactive,
            pre_run_callback = pre_run_callback,
            run              = not args.no_compile,
            hierarchical     = args.hierarchical_verilog,
            **parser.toolchain_argdict,
        )
    finally:
        for proc in [qemu_proc, socat_proc]:
            if proc is not None and proc.poll() is None:
                proc.terminate()
