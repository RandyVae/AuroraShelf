use aurora_domain::{
    contract_json, default_block_presets, match_work_references, BlockConfig, ContentFilter,
    TagDictionary, WorkMetadata,
};
use aurora_hub::{PluginHub, PluginPreview};
use aurora_net::{validate_site_headers, AuroraTransport, SiteCookieJar, SourceHealthRegistry};
use aurora_runtime::{InvocationBudget, LiveHostCapabilities, SourceRuntime};
use aurora_storage::AuroraDb;
use serde_json::{json, Value};
use std::collections::HashMap;
use std::rc::Rc;
use std::sync::{Arc, Mutex};
use std::time::Duration;
use tokio_util::sync::CancellationToken;
use url::Url;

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
        }))
    }

    pub fn contract_spec(&self) -> String {
        contract_json().to_owned()
    }

    pub fn set_network_proxy(&self, proxy_url: Option<String>) -> Result<(), AuroraCoreError> {
        self.transport
            .set_proxy(proxy_url.as_deref())
            .map_err(|e| AuroraCoreError::Config { msg: e.to_string() })?;
        let val = proxy_url.unwrap_or_default();
        self.db
            .set_flag("proxy_url", &val)
            .map_err(|e| AuroraCoreError::Storage { msg: e.to_string() })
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
        self.db
            .set_plugin_enabled(&key, enabled)
            .map_err(|e| AuroraCoreError::Storage { msg: e.to_string() })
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
            .map_err(|e| AuroraCoreError::Storage { msg: e.to_string() })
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
        let jar = SiteCookieJar::open(key, Some(self.db.clone()));
        jar.import_cookie_header(&url, &cookie_header, &domains);
        Ok(())
    }

    pub fn clear_site_cookies(&self, key: String) -> Result<(), AuroraCoreError> {
        self.db
            .clear_source_cookies(&key)
            .map_err(|e| AuroraCoreError::Storage { msg: e.to_string() })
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
        self.hub.install_preview(&preview).map_err(map_hub_err)
    }

    pub fn uninstall_plugin(
        &self,
        key: String,
        mark_withdrawn: bool,
    ) -> Result<(), AuroraCoreError> {
        self.hub
            .uninstall_plugin(&key, mark_withdrawn)
            .map_err(map_hub_err)
    }

    pub fn browse_plugin(
        &self,
        key: String,
        method: String,
        args_json: String,
    ) -> Result<String, AuroraCoreError> {
        let row = self
            .db
            .get_plugin(&key)
            .map_err(|e| AuroraCoreError::Storage { msg: e.to_string() })?
            .ok_or_else(|| AuroraCoreError::NotFound { msg: key.clone() })?;
        if !row.enabled {
            return Err(AuroraCoreError::Plugin {
                msg: format!("Plugin {key} is disabled"),
            });
        }
        let script_path = self.db.plugin_script_path(&key);
        let script = std::fs::read_to_string(&script_path)
            .map_err(|e| AuroraCoreError::Storage { msg: e.to_string() })?;
        let manifest: Value = serde_json::from_str(&row.manifest_json)
            .map_err(|e| AuroraCoreError::Plugin { msg: e.to_string() })?;
        let domains: Vec<String> = manifest["domains"]
            .as_array()
            .into_iter()
            .flatten()
            .filter_map(Value::as_str)
            .map(str::to_owned)
            .collect();
        let args: Vec<Value> = serde_json::from_str(&args_json)
            .map_err(|e| AuroraCoreError::Config { msg: e.to_string() })?;

        let caps = LiveHostCapabilities::open(
            key.clone(),
            domains,
            self.transport.clone(),
            self.db.clone(),
        )
        .map_err(|e| AuroraCoreError::Plugin { msg: e.to_string() })?;
        let settings = caps.sanitized_settings();
        let rt = SourceRuntime::open(
            &key,
            &script,
            &settings,
            Rc::new(caps),
            InvocationBudget::new(Duration::from_secs(30)),
        )
        .map_err(|e| AuroraCoreError::Plugin { msg: e.to_string() })?;
        let out = rt
            .invoke(&method, &args, InvocationBudget::new(Duration::from_secs(30)))
            .map_err(|e| AuroraCoreError::Plugin { msg: e.to_string() })?;
        Ok(out.to_string())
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
