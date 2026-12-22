use crate::crypto_bridge::dispatch_crypto;
use crate::engine::{InvocationBudget, RuntimeError};
use aurora_net::{validate_site_headers, AuroraTransport, HttpRequest, NetError, SiteCookieJar};
use aurora_storage::AuroraDb;
use base64::{engine::general_purpose::STANDARD as B64, Engine};
use bytes::Bytes;
use http::{HeaderMap, HeaderName, HeaderValue, Method};
use serde_json::{json, Value};
use std::cell::RefCell;
use std::collections::HashMap;
use std::sync::Arc;
use std::time::Duration;
use url::Url;

pub trait HostCapabilities: 'static {
    fn call(&self, op: &str, args: &Value, budget: &InvocationBudget) -> Result<Value, RuntimeError>;
}

/// Strictly sandboxed capability set used when inspecting untrusted plugin manifests before install.
pub struct NoCapabilities;

impl HostCapabilities for NoCapabilities {
    fn call(&self, op: &str, args: &Value, _budget: &InvocationBudget) -> Result<Value, RuntimeError> {
        if op.starts_with("crypto.") {
            return dispatch_crypto(op, args).map_err(|_| RuntimeError::Blocked);
        }
        Err(RuntimeError::Blocked)
    }
}

/// Live capability implementation wired to our resilient `AuroraTransport`, encrypted SQLite KV,
/// and per-source isolated CookieJar.
pub struct LiveHostCapabilities {
    source_key: String,
    domains: Vec<String>,
    transport: Arc<AuroraTransport>,
    db: Arc<AuroraDb>,
    cookies: Arc<SiteCookieJar>,
    kv_data: RefCell<Value>,
    site_headers: HeaderMap,
    io: tokio::runtime::Runtime,
}

impl LiveHostCapabilities {
    pub fn open(
        source_key: String,
        domains: Vec<String>,
        transport: Arc<AuroraTransport>,
        db: Arc<AuroraDb>,
    ) -> Result<Self, RuntimeError> {
        let cookies = Arc::new(SiteCookieJar::open(source_key.clone(), Some(db.clone())));
        let kv_raw = db
            .read_source_kv(&source_key, "data")
            .ok()
            .flatten()
            .unwrap_or_else(|| "{}".into());
        let kv_data: Value = serde_json::from_str(&kv_raw).unwrap_or_else(|_| json!({}));

        let settings_raw = db
            .read_source_kv(&source_key, "settings")
            .ok()
            .flatten()
            .unwrap_or_else(|| "{}".into());
        let settings_val: Value = serde_json::from_str(&settings_raw).unwrap_or_else(|_| json!({}));
        let custom_headers_json = settings_val["siteRequestHeaders"].as_str().unwrap_or("");
        let custom_ua = settings_val["siteUserAgent"].as_str().unwrap_or("");
        let site_headers = validate_site_headers(custom_headers_json, custom_ua)
            .unwrap_or_default();

        let io = tokio::runtime::Builder::new_current_thread()
            .enable_all()
            .build()
            .map_err(|_| RuntimeError::Network)?;

        Ok(Self {
            source_key,
            domains,
            transport,
            db,
            cookies,
            kv_data: RefCell::new(kv_data),
            site_headers,
            io,
        })
    }

    pub fn sanitized_settings(&self) -> Value {
        let raw = self
            .db
            .read_source_kv(&self.source_key, "settings")
            .ok()
            .flatten()
            .unwrap_or_else(|| "{}".into());
        let mut val: Value = serde_json::from_str(&raw).unwrap_or_else(|_| json!({}));
        if let Some(obj) = val.as_object_mut() {
            obj.remove("siteRequestHeaders");
            obj.remove("siteUserAgent");
            obj.remove("siteCookieImport");
        }
        val
    }

    fn handle_http(&self, args: &Value, budget: &InvocationBudget) -> Result<Value, RuntimeError> {
        let raw_url = args["url"].as_str().ok_or(RuntimeError::Config)?;
        let url = Url::parse(raw_url).map_err(|_| RuntimeError::Config)?;
        let method = Method::from_bytes(
            args["method"]
                .as_str()
                .unwrap_or("GET")
                .to_ascii_uppercase()
                .as_bytes(),
        )
        .map_err(|_| RuntimeError::Config)?;

        let mut headers = self.site_headers.clone();
        if let Some(map) = args["headers"].as_object() {
            for (k, v) in map {
                if let (Ok(hn), Some(vs)) = (HeaderName::from_bytes(k.as_bytes()), v.as_str()) {
                    if let Ok(hv) = HeaderValue::from_str(vs) {
                        headers.insert(hn, hv);
                    }
                }
            }
        }

        let body = if let Some(b64) = args["bodyBase64"].as_str() {
            let decoded = B64.decode(b64.as_bytes()).map_err(|_| RuntimeError::Config)?;
            Some(Bytes::from(decoded))
        } else {
            args["body"].as_str().map(|s| Bytes::from(s.as_bytes().to_vec()))
        };
        let req_timeout = Duration::from_millis(args["timeout"].as_u64().unwrap_or(15_000))
            .min(budget.remaining());

        let resp = self
            .io
            .block_on(self.transport.execute(
                HttpRequest {
                    url,
                    method,
                    headers,
                    body,
                    timeout: req_timeout,
                    follow_redirects: args["followRedirects"].as_bool() != Some(false),
                    allowed_domains: self.domains.clone(),
                    source_key: self.source_key.clone(),
                    cookie_jar: Some(self.cookies.clone()),
                },
                budget.cancel_token(),
            ))
            .map_err(|e| match e {
                NetError::CloudflareChallenge { url } => RuntimeError::Cloudflare(url),
                NetError::Cancelled => RuntimeError::Cancelled,
                NetError::Timeout => RuntimeError::Timeout,
                NetError::Blocked => RuntimeError::Blocked,
                _ => RuntimeError::Network,
            })?;

        let resp_body = if args["responseType"].as_str() == Some("base64") {
            B64.encode(&resp.body)
        } else {
            decode_body_text(&resp.headers, &resp.body)
        };
        let mut out_headers = HashMap::new();
        for (k, v) in &resp.headers {
            if let Ok(vs) = v.to_str() {
                out_headers.insert(k.as_str().to_ascii_lowercase(), vs.to_owned());
            }
        }
        Ok(json!({
            "status": resp.status.as_u16(),
            "url": resp.final_url.to_string(),
            "headers": out_headers,
            "body": resp_body,
        }))
    }
}

fn decode_body_text(headers: &HeaderMap, bytes: &[u8]) -> String {
    if let Some(ct) = headers
        .get(http::header::CONTENT_TYPE)
        .and_then(|v| v.to_str().ok())
    {
        for part in ct.split(';') {
            let trimmed = part.trim();
            if let Some(cs) = trimmed.strip_prefix("charset=") {
                let label = cs.trim_matches('"').trim();
                if let Some(enc) = encoding_rs::Encoding::for_label(label.as_bytes()) {
                    let (decoded, _, _) = enc.decode(bytes);
                    return decoded.into_owned();
                }
            }
        }
    }
    String::from_utf8_lossy(bytes).into_owned()
}

impl HostCapabilities for LiveHostCapabilities {
    fn call(&self, op: &str, args: &Value, budget: &InvocationBudget) -> Result<Value, RuntimeError> {
        if op.starts_with("crypto.") {
            return dispatch_crypto(op, args).map_err(|_| RuntimeError::Config);
        }
        match op {
            "http.request" => self.handle_http(args, budget),
            "store.get" => {
                let key = args["key"].as_str().ok_or(RuntimeError::Config)?;
                Ok(self.kv_data.borrow().get(key).cloned().unwrap_or(Value::Null))
            }
            "store.set" => {
                let key = args["key"].as_str().ok_or(RuntimeError::Config)?;
                let val = args["value"].clone();
                if let Some(obj) = self.kv_data.borrow_mut().as_object_mut() {
                    if val.is_null() {
                        obj.remove(key);
                    } else {
                        obj.insert(key.to_owned(), val);
                    }
                }
                Ok(Value::Null)
            }
            "store.flush" => {
                let serialized = serde_json::to_string(&*self.kv_data.borrow())
                    .map_err(|_| RuntimeError::Internal)?;
                self.db
                    .write_source_kv(&self.source_key, "data", &serialized)
                    .map_err(|_| RuntimeError::Internal)?;
                Ok(Value::Null)
            }
            "cookies.get" => {
                let url_str = args["url"].as_str().ok_or(RuntimeError::Config)?;
                let url = Url::parse(url_str).map_err(|_| RuntimeError::Config)?;
                Ok(json!(self.cookies.as_map_for(&url)))
            }
            "cookies.set" => {
                let url_str = args["url"].as_str().ok_or(RuntimeError::Config)?;
                let url = Url::parse(url_str).map_err(|_| RuntimeError::Config)?;
                if let Some(map) = args["cookies"].as_object() {
                    let pairs: Vec<String> = map
                        .iter()
                        .filter_map(|(k, v)| Some(format!("{k}={}", v.as_str()?)))
                        .collect();
                    self.cookies
                        .import_cookie_header(&url, &pairs.join("; "), &self.domains);
                }
                Ok(Value::Null)
            }
            "cookies.clear" => {
                self.cookies.clear();
                Ok(Value::Null)
            }
            "log.emit" => Ok(Value::Null),
            _ => Err(RuntimeError::Unsupported),
        }
    }
}
