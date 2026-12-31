# Ghost Web

Ghost Web is the v1 browser front end for `ghostd`. A browser on the host or on the
same tailnet loads an embedded terminal page, pairs as an ordinary trusted device,
and attaches to a Ghost Link shell over one WebSocket. The listener is off by
default and terminal-only.

## User story

As a Ghost Terminal user, I should be able to open my Mac or Linux host in a browser, pair once and resume a shell, if I want to work from another device on my tailnet or from the same machine.

### Failure and boundary cases

- **Invalid or expired invitation:** `POST /api/pair` rejects the request without
  setting the pending pairing slot. The page returns to `Unpaired` and reports
  the failure. Issue a new invitation with `ghostctl invite`.
- **Cancel:** A cancelled request (page cancel, closed request, or timeout) frees
  the pending slot. A later `ghostctl approve` finds no live pending pairing.
- **Repeated pair clicks:** The page disables submitting while a request is in
  flight, and the server caps request body size and concurrent pairing attempts.
  The invitation is single-use, so a second request with the same invitation
  fails even after the first completes.
- **Live pending conflict:** While a live pending pairing exists,
  `ghostctl invite` and `ghostctl invite-code` are rejected with "Pairing
  already in progress". A second browser `POST /api/pair` is rejected without
  clobbering the existing pending pairing, which stays valid and approvable.
  Normally the single-use invitation has already been consumed, so that request
  returns 403 (invalid or no invitation); it returns 409 busy only when a valid
  unused invitation exists. A new invitation is only issued when no live
  pending exists.
- **Approval timeout:** The pending attempt expires at its 90-second deadline.
  The page returns to `Unpaired` and needs a fresh invitation.
- **Browser disconnect before approval:** Dropping the waiting request cancels
  the pending attempt and rolls back an approval in progress. A failed or
  aborted approval leaves no trusted device entry and issues no cookie.
- **Tab suspend, WebSocket drop, reconnect:** Input pauses when the socket drops.
  The PTY keeps running. Reopening the socket with the same cookie attaches with
  the existing `DELTA` or `FULL` sync cursor, and the page never replays
  keystrokes or paste.
- **Browser storage cleared:** The cookie and browser secret are gone, so the
  browser is `Unpaired` and must pair again with a fresh invitation and new
  secret. Previously created browser-owned shells remain on the host and are
  reachable with `ghostctl` locally. A fresh secret hashes to a new browser id,
  so the old shells stay owned by the old id.
- **Revoke during streaming:** `ghostctl revoke <browser-id>` closes the live
  WebSocket immediately through the existing revocation watch. Further `/ws`
  requests with that credential return 403, and `/api/me` returns 200
  `{"paired":false}`.
- **Server restart:** Existing Ghost Link behaviour applies: pairings live in
  `devices/` and survive, while running PTYs end with the daemon.
- **Unpaired or revoked browser:** Static pages still load. `/api/me` returns
  200 `{"paired":false}` when unpaired or revoked. `/ws` returns 401 only when
  the cookie is missing or invalid, and 403 when the identity is revoked. The
  page returns to `Unpaired`.
- **Second tab takeover:** Both tabs present the same browser id, so the newest
  connection supersedes the older connection under the existing single-writer
  rule. Before closing the superseded WebSocket, the server sends `ERROR`
  `Session taken over`. The old tab stops auto-reconnect, shows a manual
  "Reattach here" action, and does not loop. Reattaching from that tab
  supersedes the other tab.

### Non-goals for v1

- No `--bind`, no direct Wi-Fi or LAN listener, and no local TLS. Wi-Fi direct
  access is deferred.
- No phone-to-browser session handoff.
- No public relay and no browser Iroh transport. The browser uses HTTP and
  WebSocket through loopback or Tailscale Serve.
- No browser UI for files, tunnels, images, dictation, or handoff.
- No logout or credential rotation. Revoke on the host or clear the cookie and
  pair again.
- No cross-origin access and no authentication trust in `X-Forwarded-*` headers.
- No multiplexing several shells over one WebSocket; one WebSocket attaches one
  shell.

## Architecture overview

### Journey to layers

- **Browser UI (`web/` static assets embedded in `ghostd`):** the page, CSS,
  JavaScript, and vendored `ghostty-web` 0.4.0 with `libghostty-vt` 1.1.0 WASM.
  It renders the terminal, owns the pairing form and request state, reassembles
  Ghost Link frames from the WebSocket byte stream, keeps the sync cursor, and
  sends input, resize, and heartbeat frames. All assets come from the binary;
  there are no CDN or external requests.
- **Ghost Web adapter (ghostd web module):** serves the embedded assets, checks
  the Host allowlist and same-origin policy, runs `POST /api/pair`, and turns an
  authenticated WebSocket into one attached shell for the browser's peer id.
- **Existing Ghost Link primitives:** `Access` owns invitations, the single
  pending pairing slot, the trusted device table in `devices/`, revocation
  watches, and the session map. `Session` owns PTYs, owner filtering,
  single-writer attachment, the 1 MiB journal and screen, and sync cursors.

```text
Browser    TypeScript UI + libghostty-vt WASM + Canvas
              | same-origin HTTP and binary WebSocket, Ghost Link frames
ghostd     axum listener -> browser host/origin check -> cookie identity
              |
           existing Session manager (owner filter, single writer, journal)
              |
           PTY (unchanged)
```

### Existing primitives reused

- `ghostctl invite` and the 120-second single-use `ghost1...` invitation.
- The `Access.pending` paired-approval slot, `ghostctl approve <id>`,
  `ghostctl list`, and `ghostctl revoke <id>`, unchanged.
- The `devices/` trusted-device store and per-peer `watch` revocation signal.
- `Session.owner` filtering, local-only admin handling, and the single-writer
  rule where the same owner's newest connection supersedes the older one.
- `Session.attach` and its sync modes: the host journal, `DELTA` / `FULL`
  frames with generation, offset, columns, and rows, and the zero-keystroke-replay
  invariant.
- The Ghost Link wire codec: a 5-byte header (kind byte plus 32-bit big-endian
  length), `MAX_FRAME` 2 MiB, 64 KiB `DATA`, `RESIZE`, `REFRESH`, `PING` /
  `PONG`, `HEAD`, `DETACH`, `ERROR`, and the 6-second heartbeat.
- The same terminal-only capability boundary as other trusted peers: the browser
  identity is an ordinary trusted device; the v1 UI simply exposes no file,
  tunnel, image, dictation, or handoff controls.

### New-primitive gate

The only new primitive is the **browser identity and pairing adapter**. It is
needed because a browser has no Iroh Ed25519 endpoint key: HTTP and WebSocket
need a revocable device identity with a proof-of-possession credential, while
the invitation and explicit host-approval flow must stay exactly what
`ghostctl` already owns.

- **Narrow interface:** intent operations only: pair with an invitation and
  return approved/denied/timed out; authenticate a request cookie to a browser
  id. It exposes no internals and performs no terminal, PTY, or frame work.
- **Isolated state machines:** the server pairing attempt is
  `Idle -> Pending -> Approved | Cancelled | Expired` and the browser credential
  is `Unpaired <-> Paired(cookie)`; the page's request machine is separate. See
  [state machines](state-machines.md#ghost-web).
- **Owner and deadline live in `Access`:** the invitation (120 s, single use),
  pending slot (90 s, one live attempt), watch sender, and trusted device entry
  stay in `Access` beside phone pairing. The adapter only performs the
  slot operations and drops its attempt on cancel, timeout, or disconnect.
- **Terminal states stay terminal:** late approvals, duplicate pair replies, and
  stale watch notifications cannot revive or mutate a finished attempt.
- **Reuse litmus:** a future browser feature (for example file transfer) can
  reuse the same browser id, cookie authentication, owner filtering, and
  revocation without learning how pairing works; `ghostctl` keeps working
  unchanged.

## Security

- **Off by default and loopback only.** `ghostd --web` listens on
  `127.0.0.1:7681`. There is no `--bind` and no local TLS in v1.
  `--web-host <host[:port]>` only adds an exact-match Host allowlist entry for
  the HTTPS Tailscale Serve host (or an HTTPS reverse proxy). Without it, only
  `127.0.0.1:7681` and `localhost:7681` are accepted.
- **Host, scheme, and Origin checks.** Static routes check the Host allowlist.
  Loopback origins expect `http` on exact port 7681. `--web-host` entries
  expect `https` and default to port 443 when the port is omitted. Matching is
  literal against the Host header: the usual HTTPS Host omits default port 443,
  so omit the port for standard HTTPS/Tailscale Serve (for example
  `--web-host box.ts.net`, not `box.ts.net:443`; an explicit `:443` only
  matches a Host header that includes `:443`). Cross-scheme, cross-port, and
  cross-origin requests are rejected. `/api/pair` and `/ws`
  require an `Origin` header matching an allowed host/authority, and
  `X-Forwarded-*` headers are never trusted for authentication. A direct HTTP
  LAN bind is not supported.
- **Browser identity is a normal device.** The browser id is the lowercase hex
  SHA-256 of a 32-byte secret generated by the browser (64 hex characters). It
  is stored in `devices/` and is never `"local"`. A loopback source address
  never grants admin access, because Tailscale Serve also connects over
  loopback. Existing `Session.owner` filtering means a browser cannot list or
  attach shells owned by another peer or by `local`.
- **Credential handling.** On approval the server sets an `HttpOnly`,
  `SameSite=Strict` cookie. Over HTTPS (such as Tailscale Serve) the cookie is
  `Secure` and uses the `__Host-` prefix. No token appears in URLs or logs.
- **Pairing bounds.** Invitation is single use with a 120-second TTL, and a new
  invitation is only issued when no live pending pairing exists. The pending
  slot accepts one live attempt for 90 seconds; a second request is rejected
  without clobbering it. Pair request bodies have a short read timeout and size
  cap, and concurrent pairing attempts are bounded. Failed or aborted approvals
  leave no trusted device state, and a client cancel rolls back an approval.
- **Headers and assets.** Pages use a same-origin Content-Security-Policy whose
  `connect-src` allowlists only exact same-origin or configured WebSocket
  origins (`ws://127.0.0.1:7681`, `ws://localhost:7681`, and the configured
  `--web-host` `ws`/`wss` authorities), not broad `ws:`/`wss:`. API responses
  are `no-store`. All assets, including WASM, are embedded in the binary and
  work offline.
- **Revocation.** Revoking the browser id removes trust and closes any live
  WebSocket through the existing watch. A revoked identity gets 403 on `/ws`
  (401 only when the cookie is missing or invalid); `/api/me` returns 200
  `{"paired":false}`. v1 has no logout/rotation; clear the cookie or revoke and
  re-pair.

## Protocol and WebSocket mapping

The WebSocket carries the **same binary Ghost Link frames** as a `ghost/terminal/1`
stream, over one ordered, reliable byte stream. JavaScript reassembles the
5-byte frame header and payload across WebSocket message boundaries and rejects
invalid or oversized frames. Server and browser enforce the existing frame
length limits; an oversized or malformed frame closes the connection.

- One WebSocket corresponds to one attached shell. After authenticating the
  cookie, the server maps the socket to a browser peer id and attaches a
  `Session` the browser owns (create or attach, with an optional sync cursor).
- Browser-to-server frames include `DATA`, `RESIZE`, `REFRESH`, `PING`, and
  `DETACH`. Server-to-browser frames include `DATA`, `FULL`, `DELTA`,
  `HEAD`, `PONG`, `DETACH`, and `ERROR`.
- **Keepalive:** the browser sends the existing `PING` every 6 seconds while
  the WebSocket is open, including in hidden tabs. Browser timer throttling or
  suspension may still cause a reconnect when the tab returns. In sync mode the
  host replies `HEAD` with the current journal offset and `PONG`.
- **Reconnect and sync:** the page keeps the last `(generation, offset, cols,
  rows)` cursor. Reconnecting sends it with the attach request; `ghostd`
  returns a `DELTA` suffix when it is still valid, otherwise a `FULL` screen.
  Alternate-screen transitions, geometry changes, missing generation, and
  overflow keep the existing `FULL` rules.
- **No input replay:** keystrokes and paste are never journaled, queued across
  drops, or replayed. The page pauses input while disconnected.
- **Detach:** closing the socket sends or implies `DETACH` and leaves the PTY
  running. A server restart ends the PTY, as with any other Ghost Link client.

## CLI and Tailscale Serve

```sh
ghostd --web                              # listener on 127.0.0.1:7681, off by default
ghostd --web --web-host my-mac.tail1234.ts.net
tailscale serve localhost:7681            # in another terminal on the host
ghostctl invite                           # prints a single-use ghost1... invitation
ghostctl list                             # see pending and trusted devices
ghostctl approve <browser-id>             # approve the ID shown in the browser
ghostctl revoke <browser-id>              # remove access; live sockets close
```

On the host, open `http://127.0.0.1:7681`. From another device, run Tailscale
Serve and open the HTTPS address it prints. Serve terminates TLS and proxies to
the loopback listener; pass `--web-host <tailnet-hostname>` so the Host and
Origin allowlist accepts that HTTPS name. `--web-host` is for the HTTPS
Tailscale Serve host (or an HTTPS reverse proxy) and expects HTTPS with default
port 443 when no port is given. Host matching is exact, so omit the port for
standard HTTPS/Tailscale Serve (for example `--web-host box.ts.net`, not
`box.ts.net:443`); an explicit `:443` is matched literally against the Host
header. A Tailscale IP alone cannot reach the loopback listener. No `--bind`
option exists in v1, and a direct HTTP LAN bind is not supported.

Pairing flow:

1. Paste the full `ghost1...` invitation or its token into the browser.
2. The browser generates a 32-byte secret, displays the browser id (lowercase
   hex SHA-256 of the secret, 64 characters), and calls `POST /api/pair`.
3. The host consumes the invitation, sets the single pending pairing slot, and
   the page waits up to 90 seconds while the host runs
   `ghostctl approve <browser-id>`. While a live pending pairing exists,
   `ghostctl invite` and `ghostctl invite-code` are rejected with "Pairing
   already in progress", and another browser pair request is rejected without
   clobbering the existing pending pairing, which stays valid. Because the
   single-use invitation is normally already consumed, that request usually
   returns 403; it returns 409 busy only with a valid unused invitation.
4. On approval the server sets the cookie and the page becomes paired. Approval
   is per browser id; the secret and cookie never appear in the URL or logs.
5. Clearing site data or cookies loses the pairing. Pair again with a fresh
   invitation; the new secret produces a new browser id, while old
   browser-owned shells remain on the host for `ghostctl` local access.

## Session ownership

- A browser is an ordinary trusted device identified by its 64-hex browser id,
  never `"local"`. Loopback is never admin.
- Browser-created shells record that browser id as `Session.owner`. Existing
  owner filtering limits discovery, attach, and termination to that owner;
  `local` (`ghostctl`) can still see and control every shell.
- Single-writer behaviour is unchanged: for the same owner, the newest
  connection supersedes the older connection. The second tab takes over the
  shell. The server sends the superseded connection `ERROR` `Session taken
  over` before closing it; that tab stops auto-reconnect and offers a manual
  "Reattach here" action that in turn supersedes the other tab.
- `DETACH` leaves the PTY alive. Shells created by a browser stay on the host
  when its storage is cleared or its id is revoked; only a matching browser id
  can attach them from a browser. A fresh secret is a new id. Revoking an id
  denies future browser access and closes its live socket.
- Revocation does not rewrite ownership. The host can inspect or terminate
  remaining shells with `ghostctl`.

## Verification

Run these commands after implementation; this document does not assert results.

- **Rust unit and integration tests** in the `ghostd` web module (for example
  `cargo test -p ghostd web` from `ghost-link/`): authentication, Origin/Host
  scheme and port checks, invitation single-use and expiry, pending conflict,
  timeout, and cancellation, approval rollback and revoke, WebSocket byte-stream
  framing, oversized frames, and close handling, `ERROR Session taken over`,
  and browser-owned session list, create, attach, reconnect sync, and no input
  replay.
- **JavaScript helper tests:** run `bun test` in the Ghost Web asset directory.
  These cover the pure protocol frame reassembly and connection helpers
  (including sync cursor decisions); they do not drive a browser.
- **Browser smoke:** a headless browser smoke was run against a mock server
  during implementation; it is not a committed CI suite. Repeatable steps:
  - page renders and accepts input, paste, and resize;
  - reconnect after tab suspend or socket drop restores the screen with no input
    replay;
  - a second tab takes over, receives `ERROR Session taken over`, and shows
    "Reattach here" without auto-reconnecting;
  - an unpaired browser gets 401 on `/ws`, a revoked browser gets 403, and
    `/api/me` returns `{"paired":false}`;
  - assets load with no external network requests (test offline).
- **Remote smoke:** repeat through `tailscale serve localhost:7681` with
  `--web-host <tailnet-hostname>` and verify the Host/Origin allowlist rejects
  other hosts, schemes, and ports.
