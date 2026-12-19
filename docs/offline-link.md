# Ghost Link on a hotspot

As a paired phone user, I should be able to continue or reopen a Mac terminal with mobile data off, if I want to work over my hotspot.

Keep healthy streams through route loss. Retry failed attaches in foreground with backoff, preserve history while unreachable, cancel on detach and ignore stale callbacks across rotation. Repeated events must never duplicate a shell. Reject malformed addresses and mismatched identities. Offline short-code rendezvous and bypassing hotspot isolation are out of scope.

## Architecture

1. Hub and terminal UI render action and connection state. LinkAccess owns Android route signals as hints to the transport. LinkConnection and RetrySchedule own foreground recovery and shell dispatch. Core stays Android-free.
2. Reuse RouteChanges, ShellPhase, LinkLifetime, Node and authenticated EndpointAddr tickets. Continue dialing existing tickets. Refresh host invitations on demand and use iroh local lookup alongside N0 to recover stale addresses. Report the selected IP path separately from relay and unknown paths.
3. No new general state machine. Node owns discovery for its lifetime. Scope any Android multicast lock to active Link use. Discovery supplies hints only. Endpoint identity and host authorization remain mandatory. No UI polling or automatic replay of ambiguous creates.

## Verification

Run the opt-in test on a machine with a private address and multicast support from ghost-link.

```sh
cargo test --locked -p ghost-link --features iroh multicast_recovers -- --ignored
```

The test uses two endpoints with DNS and relays disabled and an obsolete ticket. The paired Android instrumentation suite uses an emulator ticket and injects default-network loss separately.

On a phone, connect the Mac to its hotspot. Record the shell PID with `echo $$` and check the selected path in connection details. Disable mobile data without disabling tethering. Run the command again, then detach and attach with data still off. All three PIDs should match. Repeat with a pairing saved before the Mac joined the hotspot, after closing the phone app to clear in-memory hints. This last case checks multicast across the tethering interface.
