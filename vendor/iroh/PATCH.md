# iroh 1.7.0 — force network change patch

Vendored from crates.io `iroh 1.7.0` (registry source, `.cargo_vcs_info.json`,
`Cargo.lock` and `Cargo.toml.orig` removed; `LICENSE-BSD3` kept).

## Why

`Endpoint::network_change()` only asks netwatch 0.20.3 to report interface
changes, and netwatch deduplicates on interface-state equality. When the OS
reports no interface change while packets are silently dropped (for example a
path that goes dead without a route callback), `network_change()` is a no-op.
Iroh 1.7.0 already contains the real major-change path internally
(`handle_network_change(true)`: transport rebind on a fresh UDP socket, relay
check, DNS reset, re-stun, and `notify_quic_network_change(true)` so noq sends
`LocalAddressChanged` to connections) but it is only reachable from tests.

This patch exposes that path as `iroh::Endpoint::force_network_change()`.

## Exact diff

```diff
--- a/src/endpoint.rs
+++ b/src/endpoint.rs
@@ -1739,6 +1739,15 @@
         self.inner.network_change().await;
     }
 
+    /// Force handling of a major network change even when the OS reports no interface change.
+    pub async fn force_network_change(&self) {
+        if self.is_closed() {
+            debug!("Attempting to force a closed endpoint to rebind. Ignoring.");
+            return;
+        }
+        self.inner.force_network_change(true).await;
+    }
+
     // # Methods to update internal state.
--- a/src/socket.rs
+++ b/src/socket.rs
@@ -1297,8 +1297,8 @@
             .ok();
     }
 
-    #[cfg(all(test, with_crypto_provider))]
-    async fn force_network_change(&self, is_major: bool) {
+    /// Force handling of a network change instead of relying on netwatch state change detection.
+    pub(crate) async fn force_network_change(&self, is_major: bool) {
         self.actor_sender
             .send(ActorMessage::ForceNetworkChange(is_major))
             .await
@@ -1396,7 +1396,6 @@
     ),
     /// Re-evaluate direct addresses, e.g. after configured external addresses changed.
     DirectAddrRefresh,
-    #[cfg(all(test, with_crypto_provider))]
     ForceNetworkChange(bool),
 }
 
@@ -1818,6 +1817,6 @@
                     self.update_direct_addresses(report.as_ref());
                 }
             }
-            #[cfg(all(test, with_crypto_provider))]
             ActorMessage::ForceNetworkChange(is_major) => {
                 self.handle_network_change(is_major);
             }
```

Enabled by `[patch.crates-io] iroh = { path = "../vendor/iroh" }` in
`ghost-link/Cargo.toml`.

## Maintenance

Upstream already carries the test-only `force_network_change(true)` hook. When
a released iroh exposes a public way to force a network change (or netwatch
stops deduplicating), drop this patch, point `iroh` back at crates.io, and
delete `vendor/iroh`. Re-check the diff on every iroh bump.
