//! Local discovery provides UDP candidates only. Never let an unauthenticated
//! LAN advertisement choose a relay, supply metadata or change a paired ID.
use super::Node;
use anyhow::Result;
use iroh::{
    EndpointId, TransportAddr,
    address_lookup::{AddressLookup, EndpointData, EndpointInfo, Error, Item},
};
use iroh_mdns_address_lookup::MdnsAddressLookup;
use n0_future::{StreamExt, boxed::BoxStream};
use std::net::{IpAddr, SocketAddr};

#[derive(Debug)]
struct LanLookup(MdnsAddressLookup);

impl Node {
    // Register after bind so multicast failures cannot disable N0 or direct dialing.
    pub(super) fn enable_lan(&self, advertise: bool) -> Result<()> {
        let mdns = MdnsAddressLookup::builder()
            .advertise(advertise)
            .build(self.endpoint.id())?;
        self.endpoint.address_lookup()?.add(LanLookup(mdns));
        Ok(())
    }
}

pub(super) fn private_ip(ip: IpAddr) -> bool {
    match ip.to_canonical() {
        IpAddr::V4(ip) => ip.is_private(),
        IpAddr::V6(ip) => ip.is_unique_local(),
    }
}

fn candidates(data: &EndpointData) -> Vec<SocketAddr> {
    data.ip_addrs()
        .copied()
        .filter(|addr| addr.port() != 0 && private_ip(addr.ip()))
        .collect()
}

fn local_item(id: EndpointId, item: Item) -> Option<Item> {
    let ips = candidates(&item);
    if item.endpoint_id() != id || ips.is_empty() {
        return None;
    }
    Some(Item::new(
        EndpointInfo::new(id).with_ip_addrs(ips),
        item.provenance(),
        item.last_updated(),
    ))
}

impl AddressLookup for LanLookup {
    fn publish(&self, data: &EndpointData) {
        let ips = candidates(data).into_iter().map(TransportAddr::Ip);
        self.0.publish(&EndpointData::from_iter(ips));
    }

    fn resolve(&self, id: EndpointId) -> Option<BoxStream<Result<Item, Error>>> {
        let results = self.0.resolve(id)?;
        Some(Box::pin(results.filter_map(move |result| match result {
            Ok(item) => local_item(id, item).map(Ok),
            Err(err) => Some(Err(err)),
        })))
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::transport::{B64, decode};
    use base64::Engine;
    use iroh::{Endpoint, EndpointAddr, SecretKey, endpoint::presets};
    use std::time::Duration;
    use tokio::{
        io::{AsyncReadExt, AsyncWriteExt},
        time::timeout,
    };

    #[test]
    fn adverts_cannot_set_relays_or_override_a_paired_identity() -> Result<()> {
        let id = SecretKey::from_bytes(&[1; 32]).public();
        let private = "192.168.43.10:4567".parse()?;
        let addr = EndpointAddr::new(id)
            .with_ip_addr(private)
            .with_ip_addr("127.0.0.1:8000".parse()?)
            .with_ip_addr("203.0.113.11:4567".parse()?)
            .with_ip_addr("192.168.43.12:0".parse()?)
            .with_relay_url("https://relay.invalid".parse()?);
        let item = Item::new(addr.into(), "test", None);
        let wrong = SecretKey::from_bytes(&[2; 32]).public();
        assert!(local_item(wrong, item.clone()).is_none());
        assert_eq!(
            local_item(id, item).unwrap().into_endpoint_addr(),
            EndpointAddr::new(id).with_ip_addr(private)
        );
        Ok(())
    }

    async fn stale_dial(host: &Node, client: &Node) -> Result<()> {
        let id = host.endpoint.id();
        let stale = EndpointAddr::new(id).with_ip_addr("127.0.0.1:1".parse()?);
        let ticket = B64.encode(serde_json::to_vec(&stale)?);
        let (out, incoming) = timeout(Duration::from_secs(8), async {
            tokio::try_join!(
                client.connect(&ticket, crate::transport::Protocol::Terminal),
                host.accept()
            )
        })
        .await??;
        assert_eq!(out.peer(), id.to_string());
        assert_eq!(incoming.peer(), client.endpoint.id().to_string());
        assert!(out.path_summary().direct_paths > 0);
        assert_eq!(out.path_summary().relay_paths, 0);
        let hint = client.recent.get_endpoint_info(id).unwrap();
        assert!(hint.ip_addrs().all(|addr| addr.port() != 1));
        // Android may notify route loss even though the direct socket still works.
        timeout(Duration::from_secs(3), async {
            let (_, mut tx) = out.outgoing().await?;
            tx.write_all(b"a").await?;
            let (mut rx, _) = incoming.incoming().await?;
            assert_eq!(rx.read_u8().await?, b'a');
            client.network_change().await;
            tx.write_all(b"b").await?;
            assert_eq!(rx.read_u8().await?, b'b');
            Ok::<_, anyhow::Error>(())
        })
        .await??;
        out.close();
        Ok(())
    }

    #[tokio::test]
    async fn stale_ticket_uses_fresh_hint_without_relay_or_dns() -> Result<()> {
        let host = Node::host(&[1; 32], true).await?;
        let client = Node::bind(&[2; 32], true).await?;
        let current = decode(&host.loopback_ticket()?)?;
        let discovery = iroh::address_lookup::memory::MemoryLookup::from_endpoint_info([current]);
        client.endpoint.address_lookup()?.add(discovery.clone());
        stale_dial(&host, &client).await?;
        discovery.remove_endpoint_info(host.endpoint.id());
        stale_dial(&host, &client).await
    }

    #[tokio::test]
    #[ignore = "requires multicast and a private IP on a live interface"]
    async fn multicast_recovers_stale_ticket_without_relay_or_dns() -> Result<()> {
        let host = Node::new(
            Endpoint::builder(presets::Minimal)
                .alpns(vec![crate::ALPN.to_vec()])
                .bind()
                .await?,
        );
        let client = Node::new(Endpoint::bind(presets::Minimal).await?);
        host.enable_lan(true)?;
        client.enable_lan(false)?;
        stale_dial(&host, &client).await
    }
}
