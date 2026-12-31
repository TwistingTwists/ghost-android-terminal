//! Common inputs and reference implementations for parity tests and screen_bench.
use super::*;

pub(super) fn screen_sized(rows: u16, cols: u16) -> Screen {
    Screen::new(PtySize {
        rows,
        cols,
        pixel_width: 0,
        pixel_height: 0,
    })
}

pub(super) fn extract_full_history(parser: &mut vt100::Parser) -> Vec<String> {
    let screen = parser.screen_mut();
    screen.set_scrollback(HISTORY);
    let mut left = screen.scrollback();
    let rows = usize::from(screen.size().0);
    let cols = screen.size().1;
    let mut out = Vec::with_capacity(left);
    while left > 0 {
        let count = left.min(rows);
        for line in screen.rows(0, cols).take(count) {
            out.push(line);
        }
        left -= count;
        screen.set_scrollback(left);
    }
    out
}

pub(super) fn log_workloads() -> [(&'static str, Vec<u8>, f64, f64); 4] {
    let mut plain_20m = Vec::with_capacity(20 * 1024 * 1024 + 256);
    let mut i = 0usize;
    while plain_20m.len() < 20 * 1024 * 1024 {
        let _ = write!(
            plain_20m,
            "2026-12-30T19:00:00Z INFO worker=04 req={i:07} status=200 latency_ms=1.42 path=/api/v1/stream\r\n"
        );
        i += 1;
    }

    let mut ansi_build_20m = Vec::with_capacity(20 * 1024 * 1024 + 256);
    i = 0;
    while ansi_build_20m.len() < 20 * 1024 * 1024 {
        let _ = write!(
            ansi_build_20m,
            "\x1b[1;32m   Compiling\x1b[0m crate-{i:06} v0.1.0 (/workspace/ghost-link/crates/module-{i:06})\r\n"
        );
        i += 1;
    }

    let mut ansi_dense_20m = Vec::with_capacity(20 * 1024 * 1024 + 256);
    i = 0;
    while ansi_dense_20m.len() < 20 * 1024 * 1024 {
        let _ = write!(
            ansi_dense_20m,
            "\x1b[2m2026-12-30T19:00:00Z\x1b[0m \x1b[1;32mINFO\x1b[0m \x1b[36mreq={i:07}\x1b[0m status=200 latency=1.42ms\r\n"
        );
        i += 1;
    }

    let mut yes_5m = Vec::with_capacity(5 * 1024 * 1024 + 16);
    while yes_5m.len() < 5 * 1024 * 1024 {
        yes_5m.extend_from_slice(b"y\r\n");
    }

    [
        ("20MiB-plain", plain_20m, 20.0f64, 8.0f64),
        ("20MiB-ansi-build", ansi_build_20m, 10.0f64, 6.0f64),
        ("20MiB-ansi-dense", ansi_dense_20m, 6.0f64, 4.0f64),
        ("5MiB-yes", yes_5m, 40.0f64, 20.0f64),
    ]
}

pub(super) fn tui_workload() -> Vec<u8> {
    let mut tui_2m = Vec::with_capacity(2 * 1024 * 1024 + 256);
    let mut row = 1u16;
    let mut frame = 0usize;
    while tui_2m.len() < 2 * 1024 * 1024 {
        let _ = write!(
            tui_2m,
            "\x1b[{row};1H\x1b[2Kframe={frame:06} cpu=42.1% mem=1.2GiB status=ok"
        );
        row = (row % 50) + 1;
        frame += 1;
    }

    tui_2m
}

pub(super) fn eager_drain(payload: &[u8]) -> vt100::Parser {
    let mut eager_vt = vt100::Parser::new(50, 160, HISTORY);
    let mut eager_journal = sync::Journal::default();
    for chunk in payload.chunks(8192) {
        let was_alt = eager_vt.screen().alternate_screen();
        eager_vt.process(chunk);
        eager_journal.append(chunk);
        if was_alt || eager_vt.screen().alternate_screen() {
            eager_journal.invalidate();
        }
    }

    eager_vt
}

pub(super) fn lazy_drain(payload: &[u8]) -> Screen {
    let mut lazy = screen_sized(50, 160);
    for chunk in payload.chunks(8192) {
        lazy.process(chunk);
    }

    lazy
}
