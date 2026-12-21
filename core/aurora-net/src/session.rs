use aurora_storage::{AuroraDb, StoredCookieRow};
use cookie::Cookie;
use cookie_store::CookieStore;
use http::{HeaderMap, HeaderName, HeaderValue};
use std::collections::BTreeMap;
use std::sync::{Arc, Mutex};
use url::Url;

pub fn validate_site_headers(raw_json: &str, user_agent: &str) -> Result<HeaderMap, &'static str> {
    let mut headers = HeaderMap::new();
    let trimmed = raw_json.trim();
    if !trimmed.is_empty() {
        if trimmed.len() > 16_384 {
            return Err("CONFIG");
        }
        let map: BTreeMap<String, String> =
            serde_json::from_str(trimmed).map_err(|_| "CONFIG")?;
        if map.len() > 32 {
            return Err("CONFIG");
        }
        for (name, val) in map {
            let key = HeaderName::from_bytes(name.as_bytes()).map_err(|_| "CONFIG")?;
            let ks = key.as_str();
            if matches!(
                ks,
                "cookie"
                    | "set-cookie"
                    | "host"
                    | "connection"
                    | "content-length"
                    | "transfer-encoding"
                    | "upgrade"
                    | "te"
                    | "trailer"
                    | "user-agent"
                    | "accept-encoding"
            ) || ks.starts_with("proxy-")
                || ks.starts_with("sec-")
                || val.bytes().any(|b| !(32..127).contains(&b))
            {
                return Err("CONFIG");
            }
            let hv = HeaderValue::from_str(&val).map_err(|_| "CONFIG")?;
            headers.insert(key, hv);
        }
    }
    let ua = user_agent.trim();
    if !ua.is_empty() {
        if ua.len() > 1024 || ua.bytes().any(|b| !(32..127).contains(&b)) {
            return Err("CONFIG");
        }
        headers.insert(
            http::header::USER_AGENT,
            HeaderValue::from_str(ua).map_err(|_| "CONFIG")?,
        );
    }
    Ok(headers)
}

/// Strictly isolated per-source CookieJar backed by AES-256-GCM encrypted SQLite rows.
pub struct SiteCookieJar {
    source_key: String,
    db: Option<Arc<AuroraDb>>,
    store: Mutex<CookieStore>,
}

impl std::fmt::Debug for SiteCookieJar {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        f.debug_struct("SiteCookieJar")
            .field("source_key", &self.source_key)
            .finish()
    }
}

impl SiteCookieJar {
    pub fn open(source_key: String, db: Option<Arc<AuroraDb>>) -> Self {
        let mut store = CookieStore::default();
        if let Some(ref db_ref) = db {
            if let Ok(rows) = db_ref.list_source_cookies(&source_key) {
                for r in rows {
                    if r.domain.is_empty() {
                        continue;
                    }
                    let cookie = Cookie::build((r.name, r.value))
                        .domain(r.domain.clone())
                        .path(r.path.clone())
                        .secure(r.secure)
                        .http_only(r.http_only)
                        .build();
                    if let Ok(url) = Url::parse(&format!("https://{}/", r.domain.trim_start_matches('.'))) {
                        let _ = store.insert_raw(&cookie, &url);
                    }
                }
            }
        }
        Self {
            source_key,
            db,
            store: Mutex::new(store),
        }
    }

    pub fn cookie_header_for(&self, url: &Url) -> Option<String> {
        let store = self.store.lock().unwrap_or_else(|e| e.into_inner());
        let pairs: Vec<String> = store
            .matches(url)
            .into_iter()
            .filter(|c| !c.secure().unwrap_or(false) || url.scheme() == "https")
            .map(|c| format!("{}={}", c.name(), c.value()))
            .collect();
        if pairs.is_empty() {
            None
        } else {
            Some(pairs.join("; "))
        }
    }

    pub fn store_response_cookies(&self, url: &Url, headers: &HeaderMap, allowed_domains: &[String]) {
        let host = match url.host_str() {
            Some(h) => h.to_ascii_lowercase(),
            None => return,
        };
        if !allowed_domains.is_empty() && !host_in_domains(&host, allowed_domains) {
            return;
        }
        let mut changed = false;
        {
            let mut store = self.store.lock().unwrap_or_else(|e| e.into_inner());
            for val in headers.get_all(http::header::SET_COOKIE) {
                if let Ok(raw) = val.to_str() {
                    if let Ok(c) = Cookie::parse(raw.to_owned()) {
                        if let Some(d) = c.domain() {
                            let d_clean = d.trim_start_matches('.').to_ascii_lowercase();
                            if !allowed_domains.is_empty() && !host_in_domains(&d_clean, allowed_domains) {
                                continue;
                            }
                        }
                        if store.insert_raw(&c, url).is_ok() {
                            changed = true;
                        }
                    }
                }
            }
        }
        if changed {
            self.persist();
        }
    }

    pub fn import_cookie_header(&self, url: &Url, header_value: &str, allowed_domains: &[String]) {
        let host = match url.host_str() {
            Some(h) => h.to_ascii_lowercase(),
            None => return,
        };
        if !allowed_domains.is_empty() && !host_in_domains(&host, allowed_domains) {
            return;
        }
        {
            let mut store = self.store.lock().unwrap_or_else(|e| e.into_inner());
            for pair in header_value.split(';') {
                let p = pair.trim();
                let Some((name, val)) = p.split_once('=') else {
                    continue;
                };
                let name = name.trim();
                let val = val.trim();
                if name.is_empty() {
                    continue;
                }
                let cookie = Cookie::build((name.to_owned(), val.to_owned()))
                    .domain(host.clone())
                    .path("/")
                    .secure(url.scheme() == "https")
                    .build();
                let _ = store.insert_raw(&cookie, url);
            }
        }
        self.persist();
    }

    pub fn clear(&self) {
        {
            let mut store = self.store.lock().unwrap_or_else(|e| e.into_inner());
            store.clear();
        }
        if let Some(ref db) = self.db {
            let _ = db.clear_source_cookies(&self.source_key);
        }
    }

    pub fn as_map_for(&self, url: &Url) -> BTreeMap<String, String> {
        let store = self.store.lock().unwrap_or_else(|e| e.into_inner());
        let mut out = BTreeMap::new();
        for c in store.matches(url) {
            out.insert(c.name().to_owned(), c.value().to_owned());
        }
        out
    }

    fn persist(&self) {
        let Some(ref db) = self.db else {
            return;
        };
        let rows: Vec<StoredCookieRow> = {
            let store = self.store.lock().unwrap_or_else(|e| e.into_inner());
            store
                .iter_unexpired()
                .filter_map(|c| {
                    let domain = c.domain()?.to_owned();
                    let path = c.path().unwrap_or("/").to_owned();
                    Some(StoredCookieRow {
                        source_key: self.source_key.clone(),
                        domain,
                        path,
                        name: c.name().to_owned(),
                        value: c.value().to_owned(),
                        expires_at: None,
                        secure: c.secure().unwrap_or(false),
                        http_only: c.http_only().unwrap_or(false),
                        same_site: None,
                    })
                })
                .collect()
        };
        let _ = db.replace_source_cookies(&self.source_key, &rows);
    }
}

pub fn host_in_domains(host: &str, domains: &[String]) -> bool {
    let h = host.to_ascii_lowercase();
    domains.iter().any(|d| {
        let clean = d.trim_start_matches('.').to_ascii_lowercase();
        !clean.is_empty() && (h == clean || h.ends_with(&format!(".{clean}")))
    })
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn isolates_cookies_to_declared_domains_and_blocks_forbidden_headers() {
        assert!(validate_site_headers(r#"{"Host":"evil.com"}"#, "").is_err());
        assert!(validate_site_headers(r#"{"Cookie":"a=b"}"#, "").is_err());
        assert!(validate_site_headers(r#"{"Accept-Language":"zh-HK"}"#, "CustomUA/1.0").is_ok());

        let jar = SiteCookieJar::open("demo".into(), None);
        let site = Url::parse("https://example.com/").unwrap();
        let other = Url::parse("https://evil.org/").unwrap();
        let allowed = vec!["example.com".to_owned()];
        jar.import_cookie_header(&site, "session=xyz; theme=dark", &allowed);
        jar.import_cookie_header(&other, "steal=1", &allowed);
        assert!(jar.cookie_header_for(&site).unwrap().contains("session=xyz"));
        assert!(jar.cookie_header_for(&other).is_none());
    }
}
