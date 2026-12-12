# ghost-link

A private Rust library for framed terminal streams. Enable the optional `iroh` feature for the authenticated QUIC transport. Callers authorize peers and own session lifetime, terminal emulation and credentials.

Run `cargo run --locked -p ghost-link --example frame` for a local example. The wire version is independent of the crate and Android versions. This initial API may change.
