//! Run with cargo run --release -p ghostd --example screen_bench.
// Compile the daemon's private screen implementation without widening its API.
#[cfg(not(test))]
include!("screen.rs");
#[cfg(not(test))]
#[path = "screen/replay.rs"]
mod replay;

#[cfg(not(test))]
fn main() {
    use replay::*;
    use std::time::Instant;
    let generation = nonce().unwrap();
    for (label, payload, min_pty_speedup, min_total_speedup) in log_workloads() {
        let eager_t0 = Instant::now();
        let mut eager_vt = eager_drain(&payload);
        let eager_pty = eager_t0.elapsed();
        let _eager_hist = extract_full_history(&mut eager_vt);
        let _eager_snap = eager_vt.screen().state_formatted();
        let eager_total = eager_t0.elapsed();

        let lazy_t0 = Instant::now();
        let mut lazy = lazy_drain(&payload);
        let lazy_pty = lazy_t0.elapsed();
        std::hint::black_box(lazy.sync(&generation, None));
        let lazy_total = lazy_t0.elapsed();
        let pty_speedup = eager_pty.as_secs_f64() / lazy_pty.as_secs_f64().max(1e-9);
        let total_speedup = eager_total.as_secs_f64() / lazy_total.as_secs_f64().max(1e-9);
        eprintln!(
            "[10WH g8ae] {label}: eager_pty={eager_pty:?} lazy_pty={lazy_pty:?} ({pty_speedup:.1}x) | eager_total={eager_total:?} lazy_total={lazy_total:?} ({total_speedup:.1}x)"
        );
        assert!(
            pty_speedup >= min_pty_speedup,
            "{label} PTY drain speedup {pty_speedup:.1}x < {min_pty_speedup:.1}x"
        );
        assert!(
            total_speedup >= min_total_speedup,
            "{label} total CPU speedup {total_speedup:.1}x < {min_total_speedup:.1}x"
        );
    }

    let tui = tui_workload();
    let eager_t0 = Instant::now();
    let eager_tui = eager_drain(&tui);
    let eager_tui_dur = eager_t0.elapsed();
    let lazy_t0 = Instant::now();
    let lazy_tui = lazy_drain(&tui);
    let lazy_tui_dur = lazy_t0.elapsed();
    assert_eq!(lazy_tui.vt_cursor, lazy_tui.journal.head());
    assert_eq!(
        lazy_tui.parser.screen().contents(),
        eager_tui.screen().contents()
    );
    assert_eq!(
        lazy_tui.parser.screen().cursor_position(),
        eager_tui.screen().cursor_position()
    );
    let ratio = lazy_tui_dur.as_secs_f64() / eager_tui_dur.as_secs_f64().max(1e-9);
    eprintln!(
        "[10WH g8ae] 2MiB-tui-bad-cond: eager={eager_tui_dur:?} lazy={lazy_tui_dur:?} (ratio={ratio:.2}x)"
    );
}
