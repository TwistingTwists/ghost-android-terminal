# GT-20 · Preview a host’s localhost service on Android

Proposed · 14 December 2026 · Ghost Terminal and ghostd

A developer starts a web app at `http://localhost:6078` on their Mac. On the paired phone they tap the link in Ghost Link, confirm **Work Mac · 6078**, and open the page in Chrome over cellular. Saving a file on the Mac refreshes the page. The server stays bound to Mac loopback.

Offer **Preview port** on a saved host too. Preserve the path, query and fragment when opening a link. Terminal output alone must never start forwarding. Show the host, port, expiry and **Stop** while the preview is active, including while Chrome is in front.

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

## Proposed connection flow

```text
 Android                                  Mac
 ┌──────────────────────┐                ┌──────────────────────┐
 │ Chrome               │                │ Dev server           │
 │ localhost:6078       │                │ localhost:6078       │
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

1. Reuse the paired identity and [Iroh endpoint](../ghost-link/crates/ghost-link/src/transport.rs). Negotiate a separate application protocol, tentatively `ghost/forward/1`. The [current daemon](../ghost-link/apps/ghostd/src/main.rs) processes one incoming stream and closes the link. Keep that behavior for terminal sessions. Give previews their own accept loop and resource limits.
2. Request the port on a control stream. Check trust and a host-side grant scoped to the phone, loopback port and expiry. If approval is missing, offer one-time approval on the Mac. Return a short-lived preview ID bound to that peer. Older daemons should produce an update prompt.
3. Bind only on phone loopback. Prefer 6078. On collision, offer a different port and show the actual URL. Report a bind failure separately from a Mac connection refusal. A different origin can break absolute redirects and hard-coded live reload URLs.
4. On each new browser connection, open a stream, send the preview ID, recheck authorization and connect on the Mac. Acknowledge success or a typed failure before forwarding data. Bound concurrent streams, header size and dial time. Read headers inside bounded workers so a stalled first stream cannot block subsequent connections.
5. Follow Tunnet’s [bidirectional copy](https://github.com/tunnetio/Tunnet/blob/3c49eb511fa46924f6e0d7bc2a6067d6fec854c2/crates/tunnet-core/src/stream.rs#L146-L185) for backpressure and half-close handling. Track active tasks so stop, expiry and device revocation also close existing WebSockets. Never record request bodies, URLs, credentials or terminal contents.
6. Keep the preview alive independently of PTY attachment. If the Iroh connection breaks, revalidate the grant before accepting fresh streams. Let Chrome or the app reconnect. Never replay a POST or promise that a WebSocket survives a lost connection.

## Browser access is a separate permission

[Android’s security guidance](https://developer.android.com/privacy-and-security/security-tips) explains that other installed apps can connect to loopback ports. A raw TCP bridge lets those apps use the phone’s grant. Pairing authenticates Ghost to the Mac, while the browser still needs to authenticate to Ghost.

For the first release, target HTTP and WebSocket previews. Prototype a one-time browser handoff exchanged for a short-lived session at the Android proxy. Validate the expected Host and browser Origin where applicable, authenticate WebSocket upgrades, and strip preview credentials before forwarding. A random port alone is insufficient. Cookies are shared across ports on the same hostname, so verify isolation between previews and unrelated localhost services before committing to the exact URL. If Chrome cannot isolate the session safely, start with an app-owned preview and keep external Chrome support pending.

Defer generic TCP forwarding, arbitrary LAN targets, public URLs, automatic port discovery and upstream HTTPS certificate handling.

## Acceptance checks

- Load a Mac loopback-only server over cellular with no ADB, SSH, VPN or inbound port rule. Test both direct and relayed Iroh paths.
- Fetch parallel assets, submit a form once and keep WebSocket hot reload working while typing in the terminal. Compare typing latency with and without the preview.
- Test an occupied phone port, an offline Mac, a stopped server, an IPv6-only localhost server and an older daemon. Give a specific error for each unsupported case.
- Deny an unpaired phone, another port, a second Android app without a browser session and a cross-origin WebSocket. Confirm another localhost service cannot receive the preview credential.
- Stop or revoke during live reload. Confirm the open socket closes, new requests fail and the PTY remains attached. Switch networks during a POST and confirm Ghost never resends it.
