//! Linux interface ownership for crowded direct-address advertisements.

use std::collections::HashSet;
use std::time::Duration;

use futures_util::StreamExt;
use netlink_packet_core::{
    NLM_F_DUMP, NLM_F_DUMP_INTR, NLM_F_REQUEST, NetlinkMessage, NetlinkPayload,
};
use netlink_packet_route::{
    RouteNetlinkMessage as Message,
    address::AddressAttribute,
    link::{InfoKind, LinkAttribute, LinkInfo},
    route::{RouteAttribute, RouteType},
};
use netlink_proto::sys::{SocketAddr, protocols::NETLINK_ROUTE};

use super::{InterfaceRole, InterfaceRoles};

/// The kernel can deny or interrupt dumps. Never wait indefinitely for optional hints.
pub(super) async fn lookup() -> Option<InterfaceRoles> {
    let (mut connection, handle, _events) = netlink_proto::new_connection(NETLINK_ROUTE).ok()?;
    connection.set_forward_done(true);
    let read = async {
        let mut interfaces = Interfaces::default();
        // Only one dump can be active per socket. Resolve owners after both link and route data.
        for request in [
            Message::GetLink(Default::default()),
            Message::GetRoute(Default::default()),
            Message::GetAddress(Default::default()),
        ] {
            let mut request = NetlinkMessage::from(request);
            request.header.flags = NLM_F_REQUEST | NLM_F_DUMP;
            let mut replies = handle.request(request, SocketAddr::new(0, 0)).ok()?;
            loop {
                let reply = replies.next().await?;
                if reply.header.flags & NLM_F_DUMP_INTR != 0 {
                    return None;
                }
                match reply.payload {
                    NetlinkPayload::InnerMessage(message) => interfaces.observe(message),
                    NetlinkPayload::Done(done) if done.code == 0 => break,
                    _ => return None,
                }
            }
        }
        Some(interfaces.roles)
    };
    tokio::select! {
        roles = read => roles,
        () = connection => None,
        () = tokio::time::sleep(Duration::from_millis(250)) => None,
    }
}

#[derive(Default)]
struct Interfaces {
    defaults: HashSet<u32>,
    veth: HashSet<u32>,
    roles: InterfaceRoles,
}

impl Interfaces {
    fn observe(&mut self, message: Message) {
        match message {
            Message::NewLink(link) => {
                if link.attributes.iter().any(|attr| matches!(attr,
                    LinkAttribute::LinkInfo(info) if info.contains(&LinkInfo::Kind(InfoKind::Veth))
                )) {
                    self.veth.insert(link.header.index);
                }
            }
            Message::NewRoute(route)
                if route.header.destination_prefix_length == 0
                    && route.header.kind == RouteType::Unicast =>
            {
                for attr in route.attributes {
                    match attr {
                        RouteAttribute::Oif(index) => {
                            self.defaults.insert(index);
                        }
                        RouteAttribute::MultiPath(hops) => {
                            self.defaults
                                .extend(hops.iter().map(|hop| hop.interface_index));
                        }
                        _ => {}
                    }
                }
            }
            Message::NewAddress(addr) => {
                let index = addr.header.index;
                let role = if self.defaults.contains(&index) {
                    InterfaceRole::Preferred
                } else if self.veth.contains(&index) {
                    InterfaceRole::Veth
                } else {
                    InterfaceRole::Local
                };
                // On point-to-point links IFA_ADDRESS can be the peer.
                let mut ip = None;
                for attr in addr.attributes {
                    match attr {
                        AddressAttribute::Local(local) => {
                            ip = Some(local);
                            break;
                        }
                        AddressAttribute::Address(address) => ip = Some(address),
                        _ => {}
                    }
                }
                if let Some(ip) = ip {
                    self.roles
                        .entry(ip)
                        .and_modify(|owner| *owner = role.min(*owner))
                        .or_insert(role);
                }
            }
            _ => {}
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::node::iroh::endpoint::direct_hints;
    use netlink_packet_route::{address::AddressMessage, link::LinkMessage, route::RouteMessage};

    #[tokio::test]
    async fn crowded_host_keeps_the_container_uplink_and_shared_vpn_ip() {
        let mut interfaces = Interfaces::default();
        for index in 1..=17 {
            let mut link = LinkMessage::default();
            link.header.index = index;
            link.attributes
                .push(LinkAttribute::LinkInfo(vec![LinkInfo::Kind(
                    InfoKind::Veth,
                )]));
            interfaces.observe(Message::NewLink(link));
        }
        let mut default = RouteMessage::default();
        default.header.kind = RouteType::Unicast;
        default.attributes.push(RouteAttribute::Oif(17));
        interfaces.observe(Message::NewRoute(default));

        let mut addrs = Vec::new();
        let mut assign = |index, ip: std::net::IpAddr| {
            let mut addr = AddressMessage::default();
            addr.header.index = index;
            addr.attributes.push(AddressAttribute::Address(ip));
            interfaces.observe(Message::NewAddress(addr));
            addrs.push(std::net::SocketAddr::new(ip, 80));
        };
        for index in 1..=17 {
            assign(index, format!("10.0.0.{index}").parse().unwrap());
        }
        assign(18, "10.0.0.2".parse().unwrap());
        assign(18, "fd00::1".parse().unwrap());
        addrs.push("203.0.113.1:81".parse().unwrap());
        assert_eq!(
            direct_hints(addrs, std::future::ready(Some(interfaces.roles))).await,
            [
                "10.0.0.17:80",
                "10.0.0.2:80",
                "203.0.113.1:81",
                "[fd00::1]:80"
            ]
        );
    }
}
