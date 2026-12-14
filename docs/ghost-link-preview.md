# GT-20 · Preview a host’s localhost service on Android

Ghost Terminal and Ghost Link host 0.23.22 · 14 December 2026

## Open the server in Chrome

1. Start a trusted HTTP app on the Mac or Linux host, listening on `127.0.0.1:6078`. Pair the phone with Ghost Link as usual.
2. In a host shell run `ghostctl preview 6078`. If several devices are paired, run `ghostctl list` and use `ghostctl preview 6078 DEVICE_ID`. This grants one device access to the port for 30 minutes. Reissuing the command replaces the grant and disconnects its previous user.
3. Tap the HTTP localhost link in the live remote shell, or open **Ghost Link → saved host → Preview port** and enter 6078. Confirm the host and port, then tap **Start preview**. A printed link alone never opens a connection.
4. Tap **Open in browser**. Enter username `ghost` and the eight-digit password displayed in Ghost Link. Don’t save it. Keep the generated address. A bare localhost URL in Chrome points at the phone.
5. Return to Ghost and tap **Hide** to keep typing in the terminal. **Manage preview** shows the address details and expiry. **Stop preview** disconnects the phone. To withdraw permission immediately on the host, run `ghostctl stop-preview 6078`.

The phone supports one active preview. Leaving Ghost Link, locking it or losing the connection ends the preview. With biometric lock enabled, use split screen so Ghost stays visible. Reopen after a disconnect. Ghost never replays an HTTP request.

### Limits

Use a trusted browser and development server. The proxy supports HTTP/1.1 and WebSocket upgrades. Upstream HTTPS, IPv6-only host servers and apps using their own Authorization header are unsupported. Same-origin URLs work best. Absolute localhost URLs embedded in scripts may still point to the phone. Avoid ports blocked by the browser. The browser can retain history and site data.

## What Tunnet teaches us

The closest analogy depends on who opens the URL. A public ngrok-style URL needs a reachable edge. Here the phone already runs Ghost and knows the Mac’s Iroh identity. Ghost can accept the browser connection locally and dial the Mac directly or through an encrypted Iroh relay.

Source review of [Tunnet at 3c49eb5](https://github.com/tunnetio/Tunnet/tree/3c49eb511fa46924f6e0d7bc2a6067d6fec854c2). These are distinct paths in that revision.

| Path | What the code does | Lesson for Ghost |
| --- | --- | --- |
| [Tunnel agent](https://github.com/tunnetio/Tunnet/blob/3c49eb511fa46924f6e0d7bc2a6067d6fec854c2/crates/tunnet-core/src/tunnel.rs#L150-L172) and [HTTPS edge](https://github.com/tunnetio/Tunnet/blob/3c49eb511fa46924f6e0d7bc2a6067d6fec854c2/crates/tunnet-edge/src/https.rs#L63-L109) | The agent dials out and registers a tunnel on a control stream. The public edge terminates browser TLS, selects a registered host using SNI and opens a stream back to the agent for each accepted connection. | Separate the lifetime of a preview from the lifetime of each socket. A public edge would introduce DNS, certificates and another party handling plaintext HTTP. Reserve that design for public sharing or webhooks. |
| [Serve](https://github.com/tunnetio/Tunnet/blob/3c49eb511fa46924f6e0d7bc2a6067d6fec854c2/crates/tunnet-core/src/serve.rs#L424-L487) | A listener on the mesh interface checks the connecting peer against the current access rules and proxies to a configured upstream. It signals readiness after bind and reports peer joins, departures and byte counts. | Model one service with an explicit audience, readiness and stop action. Ghost can do this without a mesh interface or internal CA. |
| [SDK open_stream](https://github.com/tunnetio/Tunnet/blob/3c49eb511fa46924f6e0d7bc2a6067d6fec854c2/crates/tunnet/src/node.rs#L391-L405) and [stream protocol](https://github.com/tunnetio/Tunnet/blob/3c49eb511fa46924f6e0d7bc2a6067d6fec854c2/crates/tunnet-core/src/stream.rs#L60-L119) | Resolve a peer, reuse a connection keyed by peer and protocol, open a bidirectional QUIC stream and write a destination header. The receiving loop dispatches each stream independently. | This is the reusable primitive. A page can load assets while a WebSocket stays open. One stream represents one TCP connection, which can carry many HTTP requests. |
| [Gateway proxy](https://github.com/tunnetio/Tunnet/blob/3c49eb511fa46924f6e0d7bc2a6067d6fec854c2/crates/tunnet-core/src/stream_proxy.rs#L42-L99) | Checks advertised destinations and authorizes the requesting peer and destination before connecting. | Narrow the header to a preview ID. Only ghostd selects the approved loopback address and port. |

The [Serve overview](https://github.com/tunnetio/Tunnet/blob/3c49eb511fa46924f6e0d7bc2a6067d6fec854c2/apps/docs/products/serve/index.md) describes a QUIC path at a high level. The Serve listener itself accepts TCP on the mesh. The separate stream protocol is the more useful implementation reference for Ghost. Pigeons provides a smaller example with a fixed SSH destination. Rayfish’s explicit local forward provides the port mapping UX.

## Connection flow

```text
 Android                                  Mac
 ┌──────────────────────┐                ┌──────────────────────┐
 │ Chrome               │                │ Dev server           │
 │ <id>.localhost:6078  │                │ localhost:6078       │
 └──────────┬───────────┘                └──────────▲───────────┘
            │ TCP                                   │ TCP
 ┌──────────▼───────────┐                ┌──────────┴───────────┐
 │ Ghost Terminal       │                │ ghostd               │
 │ Local preview proxy  │◄──────────────►│ Port forwarder       │
 └──────────────────────┘   Iroh QUIC    └──────────────────────┘
                           Encrypted
                         Direct / Relay
                        ghost/forward/1
```

The [Android preview proxy](../ghost-link/bindings/ghost-android/src/preview.rs) binds both phone loopback addresses. It tries the host port when unprivileged and falls back to a free port. A random localhost subdomain separates each preview. Browser HTTP Basic authentication is scoped to the origin. The proxy checks the Host and Origin, strips browser credentials and rewrites matching loopback redirects. Eight incorrect password attempts lock that preview until it is restarted. Other installed apps can access [Android loopback sockets](https://developer.android.com/privacy-and-security/security-tips), so the port number alone cannot authenticate a browser.

The [transport](../ghost-link/crates/ghost-link/src/transport.rs) reuses the paired identity. The dedicated `ghost/forward/1` connection itself identifies the preview. Its first stream selects the port. The [daemon](../ghost-link/apps/ghostd/src/preview.rs) checks the grant, probes IPv4 loopback and reports the remaining lifetime. The address stays fixed. Each HTTP transaction or upgraded WebSocket gets a separate stream. Four concurrent preview connections with at most 32 streams each have a separate admission limit from terminals.

Grant replacement, expiry, device revocation and host stop cancel active streams. Grants live in memory. A full shell running as the host user can invoke ghostctl itself. Port approval limits the forwarding feature and does not establish physical presence at the Mac.

## Verification

Rust tests cover paired Iroh streams, access checks, port isolation, simultaneous sockets, stop, HTTP responses and WebSocket frames. The paired Android test uses an isolated emulator daemon, a temporary identity and an HTTP fixture on port 6078 returning `gt20-ok`. Pass its invitation as `previewInvite` to PortPreviewTest, compare the device ID with logcat, approve and grant the port.

Chrome on an Android emulator received a WebSocket echo from a Mac loopback fixture. Cellular, forced relay and Wi-Fi handover still need field verification.
