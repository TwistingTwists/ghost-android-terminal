#!/bin/bash
# The remote half of the "cut inside an escape sequence" probe: paint a frame, then start an
# SGR sequence and stop dead in the middle of its parameters, so the terminal's parser is left
# holding a half-read CSI while the transport dies.
#
#   partial_csi.sh [--stall SECONDS]
#
# Run it behind tools/diag/ssh-drop/transport.py so a transport can attach, be killed mid-CSI,
# and attach again to the same run.
set -u

stall=25
while [ "$#" -gt 0 ]; do
    case $1 in
        --stall) stall=$2; shift 2 ;;
        # transport.py always passes --frames/--delay; the counter program uses them.
        --frames|--delay) shift 2 ;;
        *) shift ;;
    esac
done

nap() { perl -e "select(undef,undef,undef,$1/1000)" 2>/dev/null || sleep "$1e-3"; }

printf '\033[?1049h\033[2J\033[H'
printf 'partial-csi probe\nbefore the cut\n'

# Half an SGR foreground: parameters 38;5, no final byte. A parser that has seen this is
# waiting for one more byte, and every byte that arrives next is read as part of it.
printf '\033[38;5;'
nap $((stall * 1000))

printf '196mAFTER-CUT-COMPLETION\033[0m\n'
printf 'sequence completed by this stream, not by the terminal\n'
while :; do nap 1000; done
