#!/usr/bin/env bash
# Conformance for a qsim backend.
#
#     ./test.sh ../../build/qsim/qpx-qsim-libquantum
#     ./test.sh ./qpx-qsim-stim                    # or -qutip, -clifft
#
# The argument is a command that takes --system and --listen <url>; the script
# starts it on a private socket, runs the cases, and takes it down again. A
# backend has to keep a state vector to pass; qpx-qsim-fixed is not worth
# testing.
set -u

[ $# -ge 1 ] || { echo "usage: $0 <service command>" >&2; exit 2; }

# The checks assume the single bundle: its name and the qubits q0 and q1.
system=$(dirname "$0")/../../configs/single/system.toml
[ -f "$system" ] || { echo "no system at $system" >&2; exit 2; }

tmp=$(mktemp -d /tmp/qsim-test.XXXXXX)
sock=$tmp/sock
log=$tmp/log
$1 --system "$system" --listen "unix:$sock" >"$log" 2>&1 &
svc=$!
trap 'kill $svc 2>/dev/null; rm -rf "$tmp"' EXIT

for _ in $(seq 50); do [ -S "$sock" ] && break; sleep 0.1; done
[ -S "$sock" ] || { echo "service did not listen:"; cat "$log"; exit 1; }

pass=0 fail=0
check() { # check <name> <expected> <actual>
  if [ "$2" = "$3" ]; then pass=$((pass+1)); printf '  ok    %s\n' "$1"
  else fail=$((fail+1)); printf '  FAIL  %s: expected [%s], got [%s]\n' "$1" "$2" "$3"; fi
}

# talk <lines...> - one session, replies on stdout
talk() { printf '%s\n' "$@" | socat -t2 - "UNIX-CONNECT:$sock" 2>/dev/null; }

PI=0x1.921fb54442d18p+1   # pi
HALF=0x1.921fb54442d18p+0 # pi/2

check "hello is answered"      "ok"   "$(talk 'hello' | head -1 | cut -d' ' -f1)"
check "hello names the system"   "single" "$(talk 'hello' | head -1 | cut -d' ' -f3)"
check "ops before hello fail"  "err"  "$(talk 'reset' | head -1 | cut -d' ' -f1)"
check "reset is answered"      "ok"   "$(talk 'hello' 'reset' | sed -n 2p)"
check "fresh register reads 0" "bit 0" "$(talk 'hello' 'reset' 'measure q0' | sed -n 3p)"
check "rx(pi) flips"           "bit 1" "$(talk 'hello' 'reset' "rx q0 $PI" 'measure q0' | sed -n 3p)"
check "measure preserves"      "bit 1 bit 1" \
      "$(talk 'hello' 'reset' "rx q0 $PI" 'measure q0' 'measure q0' | tail -2 | tr '\n' ' ' | sed 's/ $//')"
check "cz keeps the basis"     "bit 1" \
      "$(talk 'hello' 'reset' "rx q0 $PI" "rx q1 $PI" 'cz q0 q1' 'measure q1' | sed -n 3p)"
check "unknown op fails"       "err"  "$(talk 'hello' 'nope' | sed -n 2p | cut -d' ' -f1)"
check "hello comes once"       "err"  "$(talk 'hello' 'hello' | sed -n 2p | cut -d' ' -f1)"
check "unknown qubit"          "err"  "$(talk 'hello' 'reset' 'measure q9' | sed -n 3p | cut -d' ' -f1)"
check "cz off the coupling"    "err"  "$(talk 'hello' 'reset' 'cz q0 q0' 'measure q0' | sed -n 3p | cut -d' ' -f1)"
check "over-long line"         "err"  "$(talk 'hello' "seed $(head -c 300 /dev/zero | tr '\0' '1')" \
                                        | sed -n 2p | cut -d' ' -f1)"

# The seed is the migration test: two sessions, same seed, same bits.
seq_for() { # seq_for <seed>
  local s=$1
  local i
  local lines=('hello' "seed $s" 'reset')
  for i in $(seq 12); do lines+=("rx q0 $HALF" 'measure q0'); done
  talk "${lines[@]}" | grep '^bit' | tr -d '\n'
}
a=$(seq_for 1); b=$(seq_for 1); c=$(seq_for 7)
check "same seed, same bits"   "$a" "$b"
check "superposition is not constant" "mixed" \
      "$(case "$a" in *'bit 0'*) case "$a" in *'bit 1'*) echo mixed;; *) echo all0;; esac;; *) echo all1;; esac)"
[ "$a" = "$c" ] && { echo "  FAIL  a different seed gives a different stream"; fail=$((fail+1)); } \
                || { echo "  ok    a different seed gives a different stream"; pass=$((pass+1)); }

# A second simulation must be turned away, not queued.
( printf 'hello\n'; sleep 2 ) | socat -t3 - "UNIX-CONNECT:$sock" >/dev/null 2>&1 &
hog=$!
sleep 0.3
check "second client refused"  "err busy" "$(talk 'hello' | head -1)"
wait $hog 2>/dev/null

printf '\n%d passed, %d failed\n' "$pass" "$fail"
[ "$fail" -eq 0 ]
