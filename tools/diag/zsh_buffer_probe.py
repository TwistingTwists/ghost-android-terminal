#!/usr/bin/env python3
"""Probe what an interactive zsh's ZLE leaves in $BUFFER for escape input.

Two modes:
  --bracketed  send the payload inside ESC[200~ ... ESC[201~ (what a terminal
               emulator sends when the shell has bracketed paste enabled)
  --raw        send the payload as keystrokes

Then press ^G, which a preloaded widget uses to dump $BUFFER.

    python3 zsh_buffer_probe.py
"""
import os
import pathlib
import pty
import select
import tempfile
import time

ZSH = "/opt/homebrew/bin/zsh"


def probe(payload: bytes, bracketed: bool) -> str:
    directory = pathlib.Path(tempfile.mkdtemp(prefix="zsh-buffer-probe-"))
    dump = directory / "buffer.txt"
    (directory / ".zshrc").write_text(
        "PS1=''\n"
        "KEYTIMEOUT=1\n"
        "dump() { print -r -- \"$BUFFER\" > " + str(dump) + " }\n"
        "zle -N dump\n"
        "bindkey '^G' dump\n"
    )
    environment = {
        "ZDOTDIR": str(directory),
        "HOME": str(directory),
        "TERM": "xterm-256color",
        "PATH": os.environ["PATH"],
        "LANG": "C.UTF-8",
    }
    pid, fd = pty.fork()
    if pid == 0:
        os.execve(ZSH, [ZSH, "-i"], environment)

    def drain(seconds: float) -> None:
        deadline = time.time() + seconds
        while time.time() < deadline:
            readable, _, _ = select.select([fd], [], [], 0.1)
            if readable:
                try:
                    os.read(fd, 65536)
                except OSError:
                    return

    time.sleep(0.8)
    os.write(fd, (b"\x1b[200~" + payload + b"\x1b[201~") if bracketed else payload)
    drain(1.2)
    os.write(fd, b"\x07")
    drain(0.8)
    try:
        os.kill(pid, 9)
        os.waitpid(pid, 0)
    except OSError:
        pass
    return dump.read_text().rstrip("\n") if dump.exists() else "<no dump>"


if __name__ == "__main__":
    samples = [b"1;1C", b"[1;1C", b"\x1b[0;47;48m", b"\x1b[33;33m", b"\x1b[65;33;33M"]
    print(f"{'payload (escaped)':32s} {'bracketed $BUFFER':22s} raw $BUFFER")
    for sample in samples:
        print(f"{sample.decode('latin-1').encode('unicode_escape').decode():32s} "
              f"{probe(sample, True)!r:22s} {probe(sample, False)!r}")
