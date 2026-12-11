#!/bin/bash
# The "remote" half of the SSH-drop experiment: a program that redraws a counter on the
# alternate screen for a while, then asks a question and blocks on the answer.
#
# It runs on the machine the terminal is connected *to* (the Mac, in the baseline run) and
# writes to stdout, which the transport pipes back to the phone. Nothing here knows about
# Ghost Terminal.
#
#   counter_question.sh [--frames N] [--delay MS]
#
#   --frames N   how many counter frames to paint before asking (default 40)
#   --delay MS   pause between frames, in milliseconds (default 120)
#   --answer-delay MS  wait this long after reading the answer before printing anything (default 0)
#   --hold       after the answer, stay alive instead of exiting (default: hold forever)
#
# Every frame is a *single* write() of ESC[H plus a full screenful, so a transport cut lands
# inside one update rather than between two.
#
# One behaviour is not the baseline program's: an *empty* line on stdin means "a transport just
# attached", which `transport.py --poke-on-attach newline` writes into the pty on every attach. A
# real full-screen program repaints when the window size changes on a reattach; this one repaints
# the state the session is actually in (counting, at the question, or answered). That is what makes
# the return moment testable: the reattached phone must be shown where the run is now, not the frame
# it was dropped on.
set -u

frames=40
delay_ms=120
answer_delay_ms=0
while [ "$#" -gt 0 ]; do
    case $1 in
        --frames) frames=$2; shift 2 ;;
        --delay) delay_ms=$2; shift 2 ;;
        --answer-delay) answer_delay_ms=$2; shift 2 ;;
        --hold) shift ;;
        *) printf 'counter_question: unknown argument %s\n' "$1" >&2; exit 2 ;;
    esac
done

nap() { perl -e "select(undef,undef,undef,$1/1000)" 2>/dev/null || sleep "$1e-3"; }

# Alternate screen so a crash never scrolls the caller's scrollback, and so the frame the
# phone keeps (or fails to keep) is visually separated from whatever the shell does next.
printf '\033[?1049h\033[2J\033[H'

render() {
    local i=$1 n=$2 row
    local out
    out=$'\033[H'"$(printf 'counter %d/%d' "$i" "$n")"$'\n'
    for row in $(seq 1 18); do
        out+="$(printf 'row %02d %s' "$row" '......................................')"$'\n'
    done
    out+="$(printf 'frame %d of %d' "$i" "$n")"$'\n'
    printf '%s' "$out"
}

# The whole current screen in one write, from a clear, so a repaint cannot leave a stale row behind
# (a respawned transport's own error line, say) and the phone sees one finished paint.
draw_question() {
    printf '\033[H\033[2J%s\n%s\n\nanswer? ' \
        "$(printf 'frame complete: %d/%d' "$frames" "$frames")" \
        'the build is still running'
}

draw_answer() {
    printf '\033[H\033[2Jreceived: [%s]\nanswer chars: %s\nready for input\n' "$1" "${#1}"
}

i=1
while [ "$i" -le "$frames" ]; do
    render "$i" "$frames"
    nap "$delay_ms"
    i=$((i + 1))
done

draw_question

# Wait for the answer. An empty line is a transport attaching, so the question is repainted instead
# of answered: the phone that just reattached is shown where the run is. A read that fails is the
# pty going away, which nobody can reattach to either.
while :; do
    read -r answer || exit 0
    [ -n "$answer" ] && break
    draw_question
done

# The gap between "the answer arrived" and "anything is printed about it" is where a transport
# dies in the worst case: the remote has acted, and nobody is attached to see the reply.
[ "$answer_delay_ms" -gt 0 ] && nap "$answer_delay_ms"
draw_answer "$answer"

# Stay alive: the "build" keeps running whether or not anything is attached. A reattach still
# repaints, so "what the remote got" is on the screen after a drop at any point.
while read -r line; do
    [ -z "$line" ] && draw_answer "$answer"
done
