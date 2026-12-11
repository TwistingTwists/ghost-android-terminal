#!/bin/bash
# The remote half of the reconnect-reveal probe: paint a screen, then repaint it every time a
# client asks.
#
# It runs behind tools/diag/ssh-drop/transport.py, which starts it on a pty that survives
# disconnects. `transport.py --poke-on-attach newline` writes one empty line into that pty every
# time a transport attaches, and this program treats that line as "a client has just attached,
# redraw": a real full-screen program repaints on the window-size change that comes with the
# attach, and tmux/mosh redraw on attach outright.
#
#   --split MS   how long to leave between the two halves of a repaint (default 20)
#
# Each repaint is *two* writes — the top half, then the bottom half and the footer — because that
# is what makes the question interesting: the phone's pump reads once per `consume()` with a 16 ms
# sleep between reads, so a two-write repaint can be published as two frames, the first one half a
# screen. A repaint whose halves must not be separated on the grid is what a single-update reveal
# has to produce.
#
# The paint is built with `printf -v` rather than command substitution, so the only pause between
# the halves is the one asked for; a shell that forks 20 times per half would leave a gap of its
# own and hide the thing being measured.
set -u

split_ms=20
while [ "$#" -gt 0 ]; do
    case $1 in
        --split) split_ms=$2; shift 2 ;;
        # transport.py passes the counter program's arguments too; this program ignores them.
        --frames|--delay) shift 2 ;;
        *) shift ;;
    esac
done

nap() { perl -e "select(undef,undef,undef,$1/1000)" 2>/dev/null || sleep "$1e-3"; }

first_half() {
    local generation=$1 row piece out=''
    for row in 1 2 3 4 5 6 7 8 9; do
        printf -v piece 'reveal %d row %02d %s\n' "$generation" "$row" '..............................................'
        out+=$piece
    done
    printf '\033[HREVEAL %d half 1/2\n%s' "$generation" "$out"
}

second_half() {
    local generation=$1 row piece out=''
    for row in 10 11 12 13 14 15 16 17 18 19 20; do
        printf -v piece 'reveal %d row %02d %s\n' "$generation" "$row" '..............................................'
        out+=$piece
    done
    # No trailing newline: the footer stays on the second-to-last row, so the tty's echo of the
    # next poke cannot scroll the frame that is being measured.
    printf '%sREVEAL %d COMPLETE 2/2' "$out" "$generation"
}

printf '\033[?1049h\033[2J\033[H'
printf 'repaint probe ready\n'
generation=0
while read -r line; do
    generation=$((generation + 1))
    first_half "$generation"
    nap "$split_ms"
    second_half "$generation"
done
