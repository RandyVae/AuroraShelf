use bytes::Bytes;
use http_body_util::{BodyExt, Empty, Limited};
use hyper_util::rt::TokioIo;
use rustls::{pki_types::ServerName, ClientConfig};
use serde_json::Value;
use std::net::{IpAddr, Ipv4Addr, SocketAddr};
use std::sync::Arc;
use std::time::Duration;
use tokio::net::{lookup_host, TcpStream};
use tokio::task::JoinSet;
use tokio_rustls::TlsConnector;

const SYSTEM_DNS_TIMEOUT: Duration = Duration::from_millis(600);
const DOH_TIMEOUT: Duration = Duration::from_secs(5);
const MAX_DOH_BYTES: usize = 16 * 1024;

#[derive(Debug, Clone, Copy)]
struct DohProvider {
    ip: Ipv4Addr,
    sni: &'static str,
    path_prefix: &'static str,
    accept: &'static str,
}

const DOH_PROVIDERS: [DohProvider; 3] = [
    DohProvider {
        ip: Ipv4Addr::new(1, 1, 1, 1),
        sni: "cloudflare-dns.com",
        path_prefix: "/dns-query?type=A&name=",
        accept: "application/dns-json",
    },
    DohProvider {
        ip: Ipv4Addr::new(223, 5, 5, 5),
        sni: "dns.alidns.com",
        path_prefix: "/resolve?type=A&name=",
        accept: "application/dns-json",
    },
    DohProvider {
        ip: Ipv4Addr::new(8, 8, 8, 8),
        sni: "dns.google",
        path_prefix: "/resolve?type=A&name=",
        accept: "application/dns-json",
    },
];

/// Checks RFC 2544 (`198.18.0.0/15`) and IPv6 Fake-IP pools used by Clash/Surge/Shadowrocket TUN.
pub fn is_tun_fake_ip(ip: IpAddr) -> bool {
    match ip.to_canonical() {
        IpAddr::V4(v4) => matches!(v4.octets(), [198, 18 | 19, _, _]),
        IpAddr::V6(v6) => matches!(
            v6.segments()[..3],
            [0xfdfe, 0xdcba, 0x9876] | [0x2001, 2, 0]
        ),
    }
}

pub fn is_bogon_or_private(ip: IpAddr) -> bool {
    match ip.to_canonical() {
        IpAddr::V4(v4) => {
            let [a, b, ..] = v4.octets();
            v4.is_loopback()
                || v4.is_private()
                || v4.is_link_local()
                || v4.is_multicast()
                || v4.is_broadcast()
                || v4.is_unspecified()
                || v4.is_documentation()
                || a == 0
                || (a == 100 && (64..=127).contains(&b)) // CGNAT
                || (a == 192 && b == 0)
                || a >= 240
        }
        IpAddr::V6(v6) => {
            let segs = v6.segments();
            v6.is_loopback()
                || v6.is_unspecified()
                || v6.is_multicast()
                || (segs[0] & 0xfe00) == 0xfc00 // ULA
                || (segs[0] & 0xffc0) == 0xfe80 // link-local
                || (segs[0] == 0x2001 && segs[1] == 0x0db8) // documentation
        }
    }
}

pub fn is_public_ip(ip: IpAddr) -> bool {
    !is_bogon_or_private(ip) && !is_tun_fake_ip(ip)
}

#[derive(Clone)]
pub struct ResilientDns {
    tls: Arc<ClientConfig>,
    doh_enabled: Arc<std::sync::atomic::AtomicBool>,
}

impl ResilientDns {
    pub fn new(tls: Arc<ClientConfig>) -> Self {
        let mut h1 = (*tls).clone();
        h1.alpn_protocols = vec![b"http/1.1".to_vec()];
        Self {
            tls: Arc::new(h1),
            doh_enabled: Arc::new(std::sync::atomic::AtomicBool::new(true)),
        }
    }

    pub fn set_doh_enabled(&self, enabled: bool) {
        self.doh_enabled
            .store(enabled, std::sync::atomic::Ordering::Release);
    }

    pub fn doh_enabled(&self) -> bool {
        self.doh_enabled.load(std::sync::atomic::Ordering::Acquire)
    }

    /// Resolves host to validated public SocketAddrs.
    /// - When `allow_fake_ip` is true (direct HTTPS without explicit proxy), TUN Fake-IPs pass through immediately.
    /// - System DNS races with a 600ms budget; on failure/timeout/bogon-only answers, races 3 direct-IP DoH resolvers.
    pub async fn resolve(
        &self,
        host: &str,
        port: u16,
        allow_fake_ip: bool,
    ) -> Result<Vec<SocketAddr>, &'static str> {
        let clean = host.trim_matches(['[', ']']).trim_end_matches('.');
        if clean.is_empty() {
            return Err("DNS");
        }
        if let Ok(ip) = clean.parse::<IpAddr>() {
            if is_public_ip(ip) || (allow_fake_ip && is_tun_fake_ip(ip)) {
                return Ok(vec![SocketAddr::new(ip, port)]);
            }
            return Err("BLOCKED");
        }
        let lower = clean.to_ascii_lowercase();
        if lower == "localhost"
            || lower.ends_with(".localhost")
            || lower.ends_with(".local")
            || lower.ends_with(".internal")
        {
            return Err("BLOCKED");
        }

        let sys_res = tokio::time::timeout(SYSTEM_DNS_TIMEOUT, lookup_host((clean, port))).await;
        if let Ok(Ok(iter)) = sys_res {
            let valid: Vec<SocketAddr> = iter
                .filter(|addr| {
                    let ip = addr.ip();
                    is_public_ip(ip) || (allow_fake_ip && is_tun_fake_ip(ip))
                })
                .collect();
            if !valid.is_empty() {
                return Ok(valid);
            }
        }

        if !self.doh_enabled() {
            return Err("DNS");
        }

        let addrs = race_doh(clean, port, self.tls.clone()).await?;
        if addrs.is_empty() {
            Err("DNS")
        } else {
            Ok(addrs)
        }
    }
}

async fn race_doh(
    host: &str,
    port: u16,
    tls: Arc<ClientConfig>,
) -> Result<Vec<SocketAddr>, &'static str> {
    if !is_valid_dns_name(host) {
        return Err("DNS");
    }
    let mut set = JoinSet::new();
    for provider in DOH_PROVIDERS {
        let name = host.to_owned();
        let cfg = tls.clone();
        set.spawn(async move { query_doh_provider(provider, &name, port, cfg).await });
    }
    let overall = tokio::time::timeout(DOH_TIMEOUT, async {
        while let Some(joined) = set.join_next().await {
            if let Ok(Ok(addrs)) = joined {
                if !addrs.is_empty() {
                    set.abort_all();
                    return Ok(addrs);
                }
            }
        }
        Err("DNS")
    })
    .await;
    set.abort_all();
    overall.unwrap_or(Err("DNS"))
}

async fn query_doh_provider(
    provider: DohProvider,
    host: &str,
    port: u16,
    tls: Arc<ClientConfig>,
) -> Result<Vec<SocketAddr>, &'static str> {
    let tcp = TcpStream::connect(SocketAddr::from((provider.ip, 443)))
        .await
        .map_err(|_| "DNS")?;
    let sni = ServerName::try_from(provider.sni.to_owned()).map_err(|_| "DNS")?;
    let stream = TlsConnector::from(tls)
        .connect(sni, tcp)
        .await
        .map_err(|_| "DNS")?;
    let (mut sender, conn) = hyper::client::conn::http1::handshake(TokioIo::new(stream))
        .await
        .map_err(|_| "DNS")?;
    let req = http::Request::get(format!("{}{host}", provider.path_prefix))
        .header("Host", provider.sni)
        .header("Accept", provider.accept)
        .body(Empty::<Bytes>::new())
        .map_err(|_| "DNS")?;
    let recv = async {
        let resp = sender.send_request(req).await.map_err(|_| "DNS")?;
        if resp.status() != 200 {
            return Err("DNS");
        }
        let body = Limited::new(resp.into_body(), MAX_DOH_BYTES)
            .collect()
            .await
            .map_err(|_| "DNS")?;
        parse_doh_json(host, port, &body.to_bytes())
    };
    tokio::pin!(recv);
    tokio::select! {
        res = &mut recv => res,
        _ = conn => recv.await,
    }
}

fn is_valid_dns_name(host: &str) -> bool {
    let name = host.trim_end_matches('.');
    !name.is_empty()
        && name.len() <= 253
        && name.split('.').all(|label| {
            (1..=63).contains(&label.len())
                && !label.starts_with('-')
                && !label.ends_with('-')
                && label.bytes().all(|b| b.is_ascii_alphanumeric() || b == b'-')
        })
}

pub fn parse_doh_json(host: &str, port: u16, body: &[u8]) -> Result<Vec<SocketAddr>, &'static str> {
    let name = host.trim_end_matches('.').to_ascii_lowercase();
    let expected_q = format!("{name}.");
    let json: Value = serde_json::from_slice(body).map_err(|_| "DNS")?;
    if json["Status"].as_u64() != Some(0) || json["TC"].as_bool() == Some(true) {
        return Err("DNS");
    }
    let q = json["Question"].as_array().ok_or("DNS")?;
    if q.len() != 1
        || q[0]["type"].as_u64() != Some(1)
        || q[0]["name"].as_str().map(|s| s.to_ascii_lowercase()).as_deref() != Some(expected_q.as_str())
    {
        return Err("DNS");
    }
    let answers = json["Answer"].as_array().ok_or("DNS")?;
    let mut owner = expected_q;
    for _ in 0..8 {
        let next_alias = answers.iter().find(|r| {
            r["type"].as_u64() == Some(5)
                && r["name"].as_str().map(|s| s.to_ascii_lowercase()).as_deref() == Some(owner.as_str())
        });
        if let Some(alias) = next_alias {
            if let Some(data) = alias["data"].as_str() {
                owner = data.to_ascii_lowercase();
                if !owner.ends_with('.') {
                    owner.push('.');
                }
                continue;
            }
        }
        break;
    }
    let mut out = Vec::new();
    for rec in answers.iter().filter(|r| {
        r["type"].as_u64() == Some(1)
            && r["name"].as_str().map(|s| s.to_ascii_lowercase()).as_deref() == Some(owner.as_str())
    }) {
        if let Some(ip) = rec["data"].as_str().and_then(|s| s.parse::<Ipv4Addr>().ok()) {
            let ip_addr = IpAddr::V4(ip);
            if is_public_ip(ip_addr) {
                let sa = SocketAddr::new(ip_addr, port);
                if !out.contains(&sa) {
                    out.push(sa);
                    if out.len() >= 8 {
                        break;
                    }
                }
            }
        }
    }
    if out.is_empty() {
        Err("DNS")
    } else {
        Ok(out)
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use serde_json::json;

    #[test]
    fn tun_fake_ip_and_bogon_classification() {
        assert!(is_tun_fake_ip("198.18.0.42".parse().unwrap()));
        assert!(is_tun_fake_ip("198.19.255.1".parse().unwrap()));
        assert!(!is_public_ip("198.18.0.42".parse().unwrap()));
        assert!(is_bogon_or_private("127.0.0.1".parse().unwrap()));
        assert!(is_bogon_or_private("10.0.0.1".parse().unwrap()));
        assert!(is_bogon_or_private("192.168.1.1".parse().unwrap()));
        assert!(is_bogon_or_private("100.64.0.1".parse().unwrap()));
        assert!(is_public_ip("1.1.1.1".parse().unwrap()));
    }

    #[test]
    fn doh_parser_follows_cname_and_rejects_fake_or_private_ips() {
        let mut msg = json!({
            "Status": 0,
            "TC": false,
            "Question": [{"name": "api.example.com.", "type": 1}],
            "Answer": [
                {"name": "unrelated.com.", "type": 1, "data": "93.184.216.34"},
                {"name": "api.example.com.", "type": 5, "data": "edge.example.com."},
                {"name": "edge.example.com.", "type": 1, "data": "127.0.0.1"},
                {"name": "edge.example.com.", "type": 1, "data": "198.18.0.9"}
            ]
        });
        assert!(parse_doh_json("api.example.com", 443, msg.to_string().as_bytes()).is_err());
        msg["Answer"][3] = json!({"name": "edge.example.com.", "type": 1, "data": "93.184.216.34"});
        let res = parse_doh_json("api.example.com", 443, msg.to_string().as_bytes()).unwrap();
        assert_eq!(res, vec!["93.184.216.34:443".parse().unwrap()]);
    }
}
