# Control from a script

**Control** is behind Developer Mode by default. Open **About** from the sessions drawer (≡) and tap the version/About card 10 times to unlock Developer Mode, which reveals **Control** in the drawer. Then open **Control**, tap **Enable control**, and copy the access token. For access from an ADB-connected computer:

```sh
adb forward tcp:4739 tcp:4739
read -rs GHOSTTERM_TOKEN
export GHOSTTERM_TOKEN
./tools/ghostterm ping
./tools/ghostterm distro.install '{"environment":"alpine"}'
./tools/ghostterm distro.list
./tools/ghostterm session.open '{"environment":"alpine","title":"Alpine work"}'
./tools/ghostterm session.list
```

Paste the token at the silent `read` prompt, then press Enter. Use the ID returned by `session.open` in subsequent calls.

| Method | Fields |
| --- | --- |
| `ping` | None. Returns the protocol version. |
| `session.list` | None. Lists open sessions, including reconnecting ones. Each reports `command` (`argv`, `environment`, `mode`), `exitCode` (null), `disconnected`, `attempt` and `lastError`. A final exit removes the ID. |
| `session.open` | `environment` (`android`, `alpine`, `ubuntu`), optional `title`, `columns`, `rows` |
| `session.rename` | `id`, `title` |
| `session.send`, `session.paste` | `id`, `text`. Send a carriage return with `"\r"` to submit a command. |
| `session.key` | `id`, `key`, such as `Enter` or `Up` |
| `session.screen`, `session.close` | `id`. `session.screen` also reports `frames`, the number of frames the session has published, so a script can count how many updates a redraw took. |
| `session.resync` | `id`. The reconnect boundary: cancel a half-read escape sequence, put the modes back to their defaults, nudge the grid a column and back to force a repaint, and hold the frame until the repainted screen is finished. Reports `state` (the parser state it found: `ground`, `escape`, `csi`, `osc`, `string`), `cancelled`, `softReset`, `jiggled`, `ready` (`event` for a prompt mark, `idle` for a quiet window, `timeout` for the deadline), `ms`, and the byte counters `scanned`/`written`. |
| `session.resize` | `id`, `columns`, `rows` |
| `session.scroll` | `id`, signed `lines`. Zero returns to the live viewport. |
| `distro.list` | None |
| `distro.install`, `distro.cancel` | `environment` (`alpine`, `ubuntu`) |

Each TCP connection accepts one UTF-8 JSON request and returns one JSON response, both newline-terminated. The request contains `token`, `method`, and the method fields. A response contains `ok` and either `result` or `error`. The listener binds to device loopback and grants the token access to terminal input and output. Disable control in the app to revoke the token. Clear the ADB mapping with `adb forward --remove tcp:4739` when it is no longer needed.
