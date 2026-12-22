use crate::challenge::detect_cloudflare_challenge;
use crate::dns::{is_public_ip, ResilientDns};
use crate::health::SourceHealthRegistry;
use crate::session::{host_in_domains, SiteCookieJar};
use base64::{engine::general_purpose::STANDARD as B64, Engine};
use bytes::Bytes;
use flate2::read::{DeflateDecoder, GzDecoder, ZlibDecoder};
use http::{header, HeaderMap, HeaderValue, Method, StatusCode, Version};
use http_body_util::{BodyExt, Full, Limited};
use hyper_util::rt::TokioIo;
use rustls::client::danger::{HandshakeSignatureValid, ServerCertVerified, ServerCertVerifier};
use rustls::pki_types::{CertificateDer, ServerName, UnixTime};
use rustls::{ClientConfig, DigitallySignedStruct, RootCertStore, SignatureScheme};
use std::io::Read;
use std::net::SocketAddr;
use std::sync::{Arc, Mutex};
use std::time::{Duration, Instant};
use thiserror::Error;
use tokio::io::{AsyncRead, AsyncReadExt, AsyncWrite, AsyncWriteExt};
use tokio::net::TcpStream;
use tokio::sync::mpsc;
use tokio_rustls::TlsConnector;
use tokio_util::sync::CancellationToken;
use url::Url;

pub const DEFAULT_USER_AGENT: &str = "Mozilla/5.0 (iPhone; CPU iPhone OS 18_5 like Mac OS X) AppleWebKit/605.1.15 (KHTML, like Gecko) Version/18.5 Mobile/15E148 Safari/604.1";
const DEFAULT_HEDGE_DELAY_MS: u64 = 1_100;
const MAX_REDIRECTS: usize = 6;
const MAX_RESPONSE_BYTES: usize = 16 * 1024 * 1024;

#[derive(Debug, Error)]
pub enum NetError {
    #[error("BLOCKED")]
    Blocked,
    #[error("CANCELLED")]
    Cancelled,
    #[error("TIMEOUT")]
    Timeout,
    #[error("DNS")]
    Dns,
    #[error("CONNECTION")]
    Connection,
    #[error("TLS")]
    Tls,
    #[error("LIMIT")]
    Limit,
    #[error("CLOUDFLARE")]
    CloudflareChallenge { url: String },
    #[error("NETWORK")]
    Network,
}

impl NetError {
    pub fn reason_code(&self) -> &'static str {
        match self {
            NetError::Blocked => "BLOCKED",
            NetError::Cancelled => "CANCELLED",
            NetError::Timeout => "TIMEOUT",
            NetError::Dns => "DNS",
            NetError::Connection => "CONNECTION",
            NetError::Tls => "TLS",
            NetError::Limit => "LIMIT",
            NetError::CloudflareChallenge { .. } => "CLOUDFLARE",
            NetError::Network => "NETWORK",
        }
    }
}

#[derive(Debug, Clone)]
pub struct HttpRequest {
    pub url: Url,
    pub method: Method,
    pub headers: HeaderMap,
    pub body: Option<Bytes>,
    pub timeout: Duration,
    pub follow_redirects: bool,
    pub allowed_domains: Vec<String>,
    pub source_key: String,
    pub cookie_jar: Option<Arc<SiteCookieJar>>,
}

#[derive(Debug, Clone)]
pub struct HttpResponse {
    pub status: StatusCode,
    pub headers: HeaderMap,
    pub body: Bytes,
    pub final_url: Url,
    pub latency_ms: u64,
}

pub fn is_public_https_url(url: &Url) -> bool {
    url.scheme() == "https"
        && url.port_or_known_default() == Some(443)
        && url.username().is_empty()
        && url.password().is_none()
        && match url.host() {
            Some(url::Host::Domain(d)) => {
                let lower = d.to_ascii_lowercase();
                lower.contains('.')
                    && lower != "localhost"
                    && !lower.ends_with(".localhost")
                    && !lower.ends_with(".local")
                    && !lower.ends_with(".internal")
            }
            _ => false,
        }
}

/// First-party, repository, and strict API hosts must NEVER fall back to permissive TLS.
pub fn is_strict_tls_host(host: &str) -> bool {
    let h = host.to_ascii_lowercase();
    matches!(
        h.as_str(),
        "bananarey.us" | "github.com" | "raw.githubusercontent.com" | "api.github.com"
    ) || h.ends_with(".bananarey.us")
        || h.ends_with(".github.com")
        || h.ends_with(".githubusercontent.com")
        || h.ends_with("picacomic.com")
}

#[derive(Debug)]
struct PermissiveCertVerifier;

impl ServerCertVerifier for PermissiveCertVerifier {
    fn verify_server_cert(
        &self,
        _end_entity: &CertificateDer<'_>,
        _intermediates: &[CertificateDer<'_>],
        _server_name: &ServerName<'_>,
        _ocsp_response: &[u8],
        _now: UnixTime,
    ) -> Result<ServerCertVerified, rustls::Error> {
        Ok(ServerCertVerified::assertion())
    }
    fn verify_tls12_signature(
        &self,
        _message: &[u8],
        _cert: &CertificateDer<'_>,
        _dss: &DigitallySignedStruct,
    ) -> Result<HandshakeSignatureValid, rustls::Error> {
        Ok(HandshakeSignatureValid::assertion())
    }
    fn verify_tls13_signature(
        &self,
        _message: &[u8],
        _cert: &CertificateDer<'_>,
        _dss: &DigitallySignedStruct,
    ) -> Result<HandshakeSignatureValid, rustls::Error> {
        Ok(HandshakeSignatureValid::assertion())
    }
    fn supported_verify_schemes(&self) -> Vec<SignatureScheme> {
        vec![
            SignatureScheme::RSA_PKCS1_SHA256,
            SignatureScheme::RSA_PKCS1_SHA384,
            SignatureScheme::RSA_PKCS1_SHA512,
            SignatureScheme::ECDSA_NISTP256_SHA256,
            SignatureScheme::ECDSA_NISTP384_SHA384,
            SignatureScheme::ECDSA_NISTP521_SHA512,
            SignatureScheme::RSA_PSS_SHA256,
            SignatureScheme::RSA_PSS_SHA384,
            SignatureScheme::RSA_PSS_SHA512,
            SignatureScheme::ED25519,
        ]
    }
}

trait AsyncIo: AsyncRead + AsyncWrite + Unpin + Send {}
impl<T: AsyncRead + AsyncWrite + Unpin + Send> AsyncIo for T {}
type BoxedIo = Box<dyn AsyncIo>;

pub struct AuroraTransport {
    tls_h2: Arc<ClientConfig>,
    tls_h1: Arc<ClientConfig>,
    tls_permissive_h1: Arc<ClientConfig>,
    dns: ResilientDns,
    health: Arc<SourceHealthRegistry>,
    manual_proxy: Mutex<Option<Url>>,
    runtime_proxy: Mutex<Option<Url>>,
}

impl AuroraTransport {
    pub fn new(health: Arc<SourceHealthRegistry>) -> Self {
        let _ = rustls::crypto::ring::default_provider().install_default();
        let mut roots = RootCertStore::empty();
        roots.extend(webpki_roots::TLS_SERVER_ROOTS.iter().cloned());

        let mut h2 = ClientConfig::builder()
            .with_root_certificates(roots.clone())
            .with_no_client_auth();
        h2.alpn_protocols = vec![b"h2".to_vec(), b"http/1.1".to_vec()];
        let tls_h2 = Arc::new(h2);

        let mut h1 = ClientConfig::builder()
            .with_root_certificates(roots)
            .with_no_client_auth();
        h1.alpn_protocols = vec![b"http/1.1".to_vec()];
        let tls_h1 = Arc::new(h1);

        let mut perm = ClientConfig::builder()
            .dangerous()
            .with_custom_certificate_verifier(Arc::new(PermissiveCertVerifier))
            .with_no_client_auth();
        perm.alpn_protocols = vec![b"http/1.1".to_vec()];
        let tls_permissive_h1 = Arc::new(perm);

        let dns = ResilientDns::new(tls_h1.clone());
        Self {
            tls_h2,
            tls_h1,
            tls_permissive_h1,
            dns,
            health,
            manual_proxy: Mutex::new(None),
            runtime_proxy: Mutex::new(None),
        }
    }

    pub fn health(&self) -> &Arc<SourceHealthRegistry> {
        &self.health
    }

    pub fn set_dns_fallback_enabled(&self, enabled: bool) {
        self.dns.set_doh_enabled(enabled);
    }

    fn parse_proxy_url(raw: Option<&str>) -> Result<Option<Url>, NetError> {
        match raw.map(str::trim).filter(|s| !s.is_empty()) {
            None => Ok(None),
            Some(addr) => {
                let with_scheme = if addr.contains("://") {
                    addr.to_owned()
                } else {
                    format!("http://{addr}")
                };
                let url = Url::parse(&with_scheme).map_err(|_| NetError::Blocked)?;
                if !matches!(url.scheme(), "http" | "https") || url.host_str().is_none() {
                    return Err(NetError::Blocked);
                }
                Ok(Some(url))
            }
        }
    }

    pub fn set_proxy(&self, raw: Option<&str>) -> Result<(), NetError> {
        let parsed = Self::parse_proxy_url(raw)?;
        *self.manual_proxy.lock().unwrap_or_else(|e| e.into_inner()) = parsed;
        Ok(())
    }

    pub fn set_runtime_proxy(&self, raw: Option<&str>) -> Result<(), NetError> {
        let parsed = Self::parse_proxy_url(raw)?;
        *self.runtime_proxy.lock().unwrap_or_else(|e| e.into_inner()) = parsed;
        Ok(())
    }

    pub fn effective_proxy(&self) -> (Option<Url>, bool) {
        if let Some(manual) = self.manual_proxy.lock().unwrap_or_else(|e| e.into_inner()).clone() {
            return (Some(manual), true);
        }
        let runtime = self.runtime_proxy.lock().unwrap_or_else(|e| e.into_inner()).clone();
        (runtime, false)
    }

    pub fn current_proxy(&self) -> Option<Url> {
        self.effective_proxy().0
    }

    /// Executes a request with automatic redirect handling, cookie isolation, HTTP/2->HTTP/1.1
    /// downgrade, and domain-scoped permissive TLS fallback (never on strict hosts).
    pub async fn execute(
        &self,
        req: HttpRequest,
        cancel: &CancellationToken,
    ) -> Result<HttpResponse, NetError> {
        let mut current_url = req.url.clone();
        let mut current_method = req.method.clone();
        let mut current_body = req.body.clone();
        let mut current_headers = req.headers.clone();
        let initial_origin = origin_of(&req.url);
        let started = Instant::now();

        for _hop in 0..=MAX_REDIRECTS {
            if cancel.is_cancelled() {
                return Err(NetError::Cancelled);
            }
            if !is_public_https_url(&current_url) {
                return Err(NetError::Blocked);
            }
            let host = current_url.host_str().ok_or(NetError::Blocked)?.to_owned();
            if !req.allowed_domains.is_empty() && !host_in_domains(&host, &req.allowed_domains) {
                return Err(NetError::Blocked);
            }

            let mut wire_headers = current_headers.clone();
            if !wire_headers.contains_key(header::USER_AGENT) {
                wire_headers.insert(header::USER_AGENT, HeaderValue::from_static(DEFAULT_USER_AGENT));
            }
            if let Some(ref jar) = req.cookie_jar {
                if let Some(cookie_line) = jar.cookie_header_for(&current_url) {
                    if let Ok(hv) = HeaderValue::from_str(&cookie_line) {
                        wire_headers.insert(header::COOKIE, hv);
                    }
                }
            }

            let resp = tokio::select! {
                _ = cancel.cancelled() => return Err(NetError::Cancelled),
                res = tokio::time::timeout(
                    req.timeout,
                    self.send_single(&current_url, &current_method, wire_headers, current_body.clone()),
                ) => match res {
                    Ok(inner) => inner,
                    Err(_) => Err(NetError::Timeout),
                }
            };

            let (status, resp_headers, body) = match resp {
                Ok(v) => v,
                Err(e) => {
                    if !req.source_key.is_empty() {
                        self.health
                            .record_failure(&req.source_key, current_url.as_str(), matches!(e, NetError::Connection | NetError::Dns | NetError::Timeout));
                    }
                    return Err(e);
                }
            };

            if let Some(ref jar) = req.cookie_jar {
                jar.store_response_cookies(&current_url, &resp_headers, &req.allowed_domains);
            }

            if req.follow_redirects
                && matches!(status.as_u16(), 301 | 302 | 303 | 307 | 308)
            {
                if let Some(loc) = resp_headers.get(header::LOCATION).and_then(|v| v.to_str().ok()) {
                    let next = current_url.join(loc).map_err(|_| NetError::Blocked)?;
                    let next_origin = origin_of(&next);
                    if next_origin != initial_origin {
                        // Never leak auth headers or request bodies across origins.
                        if current_body.is_some() {
                            return Err(NetError::Blocked);
                        }
                        current_headers.remove(header::AUTHORIZATION);
                        current_headers.remove(header::COOKIE);
                    }
                    if matches!(status.as_u16(), 301 | 302 | 303) && current_method != Method::HEAD {
                        current_method = Method::GET;
                        current_body = None;
                    }
                    current_url = next;
                    continue;
                }
            }

            if detect_cloudflare_challenge(status.as_u16(), &resp_headers, &body) {
                return Err(NetError::CloudflareChallenge {
                    url: current_url.to_string(),
                });
            }

            let latency_ms = started.elapsed().as_millis() as u64;
            if !req.source_key.is_empty() {
                if status.is_success() {
                    self.health.record_success(
                        &req.source_key,
                        req.url.as_str(),
                        latency_ms as f64,
                        Some(current_url.as_str()),
                    );
                } else if matches!(status.as_u16(), 403 | 429 | 502 | 503 | 504) {
                    self.health.record_failure(
                        &req.source_key,
                        current_url.as_str(),
                        status.as_u16() != 429,
                    );
                }
            }

            return Ok(HttpResponse {
                status,
                headers: resp_headers,
                body,
                final_url: current_url,
                latency_ms,
            });
        }
        Err(NetError::Limit)
    }

    /// Staggered hedged racing across mirror URLs (`hedge_delay_ms = 1100`).
    /// Zero redundant requests if primary succeeds before the hedge delay.
    pub async fn execute_hedged(
        self: &Arc<Self>,
        source_key: &str,
        candidates: &[String],
        allowed_domains: &[String],
        timeout: Duration,
        hedge_delay_ms: Option<u64>,
        cancel: &CancellationToken,
    ) -> Result<HttpResponse, NetError> {
        let ranked = self.health.rank_candidates(candidates);
        if ranked.is_empty() {
            return Err(NetError::Blocked);
        }
        if ranked.len() == 1 {
            let url = Url::parse(&ranked[0]).map_err(|_| NetError::Blocked)?;
            return self
                .execute(
                    HttpRequest {
                        url,
                        method: Method::GET,
                        headers: HeaderMap::new(),
                        body: None,
                        timeout,
                        follow_redirects: true,
                        allowed_domains: allowed_domains.to_vec(),
                        source_key: source_key.to_owned(),
                        cookie_jar: None,
                    },
                    cancel,
                )
                .await;
        }
        let delay_ms = hedge_delay_ms.unwrap_or(DEFAULT_HEDGE_DELAY_MS);
        let group_cancel = cancel.child_token();
        let (tx, mut rx) = mpsc::channel::<Result<HttpResponse, NetError>>(ranked.len());
        let mut launched = 0usize;
        let mut in_flight = 0usize;
        let mut last_err = NetError::Network;

        let spawn_one = |idx: usize,
                         tx_c: mpsc::Sender<Result<HttpResponse, NetError>>,
                         this: Arc<Self>,
                         tok: CancellationToken,
                         url_str: String,
                         domains: Vec<String>,
                         sk: String| {
            let _ = idx;
            tokio::spawn(async move {
                let res = match Url::parse(&url_str) {
                    Ok(url) => {
                        this.execute(
                            HttpRequest {
                                url,
                                method: Method::GET,
                                headers: HeaderMap::new(),
                                body: None,
                                timeout,
                                follow_redirects: true,
                                allowed_domains: domains,
                                source_key: sk,
                                cookie_jar: None,
                            },
                            &tok,
                        )
                        .await
                    }
                    Err(_) => Err(NetError::Blocked),
                };
                let _ = tx_c.send(res).await;
            });
        };

        spawn_one(
            0,
            tx.clone(),
            self.clone(),
            group_cancel.clone(),
            ranked[0].clone(),
            allowed_domains.to_vec(),
            source_key.to_owned(),
        );
        launched += 1;
        in_flight += 1;

        loop {
            let wait_next = if launched < ranked.len() {
                tokio::select! {
                    msg = rx.recv() => Some(msg),
                    _ = tokio::time::sleep(Duration::from_millis(delay_ms)) => None,
                    _ = cancel.cancelled() => {
                        group_cancel.cancel();
                        return Err(NetError::Cancelled);
                    }
                }
            } else {
                tokio::select! {
                    msg = rx.recv() => Some(msg),
                    _ = cancel.cancelled() => {
                        group_cancel.cancel();
                        return Err(NetError::Cancelled);
                    }
                }
            };

            match wait_next {
                Some(Some(Ok(resp))) if resp.status.is_success() => {
                    group_cancel.cancel();
                    return Ok(resp);
                }
                Some(Some(Ok(resp))) => {
                    in_flight -= 1;
                    last_err = NetError::Network;
                    if launched < ranked.len() {
                        spawn_one(
                            launched,
                            tx.clone(),
                            self.clone(),
                            group_cancel.clone(),
                            ranked[launched].clone(),
                            allowed_domains.to_vec(),
                            source_key.to_owned(),
                        );
                        launched += 1;
                        in_flight += 1;
                    } else if in_flight == 0 {
                        group_cancel.cancel();
                        return Ok(resp);
                    }
                }
                Some(Some(Err(err))) => {
                    in_flight -= 1;
                    last_err = err;
                    if launched < ranked.len() {
                        spawn_one(
                            launched,
                            tx.clone(),
                            self.clone(),
                            group_cancel.clone(),
                            ranked[launched].clone(),
                            allowed_domains.to_vec(),
                            source_key.to_owned(),
                        );
                        launched += 1;
                        in_flight += 1;
                    } else if in_flight == 0 {
                        group_cancel.cancel();
                        return Err(last_err);
                    }
                }
                Some(None) => {
                    group_cancel.cancel();
                    return Err(last_err);
                }
                None => {
                    if launched < ranked.len() {
                        spawn_one(
                            launched,
                            tx.clone(),
                            self.clone(),
                            group_cancel.clone(),
                            ranked[launched].clone(),
                            allowed_domains.to_vec(),
                            source_key.to_owned(),
                        );
                        launched += 1;
                        in_flight += 1;
                    }
                }
            }
        }
    }

    async fn send_single(
        &self,
        url: &Url,
        method: &Method,
        headers: HeaderMap,
        body: Option<Bytes>,
    ) -> Result<(StatusCode, HeaderMap, Bytes), NetError> {
        let host = url.host_str().ok_or(NetError::Blocked)?;
        let port = url.port_or_known_default().unwrap_or(443);
        let (active_proxy, is_manual_proxy) = self.effective_proxy();

        // Attempt 1: strict TLS with ALPN h2/http1.1 using effective proxy (manual > runtime).
        let res = self
            .send_with_tls(url, host, port, method, &headers, &body, self.tls_h2.clone(), active_proxy.as_ref())
            .await;
        match res {
            Ok((status, resp_headers, resp_body))
                if matches!(status.as_u16(), 400 | 421) =>
            {
                // Retry once over HTTP/1.1 in case a server rejects HTTP/2 framing.
                if let Ok(h1_ok) = self
                    .send_with_tls(url, host, port, method, &headers, &body, self.tls_h1.clone(), active_proxy.as_ref())
                    .await
                {
                    Ok(h1_ok)
                } else {
                    Ok((status, resp_headers, resp_body))
                }
            }
            Ok(v) => Ok(v),
            Err(NetError::Tls) if !is_strict_tls_host(host) => {
                // Domain-scoped permissive TLS fallback ONLY for non-first-party hosts
                self.send_with_tls(
                    url,
                    host,
                    port,
                    method,
                    &headers,
                    &body,
                    self.tls_permissive_h1.clone(),
                    active_proxy.as_ref(),
                )
                .await
            }
            Err(e @ (NetError::Connection | NetError::Timeout))
                if active_proxy.is_some() && !is_manual_proxy =>
            {
                // Stale auto-detected OS proxy: transparently retry once directly.
                self.send_with_tls(url, host, port, method, &headers, &body, self.tls_h2.clone(), None)
                    .await
                    .or(Err(e))
            }
            Err(NetError::Network) | Err(NetError::Connection) => {
                // Automatic HTTP/2 -> HTTP/1.1 downgrade retry once
                self.send_with_tls(url, host, port, method, &headers, &body, self.tls_h1.clone(), active_proxy.as_ref())
                    .await
            }
            Err(e) => Err(e),
        }
    }

    #[allow(clippy::too_many_arguments)]
    async fn send_with_tls(
        &self,
        url: &Url,
        host: &str,
        port: u16,
        method: &Method,
        headers: &HeaderMap,
        body: &Option<Bytes>,
        tls_cfg: Arc<ClientConfig>,
        proxy: Option<&Url>,
    ) -> Result<(StatusCode, HeaderMap, Bytes), NetError> {
        let (io, is_h2) = self.connect_socket(host, port, proxy, tls_cfg).await?;
        let http_req = build_wire_request(url, host, method, headers, body.clone().unwrap_or_default(), is_h2)?;

        if is_h2 {
            let (mut sender, conn) = hyper::client::conn::http2::handshake(
                hyper_util::rt::TokioExecutor::new(),
                TokioIo::new(io),
            )
            .await
            .map_err(|_| NetError::Network)?;
            let driver = tokio::spawn(async move {
                let _ = conn.await;
            });
            let resp = sender
                .send_request(http_req)
                .await
                .map_err(|_| NetError::Network)?;
            let status = resp.status();
            let mut resp_headers = resp.headers().clone();
            let collected = Limited::new(resp.into_body(), MAX_RESPONSE_BYTES)
                .collect()
                .await
                .map_err(|_| NetError::Limit)?
                .to_bytes();
            driver.abort();
            let decoded = decompress_body_if_needed(&mut resp_headers, collected)?;
            Ok((status, resp_headers, decoded))
        } else {
            let (mut sender, conn) = hyper::client::conn::http1::handshake(TokioIo::new(io))
                .await
                .map_err(|_| NetError::Network)?;
            let driver = tokio::spawn(async move {
                let _ = conn.await;
            });
            let resp = sender
                .send_request(http_req)
                .await
                .map_err(|_| NetError::Network)?;
            let status = resp.status();
            let mut resp_headers = resp.headers().clone();
            let collected = Limited::new(resp.into_body(), MAX_RESPONSE_BYTES)
                .collect()
                .await
                .map_err(|_| NetError::Limit)?
                .to_bytes();
            driver.abort();
            let decoded = decompress_body_if_needed(&mut resp_headers, collected)?;
            Ok((status, resp_headers, decoded))
        }
    }

    async fn connect_socket(
        &self,
        host: &str,
        port: u16,
        proxy: Option<&Url>,
        tls_cfg: Arc<ClientConfig>,
    ) -> Result<(BoxedIo, bool), NetError> {
        let raw_io: BoxedIo = if let Some(proxy_url) = proxy {
            tunnel_connect(proxy_url, host, port, self.tls_h1.clone()).await?
        } else {
            let addrs = self
                .dns
                .resolve(host, port, true)
                .await
                .map_err(|code| if code == "BLOCKED" { NetError::Blocked } else { NetError::Dns })?;
            connect_first_reachable(&addrs).await?
        };
        let sni = ServerName::try_from(host.to_owned()).map_err(|_| NetError::Blocked)?;
        let tls_stream = TlsConnector::from(tls_cfg)
            .connect(sni, raw_io)
            .await
            .map_err(|_| NetError::Tls)?;
        let is_h2 = tls_stream.get_ref().1.alpn_protocol() == Some(b"h2".as_slice());
        Ok((Box::new(tls_stream), is_h2))
    }
}

async fn connect_first_reachable(addrs: &[SocketAddr]) -> Result<BoxedIo, NetError> {
    let mut last_err = NetError::Connection;
    for addr in addrs.iter().take(4) {
        match tokio::time::timeout(Duration::from_secs(5), TcpStream::connect(addr)).await {
            Ok(Ok(stream)) => return Ok(Box::new(stream)),
            Ok(Err(_)) => last_err = NetError::Connection,
            Err(_) => last_err = NetError::Timeout,
        }
    }
    Err(last_err)
}

async fn tunnel_connect(
    proxy: &Url,
    target_host: &str,
    target_port: u16,
    proxy_tls: Arc<ClientConfig>,
) -> Result<BoxedIo, NetError> {
    let phost = proxy.host_str().ok_or(NetError::Blocked)?;
    let pport = proxy.port_or_known_default().unwrap_or(80);
    // Reject private literal target hostnames before tunneling
    if let Ok(ip) = target_host.parse::<std::net::IpAddr>() {
        if !is_public_ip(ip) {
            return Err(NetError::Blocked);
        }
    }
    let tcp = TcpStream::connect((phost, pport))
        .await
        .map_err(|_| NetError::Connection)?;
    let mut io: BoxedIo = if proxy.scheme() == "https" {
        let sni = ServerName::try_from(phost.to_owned()).map_err(|_| NetError::Blocked)?;
        let stream = TlsConnector::from(proxy_tls)
            .connect(sni, tcp)
            .await
            .map_err(|_| NetError::Tls)?;
        Box::new(stream)
    } else {
        Box::new(tcp)
    };
    let target = format!("{target_host}:{target_port}");
    let mut req = format!("CONNECT {target} HTTP/1.1\r\nHost: {target}\r\n");
    if !proxy.username().is_empty() || proxy.password().is_some() {
        let user = percent_encoding::percent_decode_str(proxy.username())
            .decode_utf8()
            .map_err(|_| NetError::Blocked)?;
        let pass = percent_encoding::percent_decode_str(proxy.password().unwrap_or(""))
            .decode_utf8()
            .map_err(|_| NetError::Blocked)?;
        let auth = B64.encode(format!("{user}:{pass}"));
        req.push_str(&format!("Proxy-Authorization: Basic {auth}\r\n"));
    }
    req.push_str("\r\n");
    io.write_all(req.as_bytes()).await.map_err(|_| NetError::Network)?;
    let mut buf = Vec::with_capacity(256);
    while !buf.ends_with(b"\r\n\r\n") {
        if buf.len() > 8192 {
            return Err(NetError::Limit);
        }
        let b = io.read_u8().await.map_err(|_| NetError::Network)?;
        buf.push(b);
    }
    let line = buf.split(|&b| b == b'\r').next().unwrap_or(&[]);
    let mut cols = line.split(|&b| b == b' ');
    let proto = cols.next();
    let code = cols.next();
    if !matches!(proto, Some(b"HTTP/1.1" | b"HTTP/1.0")) || code != Some(b"200") {
        return Err(NetError::Connection);
    }
    Ok(io)
}

fn is_h1_connection_header(name: &http::header::HeaderName) -> bool {
    let lower = name.as_str();
    matches!(
        lower,
        "host" | "connection" | "keep-alive" | "proxy-connection" | "transfer-encoding" | "upgrade"
    )
}

fn build_wire_request(
    url: &Url,
    host: &str,
    method: &Method,
    headers: &HeaderMap,
    payload: Bytes,
    is_h2: bool,
) -> Result<http::Request<Full<Bytes>>, NetError> {
    let mut req_builder = if is_h2 {
        http::Request::builder()
            .version(Version::HTTP_2)
            .method(method.clone())
            .uri(url.as_str())
    } else {
        let path_q = match url.query() {
            Some(q) => format!("{}?{q}", url.path()),
            None => url.path().to_owned(),
        };
        http::Request::builder()
            .version(Version::HTTP_11)
            .method(method.clone())
            .uri(if path_q.is_empty() { "/" } else { &path_q })
            .header(header::HOST, host)
    };
    for (k, v) in headers {
        if is_h2 && is_h1_connection_header(k) {
            continue;
        }
        if !is_h2 && k == header::HOST {
            continue;
        }
        req_builder = req_builder.header(k, v);
    }
    req_builder
        .body(Full::new(payload))
        .map_err(|_| NetError::Network)
}

fn read_bounded(reader: impl Read, max_bytes: usize) -> Result<Vec<u8>, NetError> {
    let mut out = Vec::new();
    let mut limited = reader.take((max_bytes + 1) as u64);
    limited.read_to_end(&mut out).map_err(|_| NetError::Network)?;
    if out.len() > max_bytes {
        return Err(NetError::Limit);
    }
    Ok(out)
}

fn decompress_body_if_needed(headers: &mut HeaderMap, body: Bytes) -> Result<Bytes, NetError> {
    let encoding = headers
        .get(header::CONTENT_ENCODING)
        .and_then(|v| v.to_str().ok())
        .map(|s| s.trim().to_ascii_lowercase());
    let Some(enc) = encoding else {
        return Ok(body);
    };
    if enc.is_empty() || enc == "identity" {
        return Ok(body);
    }
    if enc == "gzip" || enc == "x-gzip" {
        let out = read_bounded(GzDecoder::new(body.as_ref()), MAX_RESPONSE_BYTES)?;
        headers.remove(header::CONTENT_ENCODING);
        headers.remove(header::CONTENT_LENGTH);
        return Ok(Bytes::from(out));
    }
    if enc == "deflate" {
        let decoded = read_bounded(ZlibDecoder::new(body.as_ref()), MAX_RESPONSE_BYTES)
            .or_else(|_| read_bounded(DeflateDecoder::new(body.as_ref()), MAX_RESPONSE_BYTES))?;
        headers.remove(header::CONTENT_ENCODING);
        headers.remove(header::CONTENT_LENGTH);
        return Ok(Bytes::from(decoded));
    }
    Ok(body)
}

fn origin_of(url: &Url) -> String {
    format!(
        "{}://{}:{}",
        url.scheme(),
        url.host_str().unwrap_or(""),
        url.port_or_known_default().unwrap_or(443)
    )
}

#[cfg(test)]
mod tests {
    use super::*;
    use flate2::write::GzEncoder;
    use flate2::Compression;
    use std::io::Write;

    #[test]
    fn strict_tls_protects_first_party_and_repo_hosts() {
        assert!(is_strict_tls_host("bananarey.us"));
        assert!(is_strict_tls_host("cdn.bananarey.us"));
        assert!(is_strict_tls_host("raw.githubusercontent.com"));
        assert!(is_strict_tls_host("picaapi.picacomic.com"));
        assert!(!is_strict_tls_host("nhentai.net"));
    }

    #[test]
    fn public_https_rejects_local_ip_and_custom_ports() {
        assert!(is_public_https_url(&Url::parse("https://example.com/a").unwrap()));
        assert!(!is_public_https_url(&Url::parse("http://example.com/a").unwrap()));
        assert!(!is_public_https_url(&Url::parse("https://127.0.0.1/a").unwrap()));
        assert!(!is_public_https_url(&Url::parse("https://example.com:8443/a").unwrap()));
        assert!(!is_public_https_url(&Url::parse("https://user:pass@example.com/").unwrap()));
    }

    #[test]
    fn h2_request_preserves_scheme_and_authority_and_strips_h1_headers() {
        let url = Url::parse("https://bananarey.us/plugins/sources/index.json?v=1").unwrap();
        let mut headers = HeaderMap::new();
        headers.insert(header::HOST, HeaderValue::from_static("bananarey.us"));
        headers.insert(header::CONNECTION, HeaderValue::from_static("keep-alive"));
        headers.insert(header::USER_AGENT, HeaderValue::from_static("Netgrey/2.21"));

        let h2_req = build_wire_request(&url, "bananarey.us", &Method::GET, &headers, Bytes::new(), true).unwrap();
        assert_eq!(h2_req.version(), Version::HTTP_2);
        assert_eq!(h2_req.uri().scheme_str(), Some("https"));
        assert_eq!(h2_req.uri().authority().map(|a| a.as_str()), Some("bananarey.us"));
        assert_eq!(h2_req.uri().path_and_query().map(|p| p.as_str()), Some("/plugins/sources/index.json?v=1"));
        assert!(!h2_req.headers().contains_key(header::HOST));
        assert!(!h2_req.headers().contains_key(header::CONNECTION));
        assert!(h2_req.headers().contains_key(header::USER_AGENT));

        let h1_req = build_wire_request(&url, "bananarey.us", &Method::GET, &headers, Bytes::new(), false).unwrap();
        assert_eq!(h1_req.version(), Version::HTTP_11);
        assert_eq!(h1_req.uri().scheme_str(), None);
        assert_eq!(h1_req.uri().path_and_query().map(|p| p.as_str()), Some("/plugins/sources/index.json?v=1"));
        assert_eq!(h1_req.headers().get(header::HOST).and_then(|v| v.to_str().ok()), Some("bananarey.us"));
    }

    #[test]
    fn decompresses_gzip_response_body_and_strips_encoding_header() {
        let mut enc = GzEncoder::new(Vec::new(), Compression::default());
        enc.write_all(br#"{"ok":true}"#).unwrap();
        let gz = enc.finish().unwrap();
        let mut headers = HeaderMap::new();
        headers.insert(header::CONTENT_ENCODING, HeaderValue::from_static("gzip"));
        headers.insert(header::CONTENT_LENGTH, HeaderValue::from_str(&gz.len().to_string()).unwrap());
        let out = decompress_body_if_needed(&mut headers, Bytes::from(gz)).unwrap();
        assert_eq!(&out[..], br#"{"ok":true}"#);
        assert!(!headers.contains_key(header::CONTENT_ENCODING));
        assert!(!headers.contains_key(header::CONTENT_LENGTH));
    }

    #[test]
    fn manual_proxy_overrides_runtime_proxy() {
        let t = AuroraTransport::new(Arc::new(SourceHealthRegistry::new(None)));
        assert_eq!(t.effective_proxy(), (None, false));
        t.set_runtime_proxy(Some("http://127.0.0.1:1082")).unwrap();
        assert_eq!(t.effective_proxy().0.as_ref().map(|u| u.as_str()), Some("http://127.0.0.1:1082/"));
        assert!(!t.effective_proxy().1);
        t.set_proxy(Some("http://127.0.0.1:7890")).unwrap();
        assert_eq!(t.effective_proxy().0.as_ref().map(|u| u.as_str()), Some("http://127.0.0.1:7890/"));
        assert!(t.effective_proxy().1);
        t.set_proxy(None).unwrap();
        assert_eq!(t.effective_proxy().0.as_ref().map(|u| u.as_str()), Some("http://127.0.0.1:1082/"));
        assert!(!t.effective_proxy().1);
    }
}
