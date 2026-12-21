pub mod challenge;
pub mod dns;
pub mod health;
pub mod session;
pub mod transport;

pub use challenge::{detect_cloudflare_challenge, is_html_content};
pub use dns::{is_bogon_or_private, is_tun_fake_ip, parse_doh_json, ResilientDns};
pub use health::{HealthSnapshot, SourceHealthRegistry};
pub use session::{validate_site_headers, SiteCookieJar};
pub use transport::{
    is_public_https_url, is_strict_tls_host, AuroraTransport, HttpRequest, HttpResponse, NetError,
};
