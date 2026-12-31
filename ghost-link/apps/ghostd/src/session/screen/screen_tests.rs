use super::replay::*;
use super::*;

#[test]
fn idle_alternate_screen_restores_cursor_style_and_wide_cells() {
    let mut screen = Screen::new(PtySize {
        rows: 24,
        cols: 80,
        pixel_width: 0,
        pixel_height: 0,
    });
    screen
        .parser
        .process("\x1b[?1049h\x1b[5;8H\x1b[32m界TUI\x1b[?25l".as_bytes());
    let (bytes, mut cursor) = screen.snapshot();
    let mut next = vt100::Parser::new(24, 80, 0);
    next.process(&bytes[4..]);
    assert!(next.screen().alternate_screen());
    assert!(next.screen().hide_cursor());
    assert_eq!(
        screen.parser.screen().cursor_position(),
        next.screen().cursor_position()
    );
    assert_eq!(screen.parser.screen().contents(), next.screen().contents());
    assert_eq!(screen.parser.screen().fgcolor(), next.screen().fgcolor());
    screen.process(&[1]);
    let (kind, chunk) = screen
        .next_frame("gen", AttachMode::Legacy, &mut cursor)
        .unwrap();
    assert_eq!(kind, DATA);
    assert_eq!(chunk, vec![1]);
}

fn cursor(generation: &str, offset: u64) -> sync::Cursor {
    sync::Cursor {
        generation: generation.to_owned(),
        offset,
        cols: 80,
        rows: 24,
    }
}
#[test]
fn disconnect_mid_escape_and_unicode_without_duplication() {
    let generation = nonce().unwrap();
    let mut host = screen();
    let mut local = vt100::Parser::new(24, 80, HISTORY);
    let data = "before\r\n\x1b[1;32m界😀\x1b[0mafter\r\n".as_bytes();
    for cut in 0..=data.len() {
        host.process(&data[..cut]);
        local.process(&data[..cut]);
        let start = cursor(&generation, host.journal.head());
        host.process(&data[cut..]);
        let (kind, delta, mut live_cursor) = host.sync(&generation, Some(&start));
        assert_eq!(kind, DELTA);
        assert_eq!(&delta[56..], &data[cut..]);
        local.process(&delta[56..]);
        host.process(b"live");
        let (live_kind, live_bytes) = host
            .next_frame(&generation, AttachMode::Sync(None, true), &mut live_cursor)
            .unwrap();
        assert_eq!(live_kind, DATA);
        local.process(&live_bytes);
        host.ensure_vt_caught_up();
        assert_eq!(local.screen().contents(), host.parser.screen().contents());
    }
}

#[test]
fn ten_thousand_lines_truncation_and_geometry_mismatch() {
    let mut host = screen();
    let generation = nonce().unwrap();
    for i in 0..10000 {
        host.process(format!("line-{i:05}\r\n").as_bytes());
    }
    let (kind, delta, _) = host.sync(&generation, Some(&cursor(&generation, 0)));
    assert_eq!(kind, DELTA);
    assert_eq!(delta.len(), 56 + 120000);
    let (kind, full, _) = host.sync(&generation, None);
    assert_eq!(kind, FULL);
    assert_eq!(full[0], 2);
    let mut restored = vt100::Parser::new(24, 80, HISTORY);
    restored.process(&full[56..]);
    assert_eq!(
        restored.screen().contents(),
        host.parser.screen().contents()
    );
    restored.screen_mut().set_scrollback(HISTORY);
    assert_eq!(restored.screen().scrollback(), HISTORY);
    assert!(restored.screen().contents().starts_with("line-07977"));
    let mut wrong = cursor(&generation, host.journal.head());
    wrong.cols = 81;
    assert_eq!(host.sync(&generation, Some(&wrong)).0, FULL);
    assert_eq!(
        host.sync(&generation, Some(&cursor("other", 0))).1[0] & 1,
        1
    );
    host.process(&vec![b'x'; sync::WINDOW + 1]);
    let (kind, full, _) = host.sync(&generation, Some(&cursor(&generation, 0)));
    assert_eq!(kind, FULL);
    assert_eq!(full[0] & 1, 1);
}

#[test]
fn alternate_screen_uses_fresh_snapshot() {
    let mut host = screen();
    let generation = nonce().unwrap();
    host.process(b"\x1b[?1049h\x1b[2;3Heditor");
    let (kind, full, _) = host.sync(&generation, Some(&cursor(&generation, 0)));
    assert_eq!(kind, FULL);
    let mut restored = vt100::Parser::new(24, 80, 0);
    restored.process(&full[56..]);
    assert!(restored.screen().alternate_screen());
    assert_eq!(
        restored.screen().contents(),
        host.parser.screen().contents()
    );
}

#[test]
fn alt_screen_mid_burst_streams_live_and_resyncs_cleanly_on_overflow() {
    let generation = nonce().unwrap();
    let mut host = screen();
    let mut sync_cursor = host.journal.head();
    let mut legacy_cursor = host.journal.head();

    // 1. Within-window alt-screen transition + interactive keystrokes stream
    // cleanly as DATA without triggering FULL/SNAPSHOT resets on every frame.
    host.process(b"shell$ vim\r\n\x1b[?1049h\x1b[2;4Hhello-alt");
    let (k_sync, d_sync) = host
        .next_frame(&generation, AttachMode::Sync(None, true), &mut sync_cursor)
        .unwrap();
    assert_eq!(k_sync, DATA);
    assert!(
        d_sync
            .windows(b"\x1b[?1049h".len())
            .any(|w| w == b"\x1b[?1049h")
    );
    let (k_leg, d_leg) = host
        .next_frame(&generation, AttachMode::Legacy, &mut legacy_cursor)
        .unwrap();
    assert_eq!(k_leg, DATA);
    assert_eq!(d_sync, d_leg);

    host.process(b"\x1b[3;4Hedit");
    let (k_sync2, _) = host
        .next_frame(&generation, AttachMode::Sync(None, true), &mut sync_cursor)
        .unwrap();
    assert_eq!(k_sync2, DATA);
    let (k_leg2, _) = host
        .next_frame(&generation, AttachMode::Legacy, &mut legacy_cursor)
        .unwrap();
    assert_eq!(k_leg2, DATA);

    // 2. When a slow consumer falls >1 MiB behind while in alt-screen,
    // Sync gets a seamless FULL (with cursor-lost bit + alt-screen state)
    // and Legacy gets SNAPSHOT (never FULL) restoring the alt-screen.
    let flood = vec![b'a'; 65536];
    for _ in 0..18 {
        host.process(&flood);
    }
    host.process(b"\x1b[2J\x1b[4;2HFINAL-ALT-STATE");

    let (kind, full) = host
        .next_frame(&generation, AttachMode::Sync(None, true), &mut sync_cursor)
        .unwrap();
    assert_eq!(kind, FULL);
    assert_eq!(full[0] & 1, 1, "expected cursor-lost gap flag");
    assert_eq!(
        full[0] & (upload::SUPPORTED | upload::RESUMABLE),
        upload::SUPPORTED | upload::RESUMABLE
    );
    let reported_offset = u64::from_be_bytes(full[1..9].try_into().unwrap());
    assert_eq!(reported_offset, host.journal.head());
    assert_eq!(sync_cursor, host.journal.head());
    let mut sync_vt = vt100::Parser::new(24, 80, 0);
    sync_vt.process(&full[56..]);
    assert!(sync_vt.screen().alternate_screen());
    assert!(sync_vt.screen().contents().contains("FINAL-ALT-STATE"));

    let (kind, snap) = host
        .next_frame(&generation, AttachMode::Legacy, &mut legacy_cursor)
        .unwrap();
    assert_eq!(kind, SNAPSHOT);
    assert_eq!(legacy_cursor, host.journal.head());
    let mut legacy_vt = vt100::Parser::new(24, 80, 0);
    legacy_vt.process(&snap[4..]);
    assert!(legacy_vt.screen().alternate_screen());
    assert!(legacy_vt.screen().contents().contains("FINAL-ALT-STATE"));
}

#[test]
fn split_chunk_escape_boundaries_detect_alt_screen_and_invalidate_journal() {
    let generation = nonce().unwrap();
    let enter_seq = b"\x1b[?1049h";
    // Split `\x1b[?1049h` at every single byte boundary (including `\x1b` + `[?1049h`
    // and `\x1b[?1049` + `h`) and verify alt-screen detection + journal invalidation.
    for split in 1..enter_seq.len() {
        let mut host = screen();
        host.process(b"shell$ ");
        let pre_cursor = cursor(&generation, host.journal.head());
        assert_eq!(host.vt_cursor, 0, "plain text must remain lazy");

        host.process(&enter_seq[..split]);
        host.process(&enter_seq[split..]);
        assert!(
            host.parser.screen().alternate_screen(),
            "alt-screen must be active immediately after split={split}"
        );
        assert_eq!(
            host.vt_cursor,
            host.journal.head(),
            "alt-screen transition must catch up eagerly (split={split})"
        );
        assert!(
            host.journal.delta(pre_cursor.offset).is_none(),
            "journal.invalidate() must block delta across split={split} alt-screen entry"
        );

        // Plain writes inside alt-screen stay lazy while still invalidating journal.
        let in_alt_before = host.journal.head();
        host.process(b"alt-body-plain");
        assert_eq!(host.vt_cursor, in_alt_before);
        assert!(host.journal.delta(in_alt_before).is_none());

        // Split alt-screen exit `\x1b[?1049l` at the same boundary.
        let exit_seq = b"\x1b[?1049l";
        host.process(&exit_seq[..split]);
        host.process(&exit_seq[split..]);
        assert!(
            !host.parser.screen().alternate_screen(),
            "alt-screen must exit cleanly at split={split}"
        );
        let post_exit = host.journal.head();
        assert!(host.journal.delta(in_alt_before).is_none());
        // Subsequent normal-screen output is delta-capable and lazy again.
        host.process(b"back-to-shell\r\n");
        assert_eq!(host.vt_cursor, post_exit);
        assert_eq!(host.journal.delta(post_exit).unwrap(), b"back-to-shell\r\n");
    }

    // Split RIS `\x1bc` across chunk boundary (`\x1b` + `c`).
    let mut host = screen();
    host.process(b"\x1b[?1049h\x1b[2;2HALT");
    assert!(host.parser.screen().alternate_screen());
    host.process(b"\x1b");
    host.process(b"cNORMAL");
    assert!(!host.parser.screen().alternate_screen());
    host.ensure_vt_caught_up();
    assert!(host.parser.screen().contents().contains("NORMAL"));
}

#[test]
fn journal_eviction_preserves_wrapped_cursor() {
    let mut host = screen();
    host.process(&vec![b'x'; sync::WINDOW + 17]);
    host.ensure_vt_caught_up();
    assert_eq!(host.parser.screen().cursor_position(), (23, 33));
}

#[test]
fn journal_eviction_preserves_output_above_progress() {
    let mut host = screen();
    host.process(b"important prior output\r\n");
    host.process(&b"\rprogress 100%".repeat(90_000));
    host.ensure_vt_caught_up();
    assert_eq!(
        host.parser.screen().contents(),
        "important prior output\nprogress 100%"
    );
}

#[test]
fn split_chunk_sgr_stays_lazy_while_non_sgr_csi_catches_up() {
    let mut host = screen();
    let mut eager = vt100::Parser::new(24, 80, HISTORY);

    // Split pure SGR `\x1b[1;32m` across chunks: must stay completely lazy.
    for chunk in [
        &b"prefix "[..],
        &b"\x1b"[..],
        &b"[1;"[..],
        &b"32m"[..],
        &b"GREEN"[..],
        &b"\x1b[0"[..],
        &b"m\r\n"[..],
    ] {
        host.process(chunk);
        eager.process(chunk);
    }
    assert_eq!(
        host.vt_cursor, 0,
        "split pure SGR sequences must not trigger eager vt100 parsing"
    );

    // Split non-SGR CSI `\x1b[2;10r` (DECSTBM scroll region) must catch up eagerly.
    host.process(b"ROW1-HEADER\r\n\x1b[2;10");
    eager.process(b"ROW1-HEADER\r\n\x1b[2;10");
    assert_eq!(
        host.vt_cursor, 0,
        "ambiguous CSI parameter prefix stays lazy until final byte arrives"
    );

    host.process(b"r");
    eager.process(b"r");
    assert_eq!(
        host.vt_cursor,
        host.journal.head(),
        "non-SGR CSI final byte `r` must trigger eager catch-up"
    );

    // Print lines inside the 2..10 scroll region and verify exact parity with eager parser.
    host.process(b"\x1b[2;1H");
    eager.process(b"\x1b[2;1H");
    for i in 0..30 {
        let line = format!("scroll-{i:02}\r\n");
        host.process(line.as_bytes());
        eager.process(line.as_bytes());
    }
    host.ensure_vt_caught_up();
    assert_eq!(host.parser.screen().contents(), eager.screen().contents());
    assert_eq!(
        host.parser.screen().cell(0, 7).unwrap().fgcolor(),
        eager.screen().cell(0, 7).unwrap().fgcolor()
    );
}

#[test]
fn resize_during_lazy_backlog_catches_up_before_resizing() {
    let mut host = screen_sized(24, 80);
    let mut eager = vt100::Parser::new(24, 80, HISTORY);

    // 95-char lines wrap into 2 rows at 80 cols, but only 1 row at 120 cols.
    for i in 0..40 {
        let line = format!("L{i:02}-{}", "x".repeat(91));
        let bytes = format!("{line}\r\n");
        host.process(bytes.as_bytes());
        eager.process(bytes.as_bytes());
    }
    assert_eq!(host.vt_cursor, 0, "expected lazy backlog before resize");

    let wide = PtySize {
        rows: 30,
        cols: 120,
        pixel_width: 0,
        pixel_height: 0,
    };
    host.resize(wide);
    eager.screen_mut().set_size(30, 120);
    assert_eq!(
        host.vt_cursor,
        host.journal.head(),
        "resize must catch up vt100 before changing grid dimensions"
    );

    for i in 0..10 {
        let bytes = format!("WIDE-{i:02}-{}\r\n", "y".repeat(100));
        host.process(bytes.as_bytes());
        eager.process(bytes.as_bytes());
    }
    host.ensure_vt_caught_up();
    assert_eq!(host.parser.screen().contents(), eager.screen().contents());
    assert_eq!(
        extract_full_history(&mut host.parser),
        extract_full_history(&mut eager)
    );
}

#[test]
fn persistent_modes_osc_bracketed_paste_and_alt_screen_survive_2mib_logs() {
    let mut host = screen_sized(24, 80);
    let mut eager = vt100::Parser::new(24, 80, HISTORY);

    // Enable persistent modes, OSC title (split across chunks), and DECSTBM with pinned row 1.
    let setup_chunks: &[&[u8]] = &[
        b"\x1b]2;Ghost Link ",
        b"Build Monitor\x07",
        b"\x1b[?2004h", // bracketed paste
        b"\x1b[?1000h", // mouse tracking
        b"\x1b[?1006h", // SGR mouse encoding
        b"\x1b[?25l",   // hide cursor
        b"\x1b[1;1H=== PINNED STATUS BAR ===",
        b"\x1b[2;24r", // DECSTBM scroll region rows 2..24
        b"\x1b[2;1H",
    ];
    for chunk in setup_chunks {
        host.process(chunk);
        eager.process(chunk);
    }
    assert_eq!(host.vt_cursor, host.journal.head());
    let after_setup = host.vt_cursor;

    // Flood >2 MiB of ANSI-colored logs inside the scroll region.
    let mut burst = Vec::with_capacity(2 * 1024 * 1024 + 8192);
    let mut idx = 0usize;
    while burst.len() < 2 * 1024 * 1024 + 4096 {
        use std::fmt::Write as _;
        let mut line = String::new();
        let _ = write!(
            line,
            "\x1b[32mINFO\x1b[0m log-{idx:06} payload-0123456789abcdef0123456789abcdef\r\n"
        );
        burst.extend_from_slice(line.as_bytes());
        idx += 1;
    }
    for chunk in burst.chunks(8192) {
        host.process(chunk);
        eager.process(chunk);
    }
    assert_eq!(
        host.vt_cursor, after_setup,
        ">2 MiB of ANSI logs must remain completely lazy"
    );

    host.ensure_vt_caught_up();
    assert!(host.parser.screen().bracketed_paste());
    assert!(host.parser.screen().hide_cursor());
    assert_eq!(
        host.parser.screen().mouse_protocol_mode(),
        vt100::MouseProtocolMode::PressRelease
    );
    assert_eq!(
        host.parser.screen().mouse_protocol_encoding(),
        vt100::MouseProtocolEncoding::Sgr
    );
    assert_eq!(host.parser.screen().contents(), eager.screen().contents());
    assert!(
        host.parser
            .screen()
            .contents()
            .starts_with("=== PINNED STATUS BAR ==="),
        "DECSTBM row 1 header must survive >2 MiB lazy burst"
    );

    // Now enter alt-screen, flood >2 MiB inside alt-screen, verify alt-screen survives.
    host.process(b"\x1b[?1049h\x1b[1;1HALT-HEADER\x1b[2;24r\x1b[2;1H");
    eager.process(b"\x1b[?1049h\x1b[1;1HALT-HEADER\x1b[2;24r\x1b[2;1H");
    for chunk in burst.chunks(8192) {
        host.process(chunk);
        eager.process(chunk);
    }
    let (snap, _) = host.snapshot();
    let mut restored = vt100::Parser::new(24, 80, 0);
    restored.process(&snap[4..]);
    assert!(restored.screen().alternate_screen());
    assert!(restored.screen().bracketed_paste());
    assert!(restored.screen().hide_cursor());
    assert_eq!(restored.screen().contents(), eager.screen().contents());
    assert!(restored.screen().contents().starts_with("ALT-HEADER"));
}

#[test]
fn non_sgr_followed_by_many_newlines_in_same_chunk_is_not_trimmed_past_escape() {
    let mut host = screen_sized(24, 80);
    let mut eager = vt100::Parser::new(24, 80, HISTORY);

    let mut pre_burst = Vec::with_capacity(2 * 1024 * 1024);
    let mut i = 0usize;
    while pre_burst.len() < 2 * 1024 * 1024 {
        pre_burst.extend_from_slice(format!("pre-{i:06}\r\n").as_bytes());
        i += 1;
    }
    for chunk in pre_burst.chunks(8192) {
        host.process(chunk);
        eager.process(chunk);
    }

    // Single 8 KiB chunk starts with alt-screen entry followed by 3,000 `\r\n` lines (> HISTORY + rows).
    let mut tricky = Vec::with_capacity(6200);
    tricky.extend_from_slice(b"\x1b[?1049h");
    for _ in 0..3000 {
        tricky.extend_from_slice(b"\r\n");
    }
    tricky.extend_from_slice(b"STILL-IN-ALT");
    host.process(&tricky);
    eager.process(&tricky);

    assert!(
        host.parser.screen().alternate_screen(),
        "backward trim must never skip a non-SGR escape inside the triggering chunk"
    );
    host.ensure_vt_caught_up();
    assert_eq!(host.parser.screen().contents(), eager.screen().contents());
    assert!(host.parser.screen().contents().contains("STILL-IN-ALT"));
}

#[test]
fn persistent_unreset_sgr_survives_2mib_plain_burst() {
    let mut host = screen_sized(24, 80);
    let mut eager = vt100::Parser::new(24, 80, HISTORY);

    // Emit bold green once at byte 0, then >2 MiB of plain text without `\x1b[0m`.
    host.process(b"\x1b[1;32m");
    eager.process(b"\x1b[1;32m");
    let mut burst = Vec::with_capacity(2 * 1024 * 1024 + 4096);
    let mut i = 0usize;
    while burst.len() < 2 * 1024 * 1024 + 4096 {
        burst.extend_from_slice(format!("green-row-{i:06}\r\n").as_bytes());
        i += 1;
    }
    for chunk in burst.chunks(8192) {
        host.process(chunk);
        eager.process(chunk);
    }
    assert_eq!(host.vt_cursor, 0);

    host.ensure_vt_caught_up();
    assert_eq!(host.parser.screen().contents(), eager.screen().contents());
    assert_eq!(host.parser.screen().fgcolor(), eager.screen().fgcolor());
    assert_eq!(host.parser.screen().bold(), eager.screen().bold());
    let cell_h = host.parser.screen().cell(0, 0).unwrap();
    let cell_e = eager.screen().cell(0, 0).unwrap();
    assert_eq!(cell_h.fgcolor(), cell_e.fgcolor());
    assert_eq!(cell_h.bold(), cell_e.bold());
}

#[test]
fn lazy_vt100_20mib_logs_ansi_and_5mib_yes_parity() {
    let generation = nonce().unwrap();
    for (label, payload, _, _) in log_workloads() {
        let mut eager_vt = eager_drain(&payload);
        let mut lazy = lazy_drain(&payload);
        assert_eq!(
            lazy.vt_cursor, 0,
            "{label} should remain lazy during PTY drain"
        );

        let (kind, full, head) = lazy.sync(&generation, None);
        assert_eq!(kind, FULL);
        assert_eq!(head, payload.len() as u64);
        assert_eq!(lazy.vt_cursor, head);

        // Exact visible screen + 2,000-row scrollback history parity.
        assert_eq!(
            lazy.parser.screen().contents(),
            eager_vt.screen().contents(),
            "{label} visible screen mismatch"
        );
        assert_eq!(
            lazy.parser.screen().cursor_position(),
            eager_vt.screen().cursor_position(),
            "{label} cursor position mismatch"
        );
        assert_eq!(
            lazy.parser.screen().state_formatted(),
            eager_vt.screen().state_formatted(),
            "{label} state_formatted (colors/attrs) mismatch"
        );
        assert_eq!(
            extract_full_history(&mut lazy.parser),
            extract_full_history(&mut eager_vt),
            "{label} 2,000-row scrollback history mismatch"
        );

        // Also verify restored client parser from FULL frame matches visible screen + 2,000-row history.
        let mut client_vt = vt100::Parser::new(50, 160, HISTORY);
        client_vt.process(&full[56..]);
        assert_eq!(
            client_vt.screen().contents(),
            eager_vt.screen().contents(),
            "{label} restored FULL visible screen mismatch"
        );
        client_vt.screen_mut().set_scrollback(HISTORY);
        assert_eq!(client_vt.screen().scrollback(), HISTORY);
    }
}

#[test]
fn tui_cursor_positioning_forces_eager_catchup() {
    let tui = tui_workload();
    let eager_tui = eager_drain(&tui);
    let lazy_tui = lazy_drain(&tui);
    assert_eq!(lazy_tui.vt_cursor, lazy_tui.journal.head());
    assert_eq!(
        lazy_tui.parser.screen().contents(),
        eager_tui.screen().contents()
    );
    assert_eq!(
        lazy_tui.parser.screen().cursor_position(),
        eager_tui.screen().cursor_position()
    );
}

#[test]
fn truecolor_and_256color_zero_operands_do_not_falsely_reset_sgr_across_trim() {
    let cases: &[(&str, &[u8])] = &[
        ("fg-rgb-zero-gb", b"\x1b[1;4;38;2;255;0;0m"),
        ("bg-rgb-zero-r", b"\x1b[1;3;48;2;0;128;255m"),
        ("fg-256-idx-zero", b"\x1b[1;4;38;5;0m"),
        ("bg-256-idx-zero", b"\x1b[2;7;48;5;0m"),
        (
            "colon-subparams-rgb",
            b"\x1b[1;3;4;38:2:255:0:0;48:2:0:64:0m",
        ),
    ];

    for &(label, sgr_prefix) in cases {
        // 1. Within-window trim (>2,500 lines, <1 MiB).
        let mut host = screen_sized(24, 80);
        let mut eager = vt100::Parser::new(24, 80, HISTORY);
        host.process(sgr_prefix);
        eager.process(sgr_prefix);
        let mut short_burst = Vec::with_capacity(64 * 1024);
        for i in 0..2500 {
            let _ = write!(short_burst, "tc-{i:04}\r\n");
        }
        for chunk in short_burst.chunks(8192) {
            host.process(chunk);
            eager.process(chunk);
        }
        assert_eq!(host.vt_cursor, 0, "{label} within-window must stay lazy");
        host.ensure_vt_caught_up();
        assert_eq!(
            host.parser.screen().state_formatted(),
            eager.screen().state_formatted(),
            "{label} within-window state_formatted mismatch"
        );
        assert_eq!(host.parser.screen().fgcolor(), eager.screen().fgcolor());
        assert_eq!(host.parser.screen().bgcolor(), eager.screen().bgcolor());
        assert_eq!(host.parser.screen().bold(), eager.screen().bold());
        assert_eq!(host.parser.screen().dim(), eager.screen().dim());
        assert_eq!(host.parser.screen().italic(), eager.screen().italic());
        assert_eq!(host.parser.screen().underline(), eager.screen().underline());
        assert_eq!(host.parser.screen().inverse(), eager.screen().inverse());

        // 2. Evicted (>1.5 MiB) burst.
        let mut host2 = screen_sized(24, 80);
        let mut eager2 = vt100::Parser::new(24, 80, HISTORY);
        host2.process(sgr_prefix);
        eager2.process(sgr_prefix);
        let mut big_burst = Vec::with_capacity(1600 * 1024);
        let mut i = 0usize;
        while big_burst.len() < 1536 * 1024 {
            let _ = write!(
                big_burst,
                "evict-{i:06} 0123456789abcdef0123456789abcdef\r\n"
            );
            i += 1;
        }
        for chunk in big_burst.chunks(8192) {
            host2.process(chunk);
            eager2.process(chunk);
        }
        assert_eq!(host2.vt_cursor, 0, "{label} evicted burst must stay lazy");
        host2.ensure_vt_caught_up();
        assert_eq!(
            host2.parser.screen().state_formatted(),
            eager2.screen().state_formatted(),
            "{label} evicted state_formatted mismatch"
        );
        assert_eq!(
            extract_full_history(&mut host2.parser),
            extract_full_history(&mut eager2)
        );
    }
}

#[test]
fn evicted_sgr_preserved_when_later_non_reset_sgr_appends_attributes() {
    let mut host = screen_sized(24, 80);
    let mut eager = vt100::Parser::new(24, 80, HISTORY);

    // Emit >200 bytes of cumulative unreset SGRs ending in bold + green + italic + bg RGB
    // (far exceeding the old 128-byte cap), then >1.5 MiB of plain lines, then `\x1b[4m`
    // (underline, non-reset) both before `cut` and on the final visible line.
    let mut setup = Vec::new();
    for n in 0..20 {
        let _ = write!(setup, "\x1b[38;2;{n};10;20m");
    }
    setup.extend_from_slice(b"\x1b[1;3;32;48;2;0;30;60m");
    assert!(setup.len() > 200);
    host.process(&setup);
    eager.process(&setup);

    let mut mid = Vec::with_capacity(1600 * 1024);
    let mut i = 0usize;
    while mid.len() < 1536 * 1024 {
        let _ = write!(mid, "plain-{i:06} 0123456789abcdef0123456789abcdef\r\n");
        i += 1;
    }
    for chunk in mid.chunks(8192) {
        host.process(chunk);
        eager.process(chunk);
    }

    // Now append `\x1b[4m` (non-reset underline) followed by 2,500 lines so `\x1b[4m`
    // sits between `oldest` and `cut` (triggering `expired && !hit_reset && last_sgr > oldest`).
    host.process(b"\x1b[4m");
    eager.process(b"\x1b[4m");
    let mut tail = Vec::with_capacity(64 * 1024);
    for j in 0..2500 {
        let _ = write!(tail, "underlined-{j:04}\r\n");
    }
    for chunk in tail.chunks(8192) {
        host.process(chunk);
        eager.process(chunk);
    }
    host.process(b"\x1b[7mFINAL-INVERSE");
    eager.process(b"\x1b[7mFINAL-INVERSE");
    assert_eq!(host.vt_cursor, 0);

    host.ensure_vt_caught_up();
    assert_eq!(
        host.parser.screen().state_formatted(),
        eager.screen().state_formatted()
    );
    assert_eq!(host.parser.screen().contents(), eager.screen().contents());
    assert!(host.parser.screen().bold());
    assert!(host.parser.screen().italic());
    assert!(host.parser.screen().underline());
    assert!(host.parser.screen().inverse());
    assert_eq!(host.parser.screen().fgcolor(), vt100::Color::Idx(2));
    assert_eq!(host.parser.screen().bgcolor(), vt100::Color::Rgb(0, 30, 60));
    let cell_h = host.parser.screen().cell(0, 0).unwrap();
    let cell_e = eager.screen().cell(0, 0).unwrap();
    assert_eq!(cell_h.bold(), cell_e.bold());
    assert_eq!(cell_h.underline(), cell_e.underline());
    assert_eq!(cell_h.fgcolor(), cell_e.fgcolor());
    assert_eq!(cell_h.bgcolor(), cell_e.bgcolor());
}

#[test]
fn split_chunk_sgr_straddling_vt_cursor_survives_within_window_trim() {
    // Case 1: 2-chunk split (`\x1b[1;32` caught up at `vt_cursor`, then `m` + 2,500 lines).
    let mut host = screen_sized(24, 80);
    let mut eager = vt100::Parser::new(24, 80, HISTORY);
    host.process(b"header\r\n\x1b[1;32");
    eager.process(b"header\r\n\x1b[1;32");
    // Force `vt_cursor` catch-up right in the middle of `\x1b[1;32m`.
    let _ = host.snapshot();
    assert_eq!(host.vt_cursor, host.journal.head());

    let mut chunk2 = Vec::with_capacity(48 * 1024);
    chunk2.push(b'm');
    for i in 0..2500 {
        let _ = write!(chunk2, "row-{i:04}\r\n");
    }
    for chunk in chunk2.chunks(8192) {
        host.process(chunk);
        eager.process(chunk);
    }
    host.ensure_vt_caught_up();
    assert_eq!(
        host.parser.screen().state_formatted(),
        eager.screen().state_formatted()
    );
    assert!(host.parser.screen().bold());
    assert_eq!(host.parser.screen().fgcolor(), vt100::Color::Idx(2));
    let cell_h = host.parser.screen().cell(0, 0).unwrap();
    let cell_e = eager.screen().cell(0, 0).unwrap();
    assert_eq!(cell_h.fgcolor(), cell_e.fgcolor());
    assert_eq!(cell_h.bold(), cell_e.bold());

    // Case 2: 3-chunk split (`\x1b[3` caught up -> `2` lazy -> `m` + 2,500 lines).
    let mut host3 = screen_sized(24, 80);
    let mut eager3 = vt100::Parser::new(24, 80, HISTORY);
    host3.process(b"\x1b[3");
    eager3.process(b"\x1b[3");
    let _ = host3.snapshot();
    host3.process(b"2");
    eager3.process(b"2");
    for chunk in chunk2.chunks(8192) {
        host3.process(chunk);
        eager3.process(chunk);
    }
    host3.ensure_vt_caught_up();
    assert_eq!(
        host3.parser.screen().state_formatted(),
        eager3.screen().state_formatted()
    );
    assert_eq!(host3.parser.screen().fgcolor(), vt100::Color::Idx(2));
}

#[test]
fn vte_aligned_escape_scanner_handles_high_bytes_and_osc_esc_c0_splits() {
    let generation = nonce().unwrap();

    // 1. `\x1b\x80` followed in next chunk by `[?1049h`: vte stays in State::Escape on 0x80.
    let mut host = screen();
    let mut eager = vt100::Parser::new(24, 80, HISTORY);
    host.process(b"before\r\n");
    eager.process(b"before\r\n");
    let pre = cursor(&generation, host.journal.head());
    host.process(b"\x1b\x80");
    eager.process(b"\x1b\x80");
    host.process(b"[?1049hALT-HIGH-BYTE");
    eager.process(b"[?1049hALT-HIGH-BYTE");
    assert!(eager.screen().alternate_screen());
    assert!(
        host.parser.screen().alternate_screen(),
        "alt-screen must be detected eagerly after `\\x1b\\x80` + `[?1049h`"
    );
    assert!(
        host.journal.delta(pre.offset).is_none(),
        "journal.invalidate() must fire on `\\x1b\\x80` + `[?1049h`"
    );
    host.ensure_vt_caught_up();
    assert_eq!(host.parser.screen().contents(), eager.screen().contents());

    // 2. `\x1b]0;t\x1b\x00` followed in next chunk by `[?1049h`: OSC -> ESC -> C0 stays in ESC.
    let mut host2 = screen();
    let mut eager2 = vt100::Parser::new(24, 80, HISTORY);
    host2.process(b"before\r\n");
    eager2.process(b"before\r\n");
    let pre2 = cursor(&generation, host2.journal.head());
    host2.process(b"\x1b]0;t\x1b\x00");
    eager2.process(b"\x1b]0;t\x1b\x00");
    host2.process(b"[?1049hALT-OSC-ESC-NUL");
    eager2.process(b"[?1049hALT-OSC-ESC-NUL");
    assert!(eager2.screen().alternate_screen());
    assert!(
        host2.parser.screen().alternate_screen(),
        "alt-screen must be detected eagerly after `\\x1b]0;t\\x1b\\x00` + `[?1049h`"
    );
    assert!(
        host2.journal.delta(pre2.offset).is_none(),
        "journal.invalidate() must fire on `\\x1b]0;t\\x1b\\x00` + `[?1049h`"
    );
    host2.ensure_vt_caught_up();
    assert_eq!(host2.parser.screen().contents(), eager2.screen().contents());

    // 3. `\x1b\x80` followed by `[32mGREEN` must also preserve exact SGR parity.
    let mut host3 = screen();
    let mut eager3 = vt100::Parser::new(24, 80, HISTORY);
    host3.process(b"\x1b\x80");
    eager3.process(b"\x1b\x80");
    host3.process(b"[32mGREEN");
    eager3.process(b"[32mGREEN");
    host3.ensure_vt_caught_up();
    assert_eq!(
        host3.parser.screen().state_formatted(),
        eager3.screen().state_formatted()
    );
    assert_eq!(host3.parser.screen().fgcolor(), vt100::Color::Idx(2));
}

#[test]
fn decstbm_pinned_header_and_footer_survive_lazy_bursts_when_cursor_starts_outside_region() {
    // Case 1: DECSTBM + CUP to row 1 in chunk 1, then `PINNED HEADER\r\n` + 2,500 lines
    // (and then >1.5 MiB more logs) in subsequent plain chunks.
    let mut host = screen_sized(24, 80);
    let mut eager = vt100::Parser::new(24, 80, HISTORY);
    host.process(b"\x1b[2;24r\x1b[1;1H");
    eager.process(b"\x1b[2;24r\x1b[1;1H");

    let mut body = Vec::with_capacity(64 * 1024);
    body.extend_from_slice(b"PINNED HEADER\r\n");
    for i in 0..2500 {
        let _ = write!(body, "scroll-line-{i:04}\r\n");
    }
    host.process(&body);
    eager.process(&body);

    // Once cursor entered rows 2..24, subsequent >1.5 MiB logs run lazily while preserving row 0.
    let after_header = host.vt_cursor;
    let mut big = Vec::with_capacity(1600 * 1024);
    let mut i = 0usize;
    while big.len() < 1536 * 1024 {
        let _ = write!(big, "post-header-{i:06} 0123456789abcdef\r\n");
        i += 1;
    }
    for chunk in big.chunks(8192) {
        host.process(chunk);
        eager.process(chunk);
    }
    assert_eq!(
        host.vt_cursor, after_header,
        "once cursor is inside DECSTBM region, subsequent logs must stay lazy"
    );
    host.ensure_vt_caught_up();
    assert_eq!(host.parser.screen().contents(), eager.screen().contents());
    assert!(
        host.parser.screen().contents().starts_with("PINNED HEADER"),
        "row 0 must still contain PINNED HEADER, got:\n{}",
        host.parser.screen().contents()
    );

    // Case 2: Pinned footer below DECSTBM region (`\x1b[1;20r\x1b[22;1H`).
    let mut host_f = screen_sized(24, 80);
    let mut eager_f = vt100::Parser::new(24, 80, HISTORY);
    host_f.process(b"\x1b[1;20r\x1b[22;1H");
    eager_f.process(b"\x1b[1;20r\x1b[22;1H");
    let mut footer_flood = Vec::with_capacity(48 * 1024);
    footer_flood.extend_from_slice(b"FOOTER-ROW-22\r\nFOOTER-ROW-23\r\n");
    for j in 0..2500 {
        let _ = write!(footer_flood, "footer-tail-{j:04}\r\n");
    }
    host_f.process(&footer_flood);
    eager_f.process(&footer_flood);
    host_f.ensure_vt_caught_up();
    assert_eq!(
        host_f.parser.screen().contents(),
        eager_f.screen().contents()
    );
    assert!(host_f.parser.screen().contents().contains("FOOTER-ROW-22"));
    assert!(host_f.parser.screen().contents().contains("FOOTER-ROW-23"));
}

fn screen() -> Screen {
    screen_sized(24, 80)
}

#[test]
fn live_overflow_resync_emits_visible_only_full_while_attach_keeps_full_history() {
    let generation = nonce().unwrap();
    let mut host = screen();
    // Populate well past HISTORY (2,000 rows) so scrollback is completely full.
    for i in 0..3000 {
        host.process(
            format!(
                "\x1b[32mINFO\x1b[0m row-{i:04} 0123456789abcdef0123456789abcdef0123456789abcdef\r\n"
            )
            .as_bytes(),
        );
    }

    // 1. Cold attach (initial()) must deliver full 2,000-row scrollback history.
    let (init_kind, init_full, mut cursor) =
        host.initial(&generation, AttachMode::Sync(None, true));
    assert_eq!(init_kind, FULL);
    assert_eq!(init_full[0] & 1, 0, "cold attach must not set cursor_lost");
    assert_eq!(
        init_full[0] & 2,
        2,
        "2,000-row cap must set history_truncated"
    );
    assert!(
        init_full.len() > 100_000,
        "expected full 2,000-row scrollback > 100 KiB, got {} B",
        init_full.len()
    );
    let mut init_vt = vt100::Parser::new(24, 80, HISTORY);
    init_vt.process(&init_full[56..]);
    init_vt.screen_mut().set_scrollback(HISTORY);
    assert_eq!(init_vt.screen().scrollback(), HISTORY);

    // 2. Push > Journal::WINDOW so next_frame() hits live-overflow resync().
    let flood = overflow_bytes();
    host.process(&flood);
    host.process(b"\x1b[1;36mVISIBLE-TAIL-ONLY\x1b[0m\r\n");

    let (overflow_kind, overflow_full) = host
        .next_frame(&generation, AttachMode::Sync(None, true), &mut cursor)
        .unwrap();
    assert_eq!(overflow_kind, FULL);
    assert_eq!(
        overflow_full[0] & 1,
        1,
        "live overflow must set cursor_lost GAP bit"
    );
    assert_eq!(
        overflow_full[0] & (upload::SUPPORTED | upload::RESUMABLE),
        upload::SUPPORTED | upload::RESUMABLE
    );
    let reported_offset = u64::from_be_bytes(overflow_full[1..9].try_into().unwrap());
    assert_eq!(reported_offset, host.journal.head());
    assert_eq!(&overflow_full[9..52], generation.as_bytes());
    assert_eq!(
        u16::from_be_bytes([overflow_full[52], overflow_full[53]]),
        80
    );
    assert_eq!(
        u16::from_be_bytes([overflow_full[54], overflow_full[55]]),
        24
    );
    assert!(
        overflow_full.len() * 15 < init_full.len(),
        "expected visible-only overflow FULL ({} B) to be >15x smaller than full history ({} B)",
        overflow_full.len(),
        init_full.len()
    );
    let mut overflow_vt = vt100::Parser::new(24, 80, HISTORY);
    overflow_vt.process(&overflow_full[56..]);
    assert!(!overflow_vt.screen().alternate_screen());
    assert_eq!(
        overflow_vt.screen().contents(),
        host.parser.screen().contents()
    );
    assert!(
        overflow_vt
            .screen()
            .contents()
            .contains("VISIBLE-TAIL-ONLY")
    );
    overflow_vt.screen_mut().set_scrollback(HISTORY);
    assert_eq!(
        overflow_vt.screen().scrollback(),
        0,
        "live overflow FULL must not include scrollback rows"
    );

    // 2b. Alt-screen live overflow emits visible-only FULL whose &snapshot[6..] restores alt-screen.
    host.process(b"\x1b[?1049h");
    host.process(&flood);
    host.process(b"\x1b[2J\x1b[3;6HALT-OVERFLOW-VISIBLE");
    let (alt_kind, alt_full) = host
        .next_frame(&generation, AttachMode::Sync(None, true), &mut cursor)
        .unwrap();
    assert_eq!(alt_kind, FULL);
    assert_eq!(alt_full[0] & 1, 1);
    assert!(
        alt_full.len() * 15 < init_full.len(),
        "expected alt-screen overflow FULL ({} B) to be visible-only",
        alt_full.len()
    );
    let mut alt_vt = vt100::Parser::new(24, 80, HISTORY);
    alt_vt.process(&alt_full[56..]);
    assert!(alt_vt.screen().alternate_screen());
    assert_eq!(alt_vt.screen().contents(), host.parser.screen().contents());
    assert!(alt_vt.screen().contents().contains("ALT-OVERFLOW-VISIBLE"));
    host.process(b"\x1b[?1049l");
}
