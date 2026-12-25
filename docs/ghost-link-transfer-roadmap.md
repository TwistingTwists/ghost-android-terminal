---
title: "Ghost Link file transfer performance and large-file roadmap"
type: roadmap
topic: "quic-file-transfer-perf"
status: active
date: "2026-12-25"
created: "2026-12-25 09:24 UTC"
related: "experiments/020-quic-file-transfer-perf"
---

# Ghost Link File Transfer Performance & Large-File Roadmap

Current state, measured 256 MiB baseline, and phased direction for scaling Ghost Link file transfers to **500 MiB – 4 GiB+** with high throughput, low bufferbloat, and fast automatic resume.

Full evidence and execution artifacts live in experiment `020-quic-file-transfer-perf`:

- [Measured 256 MiB baseline & QUIC audit](experiments/020-quic-file-transfer-perf/findings/01-2026-12-25-09-24-31-256mb-transfer-baseline.md)
- [Phased optimization plan](experiments/020-quic-file-transfer-perf/plans/01-2026-12-25-09-24-32-quic-transfer-roadmap.md)
- [Latest checkpoint](experiments/020-quic-file-transfer-perf/checkpoints/01-2026-12-25-09-24-32-baseline-recorded.md)

## Where things stand (measured 2026-12-25)

1. **500 MiB transfers are rejected immediately.** `files::LIMIT` hard-caps transfers at **256 MiB** in `ghost-link`, `ghostctl offer`, `ghostd`, and Android `LinkFiles.kt`. Both sides also enforce a **600-second wall-clock timeout** (not an inactivity watchdog) and perform **2x local disk copies** on offer, Android upload staging, and Android Downloads export.
2. **Protocol resume works, but is manual and linear.** A mid-transfer drop at 64 MiB resumed cleanly from exact offset `67,108,864` after `135 ms` of prefix BLAKE3 verification. However, `HostTransfer` does not auto-retry transient drops, and every resume linearly re-hashes bytes `0..pos` on both devices.
3. **QUIC transport is completely untuned (`Endpoint::builder(presets::N0)`).** Pinned `iroh 1.7.0` / `noq-proto 1.7.0` defaults to **CUBIC**, `stream_receive_window = 1.19 MiB` (tuned for 100 Mbps @ 100 ms RTT), `send_window = 9.54 MiB`, and `ack_frequency = None`.
4. **Live 256 MiB baseline (Mac <-> `himanshu-local`, 2.4 GHz 72.2 Mb/s Wi-Fi, direct private IP, idle RTT 3.9 ms):**
   - **`Get` (host `ghostctl offer` -> Mac):** **4.16 MiB/s (34.92 Mbps)** in `61.5 s` — **94.8% of raw single-stream TCP** (`4.39 MiB/s`), `29 ms` loaded RTT, `+2.31%` wire overhead. Host logged `9` `UdpSndbufErrors` because Linux `net.core.wmem_max` is `208 KiB` (clamping `netwatch`'s `7 MiB` request).
   - **`Put` (Mac -> host, 192 MiB resumed leg):** **1.77 MiB/s (14.89 Mbps)** in `108.3 s` — **70.4% of raw single-stream TCP** (`2.52 MiB/s`). Loaded RTT inflated to **`737 ms`** (~190x idle) with **`2.816%` packet loss** (`4,132 / 146,735`) and `+5.34%` wire overhead. Host `UdpRcvbufErrors = 0`, confirming Wi-Fi/AP queue tail-drops under CUBIC.
   - **Mac loopback QUIC (256 MiB):** **213.09 MiB/s (1,787.50 Mbps)** in `1.201 s`, `0` drops.

## Future direction (ordered phases)

1. **Phase 0 — Measure & prove QUIC transport wins first:** Build a repeatable `ghost-link` transfer benchmark + `qlog` capture; A/B test **BBRv3** (already compiled into `noq-proto 1.7.0`) vs **CUBIC** on Wi-Fi, high-RTT WAN/5G (where `1.19 MiB` `stream_receive_window` bites), and real Android hardware (verify GSO/GRO and flash stalls).
2. **Phase 1 — Remove 500 MiB+ correctness & mobile blockers:** Raise/decouple the 256 MiB cap, replace the 600 s wall timeout with an inactivity watchdog, eliminate 2x staging copies (reflink/hardlink on host, single-pass hash-while-copy on Android), and bind active Android transfers to `TerminalService` foreground service + `WifiLock`.
3. **Phase 2 — Tune QUIC transport:** Enable BBRv3, raise `stream_receive_window` (8–16 MiB) and `send_window` (16–32 MiB), evaluate `AckFrequencyConfig` for Wi-Fi airtime, reuse warm direct connections, and report achieved UDP `SO_RCVBUF`/`SO_SNDBUF` in `ghost doctor`.
4. **Phase 3 — Pipeline app I/O:** Decouple disk I/O from QUIC stream reads/writes with reusable 256 KiB–1 MiB buffers so disk flushes never starve `MAX_STREAM_DATA`, and move bulk transfers to a versioned raw-stream bulk ALPN (`ghost/files/1`) with clean fallback to `Request::Files`.
5. **Phase 4 — Fast, automatic resume:** Auto-reconnect with exponential backoff in `HostTransfer` plus fixed-block BLAKE3 / Bao verified streaming so resuming at 450 MiB validates in milliseconds and recovers single corrupt blocks.
