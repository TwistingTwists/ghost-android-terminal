# Ghost Link · 0.23 roadmap

Keep reading on the phone when the network disappears. Reconnecting must never move the reader. Start with a full screen refresh on request. Only append when we can prove the old content is unchanged.

| Version | Scope |
| --- | --- |
| 0.23.1 | Read local scrollback and the current screen offline. Hold position until manual refresh. Keep the copy in memory for the life of the session. |
| 0.23.4 | Combined release for encrypted reading copies, persistent Rust PTYs and Iroh pairing. Attach by saved ID and request a full refresh. |
| 0.23.5 | Synchronize screen revisions and history cursors. Fall back to a full screen on mismatch and mark history gaps. |
| 0.23.6 | Handle path changes, relay fallback and resume. Never replay shell input or send mutations in 0-RTT. |
| 0.23.7 | List remote sessions and restore attachments using stable IDs. Distinguish detach from terminate. |
| 0.23.8 | Attach to existing tmux and Herdr sessions. Keep SSH compatibility. |
| 0.23.9 | Measure battery, bandwidth and recovery under packet loss, airplane mode and Android process death. |

The travel test is to read halfway up a long response, lose service, scroll and copy, then reconnect without losing the line. Only Refresh from server should take you back to live output.

[Implementation notes for 0.23.4](ghost-link-plan.md)
