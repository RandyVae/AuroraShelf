use aurora_domain::{
    build_tavern_messages, contract_json, default_block_presets, match_work_references,
    parse_hls_media_playlist, parse_tavern_card_bytes, parse_timed_lyrics, BlockConfig,
    ContentFilter, TagDictionary, WorkMetadata,
};
use aurora_hub::{PluginHub, PluginPreview};
use aurora_net::{validate_site_headers, AuroraTransport, SiteCookieJar, SourceHealthRegistry};
use aurora_runtime::{InvocationBudget, LiveHostCapabilities, SourceRuntime};
use aurora_storage::{
    export_cbz, export_ngbak, import_cbz, import_ngbak, now_ms_pub, AuroraDb, NovelBookmarkRow,
    TavernCardRow, TavernSessionRow,
};
use std::path::Path;
use serde_json::{json, Value};
use std::collections::HashMap;
use std::rc::Rc;
use std::sync::{Arc, Mutex};
use std::time::{Duration, Instant};
use tokio_util::sync::CancellationToken;
use url::Url;

const BROWSE_CACHE_MAX_ENTRIES: usize = 256;
const BROWSE_CACHE_TTL: Duration = Duration::from_secs(180);

#[derive(Clone)]
struct CachedPluginMeta {
    enabled: bool,
    domains: Vec<String>,
    script: Arc<str>,
}

#[derive(Clone)]
struct CachedBrowseEntry {
    source_key: String,
    inserted_at: Instant,
    payload: String,
}

fn is_cacheable_browse_method(method: &str) -> bool {
    matches!(
        method,
        "feed"
            | "search"
            | "detail"
            | "chapter"
            | "textChapter"
            | "ranking"
            | "metadataSearch"
            | "metadataDetail"
            | "related"
    )
}

fn is_non_empty_ok_browse_payload(method: &str, payload: &Value) -> bool {
    if payload["ok"].as_bool() != Some(true) {
        return false;
    }
    let val = &payload["value"];
    if val.is_null() {
        return false;
    }
    match method {
        "feed" | "search" | "ranking" | "metadataSearch" => val["items"]
            .as_array()
            .is_some_and(|arr| !arr.is_empty()),
        _ => true,
    }
}

uniffi::setup_scaffolding!();

#[derive(Debug, thiserror::Error, uniffi::Error)]
pub enum AuroraCoreError {
    #[error("Storage error: {msg}")]
    Storage { msg: String },
    #[error("Invalid config: {msg}")]
    Config { msg: String },
    #[error("Plugin error: {msg}")]
    Plugin { msg: String },
    #[error("Network error: {msg}")]
    Network { msg: String },
    #[error("SHA-256 mismatch")]
    ShaMismatch,
    #[error("Incompatible app version")]
    Incompatible,
    #[error("Not found: {msg}")]
    NotFound { msg: String },
}

#[derive(Debug, Clone, uniffi::Record)]
pub struct FfiWorkReference {
    pub source_key: String,
    pub work_id: String,
    pub matched_by: String,
}

#[derive(Debug, Clone, uniffi::Record)]
pub struct FfiTagSuggestion {
    pub namespace: String,
    pub name: String,
    pub translation: String,
}

#[derive(Debug, Clone, uniffi::Record)]
pub struct FfiCookieItem {
    pub name: String,
    pub value: String,
    pub domain: String,
    pub path: String,
    pub secure: bool,
    pub http_only: bool,
}

#[uniffi::export(with_foreign)]
pub trait BundledAssetLoader: Send + Sync {
    fn load_asset(&self, name: String) -> Option<Vec<u8>>;
}

#[uniffi::export(with_foreign)]
pub trait HostBrowserBridge: Send + Sync {
    /// Opens declarative age-gate confirmation (only when `adult_confirmed == true`)
    /// or returns false if user-visible interaction is required.
    fn run_age_confirmation(&self, source_key: String, url: String, rule_json: String) -> bool;
    /// Clears browser-side cookies for the plugin's declared domains.
    fn clear_browser_cookies(&self, source_key: String, domains: Vec<String>);
}

#[derive(uniffi::Object)]
pub struct AuroraCoreEngine {
    db: Arc<AuroraDb>,
    health: Arc<SourceHealthRegistry>,
    transport: Arc<AuroraTransport>,
    hub: PluginHub,
    tag_dict: Mutex<TagDictionary>,
    pending_previews: Mutex<HashMap<String, PluginPreview>>,
    active_filter: Mutex<ContentFilter>,
    plugin_meta_cache: Mutex<HashMap<String, CachedPluginMeta>>,
    browse_cache: Mutex<HashMap<String, CachedBrowseEntry>>,
}

#[uniffi::export]
impl AuroraCoreEngine {
    #[uniffi::constructor]
    pub fn open(
        data_dir: String,
        device_key: Vec<u8>,
        app_version: String,
    ) -> Result<Arc<Self>, AuroraCoreError> {
        let db = Arc::new(
            AuroraDb::open(&data_dir, &device_key)
                .map_err(|e| AuroraCoreError::Storage { msg: e.to_string() })?,
        );
        let health = Arc::new(SourceHealthRegistry::new(Some(db.clone())));
        let transport = Arc::new(AuroraTransport::new(health.clone()));

        if let Ok(Some(proxy)) = db.get_flag("proxy_url") {
            let _ = transport.set_proxy(Some(&proxy));
        }
        if let Ok(Some(doh_flag)) = db.get_flag("dns_fallback_enabled") {
            transport.set_dns_fallback_enabled(doh_flag != "false");
        }

        let hub = PluginHub::new(db.clone(), transport.clone(), app_version)
            .map_err(|e| AuroraCoreError::Plugin { msg: e.to_string() })?;

        let block_cfg: BlockConfig = db
            .get_block_rules()
            .ok()
            .flatten()
            .and_then(|raw| serde_json::from_str(&raw).ok())
            .unwrap_or_else(|| BlockConfig {
                presets: default_block_presets(),
                ..Default::default()
            });
        let active_filter = ContentFilter::compile(&block_cfg);

        Ok(Arc::new(Self {
            db,
            health,
            transport,
            hub,
            tag_dict: Mutex::new(TagDictionary::default()),
            pending_previews: Mutex::new(HashMap::new()),
            active_filter: Mutex::new(active_filter),
            plugin_meta_cache: Mutex::new(HashMap::new()),
            browse_cache: Mutex::new(HashMap::new()),
        }))
    }

    fn invalidate_all_plugin_caches(&self) {
        self.plugin_meta_cache.lock().unwrap_or_else(|e| e.into_inner()).clear();
        self.browse_cache.lock().unwrap_or_else(|e| e.into_inner()).clear();
        self.transport.clear_cache();
    }

    fn invalidate_plugin_cache(&self, key: &str) {
        self.plugin_meta_cache.lock().unwrap_or_else(|e| e.into_inner()).remove(key);
        self.browse_cache
            .lock()
            .unwrap_or_else(|e| e.into_inner())
            .retain(|_, v| v.source_key != key);
        self.transport.invalidate_source_cache(key);
    }

    pub fn contract_spec(&self) -> String {
        contract_json().to_owned()
    }

    pub fn set_network_proxy(&self, proxy_url: Option<String>) -> Result<(), AuroraCoreError> {
        self.transport
            .set_proxy(proxy_url.as_deref())
            .map_err(|e| AuroraCoreError::Config { msg: e.to_string() })?;
        self.browse_cache.lock().unwrap_or_else(|e| e.into_inner()).clear();
        let val = proxy_url.unwrap_or_default();
        self.db
            .set_flag("proxy_url", &val)
            .map_err(|e| AuroraCoreError::Storage { msg: e.to_string() })
    }

    pub fn set_runtime_proxy(&self, proxy_url: Option<String>) -> Result<(), AuroraCoreError> {
        self.transport
            .set_runtime_proxy(proxy_url.as_deref())
            .map_err(|e| AuroraCoreError::Config { msg: e.to_string() })?;
        self.browse_cache.lock().unwrap_or_else(|e| e.into_inner()).clear();
        Ok(())
    }

    pub fn get_network_proxy(&self) -> String {
        self.db
            .get_flag("proxy_url")
            .ok()
            .flatten()
            .unwrap_or_default()
    }

    pub fn set_dns_fallback_enabled(&self, enabled: bool) -> Result<(), AuroraCoreError> {
        self.transport.set_dns_fallback_enabled(enabled);
        self.db
            .set_flag("dns_fallback_enabled", if enabled { "true" } else { "false" })
            .map_err(|e| AuroraCoreError::Storage { msg: e.to_string() })
    }

    pub fn apply_remote_mirrors(&self, mirrors_json: String) -> Result<(), AuroraCoreError> {
        let map: HashMap<String, Vec<String>> = serde_json::from_str(&mirrors_json)
            .map_err(|e| AuroraCoreError::Config { msg: e.to_string() })?;
        self.health.apply_manifest_mirrors(map);
        Ok(())
    }

    pub fn is_adult_confirmed(&self) -> bool {
        self.db
            .get_flag("adult_confirmed")
            .ok()
            .flatten()
            .is_some_and(|v| v == "true")
    }

    pub fn set_adult_confirmed(&self, confirmed: bool) -> Result<(), AuroraCoreError> {
        self.browse_cache.lock().unwrap_or_else(|e| e.into_inner()).clear();
        self.db
            .set_flag("adult_confirmed", if confirmed { "true" } else { "false" })
            .map_err(|e| AuroraCoreError::Storage { msg: e.to_string() })
    }

    /// Clean-room declarative 18+ age-gate confirmation scripts (never touches CAPTCHA/Turnstile).
    pub fn age_confirmation_scripts(&self) -> String {
        json!({
            "checkAndSubmit": r#"(function(rule, targetUrl, alreadySubmitted){
                if (!rule || !rule.selector) return 'NO_RULE';
                var gate = document.querySelector(rule.selector);
                var ready = rule.readySelector ? document.querySelector(rule.readySelector) : null;
                if (ready && (!gate || gate.offsetParent === null)) return 'READY:CONTENT';
                if (!gate) return 'WAITING';
                if (alreadySubmitted) return 'WAITING';
                if (gate.tagName === 'FORM') { gate.submit(); return 'SUBMITTED'; }
                if (typeof gate.click === 'function') { gate.click(); return 'SUBMITTED'; }
                return 'WAITING';
            })"#
        })
        .to_string()
    }

    pub fn load_bundled_plugins(
        &self,
        index_json: String,
        loader: Arc<dyn BundledAssetLoader>,
    ) -> Result<u32, AuroraCoreError> {
        let count = self
            .hub
            .seed_bundled(&index_json, |name| loader.load_asset(name.to_owned()))
            .map_err(map_hub_err)?;
        self.invalidate_all_plugin_caches();
        Ok(count as u32)
    }

    pub fn load_tag_dictionary(&self, json_text: String) -> Result<u32, AuroraCoreError> {
        let dict = TagDictionary::from_json(&json_text)
            .map_err(|e| AuroraCoreError::Config { msg: e.to_string() })?;
        let count = dict.len();
        *self.tag_dict.lock().map_err(|_| AuroraCoreError::Storage { msg: "lock".into() })? = dict;
        Ok(count as u32)
    }

    pub fn suggest_tags(&self, query: String, limit: u32) -> Vec<FfiTagSuggestion> {
        self.tag_dict
            .lock()
            .map(|d| {
                d.suggest(&query, limit.clamp(1, 50) as usize)
                    .into_iter()
                    .map(|s| FfiTagSuggestion {
                        namespace: s.namespace,
                        name: s.name,
                        translation: s.translation,
                    })
                    .collect()
            })
            .unwrap_or_default()
    }

    pub fn list_plugins(&self) -> Result<String, AuroraCoreError> {
        let rows = self
            .db
            .list_plugins()
            .map_err(|e| AuroraCoreError::Storage { msg: e.to_string() })?;
        serde_json::to_string(&rows).map_err(|e| AuroraCoreError::Storage { msg: e.to_string() })
    }

    pub fn get_plugin_manifest(&self, key: String) -> Result<String, AuroraCoreError> {
        let row = self
            .db
            .get_plugin(&key)
            .map_err(|e| AuroraCoreError::Storage { msg: e.to_string() })?
            .ok_or_else(|| AuroraCoreError::NotFound { msg: key })?;
        Ok(row.manifest_json)
    }

    pub fn set_plugin_enabled(&self, key: String, enabled: bool) -> Result<(), AuroraCoreError> {
        let res = self
            .db
            .set_plugin_enabled(&key, enabled)
            .map_err(|e| AuroraCoreError::Storage { msg: e.to_string() });
        if res.is_ok() {
            self.invalidate_plugin_cache(&key);
        }
        res
    }

    pub fn reorder_plugins(&self, ordered_keys: Vec<String>) -> Result<(), AuroraCoreError> {
        self.db
            .reorder_plugins(&ordered_keys)
            .map_err(|e| AuroraCoreError::Storage { msg: e.to_string() })
    }

    pub fn save_plugin_settings(&self, key: String, settings_json: String) -> Result<(), AuroraCoreError> {
        let val: Value = serde_json::from_str(&settings_json)
            .map_err(|e| AuroraCoreError::Config { msg: e.to_string() })?;
        let raw_hdr = val["siteRequestHeaders"].as_str().unwrap_or("");
        let raw_ua = val["siteUserAgent"].as_str().unwrap_or("");
        validate_site_headers(raw_hdr, raw_ua)
            .map_err(|e| AuroraCoreError::Config { msg: e.to_owned() })?;
        self.db
            .write_source_kv(&key, "settings", &settings_json)
            .map_err(|e| AuroraCoreError::Storage { msg: e.to_string() })?;
        self.invalidate_plugin_cache(&key);
        Ok(())
    }

    pub fn get_plugin_settings(&self, key: String) -> Result<String, AuroraCoreError> {
        Ok(self
            .db
            .read_source_kv(&key, "settings")
            .map_err(|e| AuroraCoreError::Storage { msg: e.to_string() })?
            .unwrap_or_else(|| "{}".into()))
    }

    pub fn import_site_cookies(
        &self,
        key: String,
        site_url: String,
        cookie_header: String,
    ) -> Result<(), AuroraCoreError> {
        let row = self
            .db
            .get_plugin(&key)
            .map_err(|e| AuroraCoreError::Storage { msg: e.to_string() })?
            .ok_or_else(|| AuroraCoreError::NotFound { msg: key.clone() })?;
        let manifest: Value = serde_json::from_str(&row.manifest_json)
            .map_err(|e| AuroraCoreError::Plugin { msg: e.to_string() })?;
        let domains: Vec<String> = manifest["domains"]
            .as_array()
            .into_iter()
            .flatten()
            .filter_map(Value::as_str)
            .map(str::to_owned)
            .collect();
        let url = Url::parse(&site_url).map_err(|e| AuroraCoreError::Config { msg: e.to_string() })?;
        let jar = SiteCookieJar::open(key.clone(), Some(self.db.clone()));
        jar.import_cookie_header(&url, &cookie_header, &domains);
        self.invalidate_plugin_cache(&key);
        Ok(())
    }

    pub fn clear_site_cookies(&self, key: String) -> Result<(), AuroraCoreError> {
        self.db
            .clear_source_cookies(&key)
            .map_err(|e| AuroraCoreError::Storage { msg: e.to_string() })?;
        self.invalidate_plugin_cache(&key);
        Ok(())
    }

    pub fn check_plugin_updates(&self) -> Result<String, AuroraCoreError> {
        let cancel = CancellationToken::new();
        let report = self
            .hub
            .check_official_updates(&cancel)
            .map_err(map_hub_err)?;
        serde_json::to_string(&report).map_err(|e| AuroraCoreError::Plugin { msg: e.to_string() })
    }

    pub fn fetch_third_party_repository(&self, repo_url: String) -> Result<String, AuroraCoreError> {
        let cancel = CancellationToken::new();
        let entries = self
            .hub
            .fetch_third_party_repository(&repo_url, &cancel)
            .map_err(map_hub_err)?;
        serde_json::to_string(&entries).map_err(|e| AuroraCoreError::Plugin { msg: e.to_string() })
    }

    pub fn preview_plugin_url(
        &self,
        urls: Vec<String>,
        expected_sha256: Option<String>,
        repository_url: Option<String>,
        origin: String,
    ) -> Result<String, AuroraCoreError> {
        let cancel = CancellationToken::new();
        let preview = self
            .hub
            .preview_plugin_url(
                &urls,
                expected_sha256.as_deref(),
                repository_url.as_deref(),
                &origin,
                &cancel,
            )
            .map_err(map_hub_err)?;
        let token = format!("{}:{}", preview.key, preview.sha256);
        let summary = json!({
            "previewToken": token,
            "key": preview.key,
            "name": preview.name,
            "version": preview.version,
            "minAppVersion": preview.min_app_version,
            "maxAppVersion": preview.max_app_version,
            "sha256": preview.sha256,
            "compatible": preview.compatible,
            "origin": preview.origin,
            "manifest": serde_json::from_str::<Value>(&preview.manifest_json).unwrap_or(Value::Null),
        })
        .to_string();
        self.pending_previews
            .lock()
            .map_err(|_| AuroraCoreError::Storage { msg: "lock".into() })?
            .insert(token, preview);
        Ok(summary)
    }

    pub fn install_previewed_plugin(&self, preview_token: String) -> Result<(), AuroraCoreError> {
        let preview = self
            .pending_previews
            .lock()
            .map_err(|_| AuroraCoreError::Storage { msg: "lock".into() })?
            .remove(&preview_token)
            .ok_or_else(|| AuroraCoreError::NotFound { msg: preview_token })?;
        let res = self.hub.install_preview(&preview).map_err(map_hub_err);
        if res.is_ok() {
            self.invalidate_all_plugin_caches();
        }
        res
    }

    pub fn uninstall_plugin(
        &self,
        key: String,
        mark_withdrawn: bool,
    ) -> Result<(), AuroraCoreError> {
        let res = self
            .hub
            .uninstall_plugin(&key, mark_withdrawn)
            .map_err(map_hub_err);
        if res.is_ok() {
            self.invalidate_plugin_cache(&key);
        }
        res
    }

    pub fn browse_plugin(
        &self,
        key: String,
        method: String,
        args_json: String,
    ) -> Result<String, AuroraCoreError> {
        let cacheable = is_cacheable_browse_method(&method);
        let cache_key = if cacheable {
            Some(format!("{key}|{method}|{args_json}"))
        } else {
            None
        };
        if let Some(ref ck) = cache_key {
            let mut cache = self.browse_cache.lock().unwrap_or_else(|e| e.into_inner());
            if let Some(entry) = cache.get(ck) {
                if entry.inserted_at.elapsed() <= BROWSE_CACHE_TTL {
                    return Ok(entry.payload.clone());
                }
                cache.remove(ck);
            }
        }

        // Extract cloned meta in a separate statement so the MutexGuard drops before `else` runs.
        // (In Rust 2021, temporaries in `if let` scrutinees stay alive for the entire `if/else`.)
        let cached_meta = self
            .plugin_meta_cache
            .lock()
            .unwrap_or_else(|e| e.into_inner())
            .get(&key)
            .cloned();
        let meta = if let Some(hit) = cached_meta {
            hit
        } else {
            let row = self
                .db
                .get_plugin(&key)
                .map_err(|e| AuroraCoreError::Storage { msg: e.to_string() })?
                .ok_or_else(|| AuroraCoreError::NotFound { msg: key.clone() })?;
            let script_path = self.db.plugin_script_path(&key);
            let script: Arc<str> = std::fs::read_to_string(&script_path)
                .map_err(|e| AuroraCoreError::Storage { msg: e.to_string() })?
                .into();
            let manifest: Value = serde_json::from_str(&row.manifest_json)
                .map_err(|e| AuroraCoreError::Plugin { msg: e.to_string() })?;
            let mut domains: Vec<String> = manifest["domains"]
                .as_array()
                .into_iter()
                .flatten()
                .filter_map(Value::as_str)
                .map(str::to_owned)
                .collect();
            if let Ok(Some(raw_settings)) = self.db.read_source_kv(&key, "settings") {
                if let Ok(sv) = serde_json::from_str::<Value>(&raw_settings) {
                    if let Some(server_url) = sv["serverUrl"].as_str() {
                        if let Ok(parsed) = Url::parse(server_url.trim()) {
                            if aurora_net::is_public_https_url(&parsed) {
                                if let Some(host) = parsed.host_str() {
                                    let lower = host.to_ascii_lowercase();
                                    if !domains.iter().any(|d| d.eq_ignore_ascii_case(&lower)) {
                                        domains.push(lower);
                                    }
                                }
                            }
                        }
                    }
                }
            }
            let built = CachedPluginMeta {
                enabled: row.enabled,
                domains,
                script,
            };
            self.plugin_meta_cache
                .lock()
                .unwrap_or_else(|e| e.into_inner())
                .insert(key.clone(), built.clone());
            built
        };

        if !meta.enabled {
            return Err(AuroraCoreError::Plugin {
                msg: format!("Plugin {key} is disabled"),
            });
        }
        let args: Vec<Value> = serde_json::from_str(&args_json)
            .map_err(|e| AuroraCoreError::Config { msg: e.to_string() })?;

        let caps = LiveHostCapabilities::open(
            key.clone(),
            meta.domains,
            self.transport.clone(),
            self.db.clone(),
        )
        .map_err(|e| AuroraCoreError::Plugin { msg: e.to_string() })?;
        let settings = caps.sanitized_settings();
        let rt = SourceRuntime::open(
            &key,
            &meta.script,
            &settings,
            Rc::new(caps),
            InvocationBudget::new(Duration::from_secs(30)),
        )
        .map_err(|e| AuroraCoreError::Plugin { msg: e.to_string() })?;
        let out = rt
            .invoke(&method, &args, InvocationBudget::new(Duration::from_secs(30)))
            .map_err(|e| AuroraCoreError::Plugin { msg: e.to_string() })?;
        let serialized = out.to_string();
        if let Some(ck) = cache_key {
            if is_non_empty_ok_browse_payload(&method, &out) {
                let mut cache = self.browse_cache.lock().unwrap_or_else(|e| e.into_inner());
                if cache.len() >= BROWSE_CACHE_MAX_ENTRIES {
                    let now = Instant::now();
                    cache.retain(|_, v| now.duration_since(v.inserted_at) <= BROWSE_CACHE_TTL);
                    if cache.len() >= BROWSE_CACHE_MAX_ENTRIES {
                        if let Some(oldest_key) = cache
                            .iter()
                            .min_by_key(|(_, v)| v.inserted_at)
                            .map(|(k, _)| k.clone())
                        {
                            cache.remove(&oldest_key);
                        }
                    }
                }
                cache.insert(
                    ck,
                    CachedBrowseEntry {
                        source_key: key,
                        inserted_at: Instant::now(),
                        payload: serialized.clone(),
                    },
                );
            }
        }
        Ok(serialized)
    }

    pub fn match_work_references(
        &self,
        catalog_json: String,
        query: String,
        domain: String,
        links_only: bool,
    ) -> Vec<FfiWorkReference> {
        match_work_references(&catalog_json, &query, &domain, links_only)
            .into_iter()
            .map(|r| FfiWorkReference {
                source_key: r.source_key,
                work_id: r.work_id,
                matched_by: r.matched_by,
            })
            .collect()
    }

    pub fn get_default_block_presets(&self) -> String {
        serde_json::to_string(&default_block_presets()).unwrap_or_else(|_| "[]".into())
    }

    pub fn get_block_rules(&self) -> Result<String, AuroraCoreError> {
        match self
            .db
            .get_block_rules()
            .map_err(|e| AuroraCoreError::Storage { msg: e.to_string() })?
        {
            Some(raw) => Ok(raw),
            None => Ok(serde_json::to_string(&BlockConfig {
                presets: default_block_presets(),
                ..Default::default()
            })
            .unwrap_or_else(|_| "{}".into())),
        }
    }

    pub fn save_block_rules(&self, config_json: String) -> Result<(), AuroraCoreError> {
        let cfg: BlockConfig = serde_json::from_str(&config_json)
            .map_err(|e| AuroraCoreError::Config { msg: e.to_string() })?;
        let compiled = ContentFilter::compile(&cfg);
        self.db
            .save_block_rules(&config_json)
            .map_err(|e| AuroraCoreError::Storage { msg: e.to_string() })?;
        *self
            .active_filter
            .lock()
            .map_err(|_| AuroraCoreError::Storage { msg: "lock".into() })? = compiled;
        Ok(())
    }

    /// Evaluates a JSON array of work metadata objects against active block rules.
    /// Returns `{ "blockedIds": [...], "blockedCount": N }`.
    pub fn filter_works_json(&self, works_json: String) -> Result<String, AuroraCoreError> {
        let works: Vec<WorkMetadata> = serde_json::from_str(&works_json)
            .map_err(|e| AuroraCoreError::Config { msg: e.to_string() })?;
        let filter = self
            .active_filter
            .lock()
            .map_err(|_| AuroraCoreError::Storage { msg: "lock".into() })?;
        if filter.is_empty() {
            return Ok(json!({"blockedIds": [], "blockedCount": 0}).to_string());
        }
        let mut blocked_ids = Vec::new();
        for w in &works {
            if filter.evaluate(w).blocked {
                blocked_ids.push(w.id.clone());
            }
        }
        let count = blocked_ids.len();
        Ok(json!({"blockedIds": blocked_ids, "blockedCount": count}).to_string())
    }

    pub fn record_search_history(
        &self,
        bucket: String,
        keyword: String,
    ) -> Result<(), AuroraCoreError> {
        self.db
            .record_search_history(&bucket, &keyword, 30)
            .map_err(|e| AuroraCoreError::Storage { msg: e.to_string() })
    }

    pub fn get_search_history(&self, bucket: String, limit: u32) -> Result<Vec<String>, AuroraCoreError> {
        self.db
            .get_search_history(&bucket, limit.clamp(1, 50) as usize)
            .map_err(|e| AuroraCoreError::Storage { msg: e.to_string() })
    }

    pub fn clear_search_history(&self, bucket: String) -> Result<(), AuroraCoreError> {
        self.db
            .clear_search_history(&bucket)
            .map_err(|e| AuroraCoreError::Storage { msg: e.to_string() })
    }

    pub fn get_aggregate_excluded(&self) -> Vec<String> {
        self.db
            .get_flag("aggregate_excluded_json")
            .ok()
            .flatten()
            .and_then(|s| serde_json::from_str::<Vec<String>>(&s).ok())
            .unwrap_or_default()
    }

    pub fn set_aggregate_excluded(&self, keys: Vec<String>) -> Result<(), AuroraCoreError> {
        let raw = serde_json::to_string(&keys)
            .map_err(|e| AuroraCoreError::Config { msg: e.to_string() })?;
        self.db
            .set_flag("aggregate_excluded_json", &raw)
            .map_err(|e| AuroraCoreError::Storage { msg: e.to_string() })
    }

    // ---- Phase 2–4: Multi-Channel Bundled Seeding ----

    pub fn load_bundled_channel(
        &self,
        channel: String,
        index_json: String,
        loader: Arc<dyn BundledAssetLoader>,
    ) -> Result<u32, AuroraCoreError> {
        let count = self
            .hub
            .seed_bundled_channel(&channel, &index_json, |name| loader.load_asset(name.to_owned()))
            .map_err(map_hub_err)?;
        self.invalidate_all_plugin_caches();
        Ok(count as u32)
    }

    // ---- Phase 2: Subscriptions & Series Tracking ----

    pub fn upsert_subscription(
        &self,
        source: String,
        dimension: String,
        target: String,
        label: String,
        notify: bool,
    ) -> Result<String, AuroraCoreError> {
        self.db
            .upsert_subscription(&source, &dimension, &target, &label, notify)
            .map_err(|e| AuroraCoreError::Storage { msg: e.to_string() })
    }

    pub fn list_subscriptions_json(&self) -> Result<String, AuroraCoreError> {
        let rows = self
            .db
            .list_subscriptions()
            .map_err(|e| AuroraCoreError::Storage { msg: e.to_string() })?;
        serde_json::to_string(&rows).map_err(|e| AuroraCoreError::Storage { msg: e.to_string() })
    }

    pub fn set_subscription_flags(
        &self,
        identity: String,
        enabled: bool,
        notify: bool,
    ) -> Result<(), AuroraCoreError> {
        self.db
            .set_subscription_flags(&identity, enabled, notify)
            .map_err(|e| AuroraCoreError::Storage { msg: e.to_string() })
    }

    pub fn delete_subscription(&self, identity: String) -> Result<(), AuroraCoreError> {
        self.db
            .delete_subscription(&identity)
            .map_err(|e| AuroraCoreError::Storage { msg: e.to_string() })
    }

    pub fn run_due_subscriptions_json(
        &self,
        force_all: bool,
        interval_minutes: u32,
        worker_id: String,
    ) -> Result<String, AuroraCoreError> {
        let interval_ms = (interval_minutes.clamp(15, 1_440) as i64) * 60_000;
        let summary = self
            .hub
            .run_due_subscriptions(force_all, interval_ms, &worker_id)
            .map_err(map_hub_err)?;
        serde_json::to_string(&summary).map_err(|e| AuroraCoreError::Plugin { msg: e.to_string() })
    }

    pub fn list_subscription_events_json(
        &self,
        unread_only: bool,
        limit: u32,
        before_ms: i64,
    ) -> Result<String, AuroraCoreError> {
        let cursor = if before_ms > 0 { Some(before_ms) } else { None };
        let rows = self
            .db
            .list_subscription_events(unread_only, limit as usize, cursor)
            .map_err(|e| AuroraCoreError::Storage { msg: e.to_string() })?;
        serde_json::to_string(&rows).map_err(|e| AuroraCoreError::Storage { msg: e.to_string() })
    }

    pub fn unread_subscription_count(&self) -> u32 {
        self.db
            .unread_subscription_event_count()
            .unwrap_or(0)
            .max(0) as u32
    }

    pub fn mark_subscription_event_read(&self, event_key: String) -> Result<(), AuroraCoreError> {
        self.db
            .mark_subscription_event_read(&event_key)
            .map_err(|e| AuroraCoreError::Storage { msg: e.to_string() })
    }

    pub fn mark_all_subscription_events_read(&self) -> Result<(), AuroraCoreError> {
        self.db
            .mark_all_subscription_events_read()
            .map_err(|e| AuroraCoreError::Storage { msg: e.to_string() })
    }

    pub fn pop_undelivered_notifications_json(&self, limit: u32) -> Result<String, AuroraCoreError> {
        let rows = self
            .db
            .pop_undelivered_notifications(limit as usize)
            .map_err(|e| AuroraCoreError::Storage { msg: e.to_string() })?;
        serde_json::to_string(&rows).map_err(|e| AuroraCoreError::Storage { msg: e.to_string() })
    }

    #[allow(clippy::too_many_arguments)]
    pub fn upsert_library_track(
        &self,
        source_key: String,
        work_id: String,
        title: String,
        cover_url: String,
        media_kind: String,
        known_chapter_count: i64,
        latest_chapter_id: String,
        latest_chapter_title: String,
        auto_cache: bool,
    ) -> Result<String, AuroraCoreError> {
        self.db
            .upsert_library_track(
                &source_key,
                &work_id,
                &title,
                &cover_url,
                &media_kind,
                known_chapter_count,
                &latest_chapter_id,
                &latest_chapter_title,
                auto_cache,
            )
            .map_err(|e| AuroraCoreError::Storage { msg: e.to_string() })
    }

    pub fn list_library_tracks_json(&self) -> Result<String, AuroraCoreError> {
        let rows = self
            .db
            .list_library_tracks()
            .map_err(|e| AuroraCoreError::Storage { msg: e.to_string() })?;
        serde_json::to_string(&rows).map_err(|e| AuroraCoreError::Storage { msg: e.to_string() })
    }

    pub fn remove_library_track(&self, track_key: String) -> Result<(), AuroraCoreError> {
        self.db
            .remove_library_track(&track_key)
            .map_err(|e| AuroraCoreError::Storage { msg: e.to_string() })
    }

    pub fn mark_library_track_read(&self, track_key: String) -> Result<(), AuroraCoreError> {
        self.db
            .mark_library_track_read(&track_key)
            .map_err(|e| AuroraCoreError::Storage { msg: e.to_string() })
    }

    pub fn set_library_track_auto_cache(
        &self,
        track_key: String,
        auto_cache: bool,
    ) -> Result<(), AuroraCoreError> {
        self.db
            .set_library_track_auto_cache(&track_key, auto_cache)
            .map_err(|e| AuroraCoreError::Storage { msg: e.to_string() })
    }

    pub fn update_library_track_chapters(
        &self,
        track_key: String,
        new_count: i64,
        latest_chapter_id: String,
        latest_chapter_title: String,
    ) -> Result<i64, AuroraCoreError> {
        self.db
            .update_library_track_chapters(&track_key, new_count, &latest_chapter_id, &latest_chapter_title)
            .map_err(|e| AuroraCoreError::Storage { msg: e.to_string() })
    }

    // ---- Phase 2: Multi-Engine Reverse Image Search ----

    pub fn run_reverse_search_all_json(
        &self,
        image_base64: String,
        mime_type: String,
    ) -> Result<String, AuroraCoreError> {
        let rows = self
            .hub
            .run_reverse_search_all(&image_base64, &mime_type)
            .map_err(map_hub_err)?;
        serde_json::to_string(&rows).map_err(|e| AuroraCoreError::Plugin { msg: e.to_string() })
    }

    // ---- Phase 3: Live HLS Rolling Recorder Playlist Parser ----

    pub fn parse_hls_media_playlist_json(
        &self,
        base_url: String,
        m3u8_text: String,
    ) -> Result<String, AuroraCoreError> {
        let parsed = parse_hls_media_playlist(&base_url, &m3u8_text)
            .map_err(|msg| AuroraCoreError::Config { msg })?;
        serde_json::to_string(&parsed).map_err(|e| AuroraCoreError::Config { msg: e.to_string() })
    }

    // ---- Phase 4: Voice/ASMR Timed Subtitles (LRC/VTT/SRT) ----

    pub fn parse_timed_lyrics_json(&self, raw_text: String) -> String {
        let cues = parse_timed_lyrics(&raw_text);
        serde_json::to_string(&cues).unwrap_or_else(|_| "[]".into())
    }

    // ---- Phase 4: Novels (Progress & Bookmarks) ----

    #[allow(clippy::too_many_arguments)]
    pub fn save_novel_progress(
        &self,
        source_key: String,
        work_id: String,
        title: String,
        chapter_id: String,
        chapter_title: String,
        chapter_index: i64,
        char_offset: i64,
    ) -> Result<(), AuroraCoreError> {
        self.db
            .save_novel_progress(
                &source_key,
                &work_id,
                &title,
                &chapter_id,
                &chapter_title,
                chapter_index,
                char_offset,
            )
            .map_err(|e| AuroraCoreError::Storage { msg: e.to_string() })
    }

    pub fn list_recent_novels_json(&self, limit: u32) -> Result<String, AuroraCoreError> {
        let rows = self
            .db
            .list_recent_novels(limit as usize)
            .map_err(|e| AuroraCoreError::Storage { msg: e.to_string() })?;
        serde_json::to_string(&rows).map_err(|e| AuroraCoreError::Storage { msg: e.to_string() })
    }

    pub fn add_novel_bookmark(
        &self,
        work_key: String,
        chapter_id: String,
        chapter_title: String,
        char_offset: i64,
        snippet: String,
        note: String,
    ) -> Result<String, AuroraCoreError> {
        let ts = now_ms_pub();
        let bookmark_id = format!("{work_key}:{chapter_id}:{char_offset}:{ts}");
        self.db
            .add_novel_bookmark(&NovelBookmarkRow {
                bookmark_id: bookmark_id.clone(),
                work_key,
                chapter_id,
                chapter_title,
                char_offset,
                snippet,
                note,
                created_at: ts,
            })
            .map_err(|e| AuroraCoreError::Storage { msg: e.to_string() })?;
        Ok(bookmark_id)
    }

    pub fn list_novel_bookmarks_json(&self, work_key: Option<String>) -> Result<String, AuroraCoreError> {
        let rows = self
            .db
            .list_novel_bookmarks(work_key.as_deref())
            .map_err(|e| AuroraCoreError::Storage { msg: e.to_string() })?;
        serde_json::to_string(&rows).map_err(|e| AuroraCoreError::Storage { msg: e.to_string() })
    }

    pub fn delete_novel_bookmark(&self, bookmark_id: String) -> Result<(), AuroraCoreError> {
        self.db
            .delete_novel_bookmark(&bookmark_id)
            .map_err(|e| AuroraCoreError::Storage { msg: e.to_string() })
    }

    // ---- Phase 4: AI Tavern (V2/PNG Character Cards + Worldbook Chat) ----

    pub fn import_tavern_card_bytes(
        &self,
        card_id_hint: String,
        raw_bytes: Vec<u8>,
    ) -> Result<String, AuroraCoreError> {
        let card = parse_tavern_card_bytes(&raw_bytes)
            .map_err(|msg| AuroraCoreError::Config { msg })?;
        let card_id = if card_id_hint.trim().is_empty() {
            format!("card_{}", now_ms_pub())
        } else {
            card_id_hint.trim().to_owned()
        };
        let tags_json = serde_json::to_string(&card.tags).unwrap_or_else(|_| "[]".into());
        let avatar_b64 = card.avatar_b64.clone();
        let card_json = serde_json::to_string(&card)
            .map_err(|e| AuroraCoreError::Config { msg: e.to_string() })?;
        self.db
            .upsert_tavern_card(&TavernCardRow {
                card_id: card_id.clone(),
                name: card.name.clone(),
                creator: card.creator.clone(),
                tags_json,
                avatar_b64,
                card_json: card_json.clone(),
                updated_at: now_ms_pub(),
            })
            .map_err(|e| AuroraCoreError::Storage { msg: e.to_string() })?;
        Ok(json!({ "cardId": card_id, "card": card }).to_string())
    }

    pub fn list_tavern_cards_json(&self) -> Result<String, AuroraCoreError> {
        let rows = self
            .db
            .list_tavern_cards()
            .map_err(|e| AuroraCoreError::Storage { msg: e.to_string() })?;
        serde_json::to_string(&rows).map_err(|e| AuroraCoreError::Storage { msg: e.to_string() })
    }

    pub fn delete_tavern_card(&self, card_id: String) -> Result<(), AuroraCoreError> {
        self.db
            .delete_tavern_card(&card_id)
            .map_err(|e| AuroraCoreError::Storage { msg: e.to_string() })
    }

    pub fn save_tavern_session(
        &self,
        session_id: String,
        card_id: String,
        title: String,
        user_name: String,
        messages_json: String,
    ) -> Result<(), AuroraCoreError> {
        self.db
            .upsert_tavern_session(&TavernSessionRow {
                session_id,
                card_id,
                title,
                user_name,
                messages_json,
                updated_at: now_ms_pub(),
            })
            .map_err(|e| AuroraCoreError::Storage { msg: e.to_string() })
    }

    pub fn list_tavern_sessions_json(&self, card_id: Option<String>) -> Result<String, AuroraCoreError> {
        let rows = self
            .db
            .list_tavern_sessions(card_id.as_deref())
            .map_err(|e| AuroraCoreError::Storage { msg: e.to_string() })?;
        serde_json::to_string(&rows).map_err(|e| AuroraCoreError::Storage { msg: e.to_string() })
    }

    pub fn delete_tavern_session(&self, session_id: String) -> Result<(), AuroraCoreError> {
        self.db
            .delete_tavern_session(&session_id)
            .map_err(|e| AuroraCoreError::Storage { msg: e.to_string() })
    }

    pub fn build_tavern_prompt_json(
        &self,
        card_json: String,
        history_json: String,
        user_name: String,
        max_context_chars: u32,
    ) -> Result<String, AuroraCoreError> {
        build_tavern_messages(&card_json, &history_json, &user_name, max_context_chars as usize)
            .map_err(|msg| AuroraCoreError::Config { msg })
    }

    // ---- Phase 4: Download Concurrency (3-Tier), CBZ & `.ngbak` Encrypted Backup ----

    pub fn get_download_concurrency_json(&self) -> String {
        self.db
            .get_flag("download_concurrency_json")
            .ok()
            .flatten()
            .unwrap_or_else(|| {
                json!({
                    "maxActiveSites": 3,
                    "maxTasksPerSite": 2,
                    "maxPagesPerComic": 4
                })
                .to_string()
            })
    }

    pub fn set_download_concurrency(
        &self,
        max_active_sites: u32,
        max_tasks_per_site: u32,
        max_pages_per_comic: u32,
    ) -> Result<(), AuroraCoreError> {
        let raw = json!({
            "maxActiveSites": max_active_sites.clamp(1, 8),
            "maxTasksPerSite": max_tasks_per_site.clamp(1, 8),
            "maxPagesPerComic": max_pages_per_comic.clamp(1, 8),
        })
        .to_string();
        self.db
            .set_flag("download_concurrency_json", &raw)
            .map_err(|e| AuroraCoreError::Storage { msg: e.to_string() })
    }

    pub fn export_cbz_from_files(
        &self,
        page_paths: Vec<String>,
        comic_info_xml: String,
        output_path: String,
    ) -> Result<u64, AuroraCoreError> {
        let mut pages = Vec::with_capacity(page_paths.len());
        for (idx, p) in page_paths.iter().enumerate() {
            let path = Path::new(p);
            let ext = path
                .extension()
                .and_then(|e| e.to_str())
                .unwrap_or("jpg");
            let data = std::fs::read(path)
                .map_err(|e| AuroraCoreError::Storage { msg: e.to_string() })?;
            pages.push((format!("{:04}.{ext}", idx + 1), data));
        }
        export_cbz(&pages, &comic_info_xml, Path::new(&output_path))
            .map_err(|e| AuroraCoreError::Storage { msg: e.to_string() })
    }

    pub fn import_cbz_to_dir(
        &self,
        cbz_path: String,
        dest_dir: String,
    ) -> Result<String, AuroraCoreError> {
        let summary = import_cbz(Path::new(&cbz_path), Path::new(&dest_dir))
            .map_err(|e| AuroraCoreError::Storage { msg: e.to_string() })?;
        serde_json::to_string(&summary).map_err(|e| AuroraCoreError::Storage { msg: e.to_string() })
    }

    pub fn export_ngbak_bytes(
        &self,
        passphrase: String,
        include_cookies: bool,
        host_payload_json: String,
    ) -> Result<Vec<u8>, AuroraCoreError> {
        export_ngbak(&self.db, &passphrase, include_cookies, &host_payload_json)
            .map_err(|e| AuroraCoreError::Storage { msg: e.to_string() })
    }

    pub fn import_ngbak_bytes(
        &self,
        blob: Vec<u8>,
        passphrase: String,
        merge: bool,
    ) -> Result<String, AuroraCoreError> {
        let report = import_ngbak(&self.db, &blob, &passphrase, merge)
            .map_err(|e| AuroraCoreError::Storage { msg: e.to_string() })?;
        serde_json::to_string(&report).map_err(|e| AuroraCoreError::Storage { msg: e.to_string() })
    }
}

fn map_hub_err(e: aurora_hub::HubError) -> AuroraCoreError {
    match e {
        aurora_hub::HubError::ShaMismatch => AuroraCoreError::ShaMismatch,
        aurora_hub::HubError::Incompatible => AuroraCoreError::Incompatible,
        aurora_hub::HubError::NotFound(m) => AuroraCoreError::NotFound { msg: m },
        aurora_hub::HubError::Storage(s) => AuroraCoreError::Storage { msg: s.to_string() },
        aurora_hub::HubError::Network(n) => AuroraCoreError::Network { msg: n },
        aurora_hub::HubError::Validation(v) => AuroraCoreError::Config { msg: v },
        aurora_hub::HubError::Runtime(r) => AuroraCoreError::Plugin { msg: r },
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::time::{SystemTime, UNIX_EPOCH};

    struct MemLoader(&'static str, &'static [u8]);

    impl BundledAssetLoader for MemLoader {
        fn load_asset(&self, name: String) -> Option<Vec<u8>> {
            if name == self.0 {
                Some(self.1.to_vec())
            } else {
                None
            }
        }
    }

    #[test]
    fn browse_plugin_cache_miss_and_hit_do_not_deadlock() {
        let nanos = SystemTime::now()
            .duration_since(UNIX_EPOCH)
            .unwrap()
            .as_nanos();
        let dir = std::env::temp_dir().join(format!("aurora_ffi_browse_test_{nanos}"));
        std::fs::create_dir_all(&dir).unwrap();
        let engine = AuroraCoreEngine::open(
            dir.to_string_lossy().into_owned(),
            vec![7u8; 32],
            "2.22.3".into(),
        )
        .unwrap();

        let script: &'static [u8] = br#"
(function () {
  Aurora.register({
    key: "demo_test",
    name: "Demo Test",
    version: "1.0.0",
    apiVersion: 1,
    minAppVersion: "2.20.0",
    type: "comic",
    category: "comic",
    domains: ["example.com"],
    defaultFeed: "latest",
    feeds: [{ key: "latest", label: "Latest" }],
    async feed(key, opts) {
      var page = (opts && opts.page) || 1;
      return { items: [{ id: "1", title: "Item " + page }], page: page, hasNext: false };
    },
  });
})();
"#;
        let index = json!({
            "name": "test",
            "apiVersion": 1,
            "channel": "sources",
            "sources": [{
                "key": "demo_test",
                "file": "demo_test.js",
                "version": "1.0.0"
            }]
        })
        .to_string();
        let seeded = engine
            .load_bundled_plugins(index, Arc::new(MemLoader("demo_test.js", script)))
            .unwrap();
        assert_eq!(seeded, 1);

        // First call is a plugin_meta_cache miss and browse_cache miss (previously self-deadlocked).
        let first = engine
            .browse_plugin("demo_test".into(), "feed".into(), r#"["latest",{"page":1}]"#.into())
            .unwrap();
        let v1: Value = serde_json::from_str(&first).unwrap();
        assert_eq!(v1["ok"], true);
        assert_eq!(v1["value"]["items"][0]["id"], "1");

        // Second call hits both caches cleanly.
        let second = engine
            .browse_plugin("demo_test".into(), "feed".into(), r#"["latest",{"page":1}]"#.into())
            .unwrap();
        assert_eq!(first, second);

        // Invalidate and confirm re-load from DB does not deadlock either.
        engine.invalidate_plugin_cache("demo_test");
        let third = engine
            .browse_plugin("demo_test".into(), "feed".into(), r#"["latest",{"page":2}]"#.into())
            .unwrap();
        let v3: Value = serde_json::from_str(&third).unwrap();
        assert_eq!(v3["value"]["items"][0]["title"], "Item 2");

        let _ = std::fs::remove_dir_all(&dir);
    }
}
