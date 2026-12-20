# GT-20 · Open host services on Android

Ghost Terminal 0.24.13 and Ghost Link 0.24.8

## Open the server in Chrome

1. Start a trusted HTTP app on the Mac or Linux host, listening on `127.0.0.1:8791`. Pair the phone with Ghost Link.
2. In a host shell run `ghost tunnel 8791` and leave it running. In Herdr, choose a remote session if prompted. To request a specific port on the phone, run `ghost tunnel 8791 --local 9001` instead. Use a port from 1024 through 65535.
3. Tap the HTTP localhost link in the remote shell or open **Tunnels** from the saved host or shell menu. If a tunnel is already running, choose **Add on** for this host. Enter the host port and tap **Start tunnel**.
4. Check the host name, identity and phone port on the card. Tap **Show browser login**, then **Open**. Enter username `ghost` and the eight-digit password for this card. Don’t save it. **Copy URL** copies the generated address without the browser login. Keep the generated hostname even if the port matches.
5. Tap **Done** to return to your shell. **Stop** closes just that phone connection. Ctrl+C in the host shell or `ghostctl stop-forward 8791` withdraws the offer.

## When several hosts use the same port

Start a tunnel on each host. The phone tries the host port and up to 31 higher ports, then asks Android for an available port. It reserves both loopback addresses before reporting success. A fixed port never falls back or replaces another listener. Free the port and tap **Retry**, or restart the host command without `--local`. Reopening a running host and port reuses its existing listener.

Each tunnel has a fresh random browser origin and password. A disconnect stops the affected tunnel. Forgetting a host closes its tunnels. Locking or leaving Ghost Link closes all of them. With biometric lock enabled, use split screen so Ghost stays visible. Ghost never replays an HTTP request.

Older hosts support automatic allocation. Fixed ports and phone port reports require Ghost Link 0.24.8 on the host. Finish open shells before restarting ghostd. For a 30-minute grant without a running shell use `ghostctl preview 8791` instead. If several devices are paired, supply the intended device ID as the final argument.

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
