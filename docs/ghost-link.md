# Ghost Link · 0.23 roadmap

Keep reading on the phone when the network disappears. Reconnecting must never move the reader. Start with a full screen refresh on request. Only append when we can prove the old content is unchanged.

| Version | Scope |
| --- | --- |
| 0.23.1 | Read local scrollback and the current screen offline. Hold position until manual refresh. Keep the copy in memory for the life of the session. |
| 0.23.4 | Combined release for encrypted reading copies, persistent Rust PTYs and Iroh pairing. Attach by saved ID and request a full refresh. |
| 0.23.5–0.23.6 | Combined Ghost Link and optional Cohere Nano Redux dictation on main. |
| 0.23.7 | Share local terminal controls with attached shells, switch saved sessions and improve QR scanning. |
| 0.23.8 | Reattach automatically, restore the last shell by ID, keep offline reading position and offer a local biometric lock. |

## Still planned

- Synchronize screen revisions and history cursors. Fall back to a full screen on mismatch and mark history gaps.
- Discover sessions on a host beyond the shortcuts saved on this phone.
- Attach to existing tmux and Herdr sessions. Keep SSH compatibility.
- Test actual Wi-Fi and cellular handovers, forced relays, packet loss, bandwidth and battery on a physical phone.

The travel test is to read halfway up a long response, lose service, scroll and copy, then reconnect without losing the line. Only Refresh from server should take you back to live output.

[Implementation notes for 0.23.4](ghost-link-plan.md)
