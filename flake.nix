{
  description = "Quantum Platform eXperiments (QPX): cycle-accurate, closed-loop simulation of distributed quantum control systems";

  inputs = {
    nixpkgs.url = "github:NixOS/nixpkgs/nixos-unstable";
    flake-utils.url = "github:numtide/flake-utils";
  };

  outputs = { self, nixpkgs, flake-utils }:
    flake-utils.lib.eachDefaultSystem (system:
      let
        pkgs = import nixpkgs { inherit system; };

        clifft = ps: ps.buildPythonPackage rec {
          pname = "clifft";
          version = "0.14.0";
          format = "wheel";
          src = ps.fetchPypi {
            inherit pname version format;
            dist = "cp312";
            python = "cp312";
            abi = "abi3";
            platform = "manylinux_2_27_x86_64.manylinux_2_28_x86_64";
            hash = "sha256-Do2vmoD+/OrdYkiZeDvTOab/97mAh7C5gmcDvJd6+O4=";
          };
          nativeBuildInputs = [ pkgs.autoPatchelfHook ];
          buildInputs = [ pkgs.stdenv.cc.cc.lib ];
          dependencies = [ ps.numpy ];
          # The wheel also carries its build's fast_float headers.
          postInstall = ''
            rm -rf $out/${ps.python.sitePackages}/include \
                   $out/${ps.python.sitePackages}/share
          '';
          pythonImportsCheck = [ "clifft" ];
        };

        pythonEnv = pkgs.python3.withPackages (ps: with ps; [
          pip
          setuptools
          wheel
          pillow
          qutip
          stim
          distlib
        ] ++ pkgs.lib.optional (system == "x86_64-linux") (clifft ps));

        # The one RISC-V toolchain: Zephyr's rv32, the BIOS builds with it too.
        zephyrPkgs = import nixpkgs {
          inherit system;
          crossSystem = {
            config = "riscv32-none-elf";
            gcc = { arch = "rv32ima_zicsr_zifencei"; abi = "ilp32"; };
          };
        };
        zephyrToolchain = zephyrPkgs.buildPackages.gcc;
      in {
        devShells.default = pkgs.mkShell {
          name = "qpx-dev";

          # The LiteX BIOS links its own freestanding libc without a hardening runtime.
          NIX_HARDENING_ENABLE = "";

          packages = with pkgs; [
            pythonEnv

            # RTL simulation / waveforms
            verilator
            gtkwave

            # VexiiRiscv is SpinalHDL/Scala
            jdk
            sbt

            # Zephyr on the control plane, and the LiteX BIOS
            zephyrToolchain
            cmake

            # General build tooling
            gnumake
            meson
            ninja
            dtc
            pkg-config
            git

            # Profiling running python processes (needs sudo: ptrace scope)
            py-spy

            # The unit consoles and the qsim tests.
            socat

            # DHCP and TFTP for the units on the host bridge.
            dnsmasq
          ];

          # C libraries the LiteX Verilator sim modules compile and link against.
          buildInputs = with pkgs; [
            libevent
            json_c
            zlib
            SDL2
            lz4
            lapack

            tomlc17

            glib
            pixman
            capstone
            spice
            snappy
            vde2
            virglrenderer
            libepoxy
            mesa
            rutabaga_gfx
            libusb1
            usbredir
            libseccomp
            numactl
            zstd
            lzo
            bzip2
            libaio
            liburing
            curl
            libiscsi
            gnutls
            libtasn1
            libcap_ng
            libcacard
            libcbor
            brltty
            fuse3
            libpng
            systemdMinimal
            alsa-lib
            libpulseaudio
            libjack2
            pipewire
          ];

          shellHook = ''
            export QPX_ROOT="$(git rev-parse --show-toplevel 2>/dev/null || pwd)"
            # Let builds live under our path
            export PATH="$QPX_ROOT/build/qpx/stage/bin:$QPX_ROOT/build/qsim:$QPX_ROOT/tools:$PATH"

            # Drop Nix's 1980 epoch so the BIOS shows the real build time.
            unset SOURCE_DATE_EPOCH

            export VEXIIRISCV_ROOT="$QPX_ROOT/srcs/vexiiriscv"

            # The host-tool library, and the registries qpx gen and qpx-ee gen write for it.
            export PYTHONPATH="$QPX_ROOT/srcs/qpx-python:$QPX_ROOT/build/generated/python''${PYTHONPATH:+:$PYTHONPATH}"

            # Zephyr takes the bare-metal toolchain as a full path prefix.
            export ZEPHYR_TOOLCHAIN_VARIANT=cross-compile
            export CROSS_COMPILE=${zephyrToolchain}/bin/riscv32-none-elf-
            export ZEPHYR_BASE="$QPX_ROOT/srcs/zephyr/zephyr"

            if [ ! -d "$QPX_ROOT/.venv" ]; then
              echo "qpx: creating .venv"
              ${pythonEnv}/bin/python -m venv --system-site-packages "$QPX_ROOT/.venv"
            fi
            source "$QPX_ROOT/.venv/bin/activate"

            if ! python -c 'import litex' >/dev/null 2>&1; then
              cat <<'EOF'
qpx: LiteX is not installed in .venv yet. Bootstrap the constellation with:
    make setup
EOF
            fi
          '';
        };
      });
}
