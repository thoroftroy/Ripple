//! Finding out which public address this device has, as seen from the internet.
//!
//! Behind a home router or a phone carrier's shared IPv4, a device's own network cards only know a private address, which
//! is useless to the other side. A STUN server answers one question: "which address and port did this packet come from?".
//! That is only worth knowing for the very socket the connection will use (every socket gets its own public port), so
//! [Stun] wraps the QUIC socket: questions go out of it, and the answers are picked out before QUIC sees them.
//!
//! A STUN server learns nothing except that some device at this address asked.

use quinn::udp::{RecvMeta, Transmit};
use quinn::{AsyncUdpSocket, Runtime, UdpPoller};
use std::collections::HashMap;
use std::io::{self, IoSliceMut};
use std::net::{IpAddr, Ipv4Addr, Ipv6Addr, SocketAddr, UdpSocket};
use std::pin::Pin;
use std::sync::{Arc, Mutex};
use std::task::{Context, Poll, ready};
use std::time::Duration;
use tokio::sync::mpsc;

/// Run by two different companies, so one being down or blocked doesn't matter.
const SERVERS: [&str; 2] = ["stun.l.google.com:19302", "stun.cloudflare.com:3478"];
const COOKIE: [u8; 4] = [0x21, 0x12, 0xA4, 0x42];

type Pending = Mutex<HashMap<[u8; 12], mpsc::UnboundedSender<SocketAddr>>>;

#[derive(Debug)]
pub struct Stun {
    inner: Arc<dyn AsyncUdpSocket>,
    /// The same socket again, for sending questions.
    raw: UdpSocket,
    pending: Pending,
}

impl Stun {
    pub fn wrap(sock: UdpSocket) -> io::Result<Arc<Stun>> {
        sock.set_nonblocking(true)?;
        let raw = sock.try_clone()?;
        let inner = quinn::TokioRuntime.wrap_udp_socket(sock)?;
        Ok(Arc::new(Stun { inner, raw, pending: Mutex::new(HashMap::new()) }))
    }

    /// The public addresses of this socket, IPv4 and IPv6 where the network has them. Waits at most `wait`, usually far less.
    /// Empty when there is no internet or the network blocks STUN.
    pub async fn public_addrs(&self, wait: Duration) -> Vec<SocketAddr> {
        let servers: Vec<String> = match std::env::var("RIPPLE_STUN") {
            Ok(v) => v.split(',').filter(|s| !s.is_empty()).map(String::from).collect(),
            Err(_) => SERVERS.iter().map(|s| s.to_string()).collect(),
        };
        self.ask(&servers, wait).await
    }

    async fn ask(&self, servers: &[String], wait: Duration) -> Vec<SocketAddr> {
        let (tx, mut rx) = mpsc::unbounded_channel();
        let mut ids: Vec<[u8; 12]> = vec![];
        let mut found: Vec<SocketAddr> = vec![];
        let questions = async {
            let mut lookups = tokio::task::JoinSet::new();
            for s in servers.iter().cloned() {
                lookups.spawn(async move { tokio::net::lookup_host(s).await.map(|i| i.collect::<Vec<_>>()).unwrap_or_default() });
            }
            let mut targets: Vec<([u8; 12], SocketAddr)> = vec![];
            let mut tick = tokio::time::interval(Duration::from_millis(250));
            let mut after_both: Option<tokio::time::Instant> = None;
            loop {
                let settle = after_both;
                tokio::select! {
                    Some(r) = lookups.join_next(), if !lookups.is_empty() => {
                        let addrs = r.unwrap_or_default();
                        // One question over IPv4 and one over IPv6 for each server.
                        for a in [addrs.iter().find(|a| a.is_ipv4()), addrs.iter().find(|a| a.is_ipv6())].into_iter().flatten() {
                            let mut id = [0u8; 12];
                            id.copy_from_slice(&crate::util::random_bytes(12));
                            self.pending.lock().unwrap().insert(id, tx.clone());
                            ids.push(id);
                            targets.push((id, *a));
                            self.send(&id, *a);
                        }
                    }
                    Some(a) = rx.recv() => {
                        if !found.contains(&a) { found.push(a); }
                        // With an answer in hand, give the others only a moment more.
                        let more = if found.iter().any(|a| a.is_ipv4()) && found.iter().any(|a| a.is_ipv6()) { 30 } else { 300 };
                        let at = tokio::time::Instant::now() + Duration::from_millis(more);
                        after_both = Some(after_both.map_or(at, |b| b.min(at)));
                    }
                    _ = tick.tick() => for (id, a) in &targets { self.send(id, *a); },
                    _ = async { match settle { Some(t) => tokio::time::sleep_until(t).await, None => std::future::pending().await } } => break,
                }
            }
        };
        let _ = tokio::time::timeout(wait, questions).await;
        let mut p = self.pending.lock().unwrap();
        ids.iter().for_each(|i| { p.remove(i); });
        found
    }

    fn send(&self, id: &[u8; 12], to: SocketAddr) {
        let mut q = [0u8; 20];
        q[1] = 1; // binding request
        q[4..8].copy_from_slice(&COOKIE);
        q[8..].copy_from_slice(id);
        // An IPv6 socket reaches IPv4 addresses in their mapped form.
        let six = self.raw.local_addr().map(|a| a.is_ipv6()).unwrap_or(false);
        let to = match to {
            SocketAddr::V4(v4) if six => SocketAddr::new(IpAddr::V6(v4.ip().to_ipv6_mapped()), v4.port()),
            _ => to,
        };
        let _ = self.raw.send_to(&q, to);
    }

    /// True when this datagram was an answer to one of our questions, so QUIC must not see it.
    fn take(&self, d: &[u8]) -> bool {
        // QUIC packets always have the second highest bit of the first byte set; STUN messages never do.
        if d.len() < 20 || d[0] & 0xC0 != 0 || d[4..8] != COOKIE {
            return false;
        }
        let mut id = [0u8; 12];
        id.copy_from_slice(&d[8..20]);
        let Some(tx) = self.pending.lock().unwrap().get(&id).cloned() else { return false };
        if let Some(a) = parse(d) {
            let _ = tx.send(a);
        }
        true
    }
}

/// The address inside a STUN "binding success" answer.
fn parse(d: &[u8]) -> Option<SocketAddr> {
    if d.get(..2)? != [1, 1] {
        return None;
    }
    let mut i = 20;
    while let Some(h) = d.get(i..i + 4) {
        let (kind, len) = (u16::from_be_bytes([h[0], h[1]]), u16::from_be_bytes([h[2], h[3]]) as usize);
        let v = d.get(i + 4..i + 4 + len)?;
        // XOR-MAPPED-ADDRESS: scrambled with the cookie and id, because some routers rewrite addresses they recognise.
        if kind == 0x0020 && len >= 8 {
            let port = u16::from_be_bytes([v[2], v[3]]) ^ 0x2112;
            let key = &d[4..20];
            let ip = match (v[1], len) {
                (1, _) => IpAddr::V4(Ipv4Addr::from(std::array::from_fn::<u8, 4, _>(|n| v[4 + n] ^ key[n]))),
                (2, 20..) => IpAddr::V6(Ipv6Addr::from(std::array::from_fn::<u8, 16, _>(|n| v[4 + n] ^ key[n]))),
                _ => return None,
            };
            return Some(SocketAddr::new(ip, port));
        }
        i += 4 + len.div_ceil(4) * 4;
    }
    None
}

impl AsyncUdpSocket for Stun {
    fn create_io_poller(self: Arc<Self>) -> Pin<Box<dyn UdpPoller>> {
        self.inner.clone().create_io_poller()
    }
    fn try_send(&self, t: &Transmit) -> io::Result<()> {
        self.inner.try_send(t)
    }
    fn poll_recv(&self, cx: &mut Context, bufs: &mut [IoSliceMut<'_>], meta: &mut [RecvMeta]) -> Poll<io::Result<usize>> {
        let n = ready!(self.inner.poll_recv(cx, bufs, meta))?;
        for (b, m) in bufs.iter().zip(meta.iter_mut()).take(n) {
            // Several datagrams can arrive glued together, but only when they come from the same sender and have the same size,
            // so looking at the first is enough. An emptied entry is skipped by QUIC.
            if self.take(&b[..m.len.min(m.stride)]) {
                m.len = 0;
            }
        }
        Poll::Ready(Ok(n))
    }
    fn local_addr(&self) -> io::Result<SocketAddr> {
        self.inner.local_addr()
    }
    fn max_transmit_segments(&self) -> usize {
        self.inner.max_transmit_segments()
    }
    fn max_receive_segments(&self) -> usize {
        self.inner.max_receive_segments()
    }
    fn may_fragment(&self) -> bool {
        self.inner.may_fragment()
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    /// A tiny STUN server that answers with the sender's address, scrambled as the standard says.
    async fn server() -> String {
        let s = tokio::net::UdpSocket::bind("127.0.0.1:0").await.unwrap();
        let at = s.local_addr().unwrap().to_string();
        tokio::spawn(async move {
            let mut b = [0u8; 100];
            while let Ok((_, from)) = s.recv_from(&mut b).await {
                let IpAddr::V4(ip) = from.ip() else { continue };
                let mut r = vec![1, 1, 0, 20];
                r.extend_from_slice(&b[4..20]);
                r.extend_from_slice(&[0x80, 0x22, 0, 3, b'a', b'b', b'c', 0]); // another attribute first, with padding
                r.extend_from_slice(&[0, 0x20, 0, 8, 0, 1]);
                r.extend_from_slice(&(from.port() ^ 0x2112).to_be_bytes());
                r.extend(ip.octets().iter().zip(COOKIE).map(|(a, k)| a ^ k));
                let _ = s.send_to(&r, from).await;
            }
        });
        at
    }

    #[tokio::test]
    async fn learns_the_address_of_the_socket_that_carries_quic() {
        let (ep, stun) = crate::net::endpoint(0, None).unwrap();
        let got = stun.ask(&[server().await], Duration::from_secs(2)).await;
        assert_eq!(got, vec![SocketAddr::from(([127, 0, 0, 1], ep.local_addr().unwrap().port()))]);
        assert!(stun.pending.lock().unwrap().is_empty());
    }

    #[tokio::test]
    async fn gives_up_in_time_without_an_answer() {
        let (_ep, stun) = crate::net::endpoint(0, None).unwrap();
        let t = std::time::Instant::now();
        assert!(stun.ask(&["127.0.0.1:9".into()], Duration::from_millis(300)).await.is_empty());
        assert!(t.elapsed() < Duration::from_secs(1));
    }

    #[test]
    fn broken_answers_are_ignored() {
        assert_eq!(parse(&[]), None);
        assert_eq!(parse(&[1, 1, 0, 8, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0x20, 0, 200, 1]), None);
    }
}
