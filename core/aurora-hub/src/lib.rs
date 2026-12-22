pub mod subscriptions;
pub use subscriptions::{AutoCacheTarget, ReverseSearchEngineResult, SubscriptionRunSummary};

use aurora_domain::{contract, is_compatible, is_valid_plugin_key, SemVer};
use aurora_net::{is_public_https_url, AuroraTransport};
use aurora_runtime::{InvocationBudget, SourceRuntime};
use aurora_storage::{write_journal, clear_journal, AuroraDb, InstallJournal, InstalledPluginRow};
use serde::{Deserialize, Serialize};
use serde_json::Value;
use sha2::{Digest, Sha256};
use std::collections::{HashMap, HashSet};
use std::sync::Arc;
use std::time::Duration;
use thiserror::Error;
use tokio_util::sync::CancellationToken;
use url::Url;

#[derive(Debug, Error)]
pub enum HubError {
    #[error("storage error: {0}")]
    Storage(#[from] aurora_storage::StorageError),
    #[error("network error: {0}")]
    Network(String),
    #[error("validation error: {0}")]
    Validation(String),
    #[error("sha256 mismatch")]
    ShaMismatch,
    #[error("incompatible app version")]
    Incompatible,
    #[error("plugin not found: {0}")]
    NotFound(String),
    #[error("runtime error: {0}")]
    Runtime(String),
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct PluginIndexEntry {
    pub key: String,
    pub name: String,
    pub version: String,
    pub api_version: u64,
    pub min_app_version: String,
    #[serde(default)]
    pub max_app_version: Option<String>,
    #[serde(default)]
    pub file: Option<String>,
    #[serde(default)]
    pub url: Option<String>,
    #[serde(default)]
    pub mirror_url: Option<String>,
    pub sha256: String,
    #[serde(default)]
    pub description: String,
    #[serde(default)]
    pub category: String,
    #[serde(default)]
    pub plugin_type: String,
    #[serde(default)]
    pub metadata_only: bool,
    #[serde(default)]
    pub reverse_search_only: bool,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct PluginUpdateCandidate {
    pub key: String,
    pub name: String,
    pub current_version: String,
    pub new_version: String,
    pub sha256: String,
    pub download_urls: Vec<String>,
    pub channel: String,
    pub origin: String,
    pub withdrawn: bool,
    pub compatible: bool,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct PluginPreview {
    pub key: String,
    pub name: String,
    pub version: String,
    pub min_app_version: String,
    pub max_app_version: Option<String>,
    pub sha256: String,
    pub source_url: String,
    pub repository_url: Option<String>,
    pub origin: String,
    pub manifest_json: String,
    pub script: String,
    pub compatible: bool,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct UpdateCheckReport {
    pub candidates: Vec<PluginUpdateCandidate>,
    pub incomplete: bool,
    pub checked_channels: Vec<String>,
}

pub struct PluginHub {
    db: Arc<AuroraDb>,
    transport: Arc<AuroraTransport>,
    app_version: String,
    io: tokio::runtime::Runtime,
}

impl PluginHub {
    pub fn new(
        db: Arc<AuroraDb>,
        transport: Arc<AuroraTransport>,
        app_version: String,
    ) -> Result<Self, HubError> {
        let io = tokio::runtime::Builder::new_multi_thread()
            .worker_threads(2)
            .enable_all()
            .build()
            .map_err(|e| HubError::Runtime(e.to_string()))?;
        Ok(Self {
            db,
            transport,
            app_version,
            io,
        })
    }

    pub fn sha256_hex(bytes: &[u8]) -> String {
        hex::encode(Sha256::digest(bytes))
    }

    pub fn seed_bundled(
        &self,
        index_json: &str,
        load_asset: impl Fn(&str) -> Option<Vec<u8>>,
    ) -> Result<usize, HubError> {
        let doc: Value = serde_json::from_str(index_json)
            .map_err(|e| HubError::Validation(e.to_string()))?;
        if doc["apiVersion"].as_u64() != Some(contract().plugin_protocol.api_version) {
            return Err(HubError::Validation("apiVersion mismatch".into()));
        }
        let rows = doc["sources"]
            .as_array()
            .ok_or_else(|| HubError::Validation("missing sources array".into()))?;
        let mut seeded = 0usize;
        for (idx, row) in rows.iter().enumerate() {
            let key = match row["key"].as_str() {
                Some(k) if is_valid_plugin_key(k) => k,
                _ => continue,
            };
            if self.db.is_withdrawn(key)? {
                continue;
            }
            if let Some(existing) = self.db.get_plugin(key)? {
                if let (Some(new_v), Some(old_v)) = (
                    row["version"].as_str().and_then(SemVer::parse),
                    SemVer::parse(&existing.version),
                ) {
                    if new_v <= old_v {
                        continue;
                    }
                } else {
                    continue;
                }
            }
            let file_name = match row["file"].as_str() {
                Some(f) if !f.is_empty() && !f.contains("..") => f,
                _ => continue,
            };
            let Some(bytes) = load_asset(file_name) else {
                continue;
            };
            let script = String::from_utf8(bytes)
                .map_err(|_| HubError::Validation(format!("{key} is not valid UTF-8")))?;
            let actual_sha = Self::sha256_hex(script.as_bytes());
            if let Some(expected_sha) = row["sha256"].as_str() {
                if !expected_sha.eq_ignore_ascii_case(&actual_sha) {
                    return Err(HubError::ShaMismatch);
                }
            }
            let manifest = SourceRuntime::inspect_script(
                Some(key),
                &script,
                InvocationBudget::new(Duration::from_secs(10)),
            )
            .map_err(|e| HubError::Runtime(e.to_string()))?;
            let version = manifest["version"].as_str().unwrap_or("0.0.1").to_owned();
            let min_app = manifest["minAppVersion"].as_str().unwrap_or("0.0.0").to_owned();
            let max_app = manifest["maxAppVersion"].as_str().map(str::to_owned);
            self.commit_plugin_atomic(
                key,
                "builtin",
                &version,
                &min_app,
                max_app,
                &actual_sha,
                "",
                None,
                idx as i64,
                &manifest,
                &script,
            )?;
            seeded += 1;
        }
        Ok(seeded)
    }

    /// Dual-active 4-channel update checker racing GitHub Raw vs `bananarey.us/plugins/`.
    /// Withdrawal candidates are emitted ONLY when all 4 channels succeed cleanly.
    pub fn check_official_updates(
        &self,
        cancel: &CancellationToken,
    ) -> Result<UpdateCheckReport, HubError> {
        let info = contract();
        let mut official_entries: HashMap<String, (String, PluginIndexEntry)> = HashMap::new();
        let mut seen_keys = HashSet::new();
        let mut checked = Vec::new();
        let mut incomplete = false;

        for channel in &info.channels {
            let (gh_url, mirror_url) = info.channel_urls(channel);
            let allowed = vec!["raw.githubusercontent.com".into(), "bananarey.us".into()];
            let resp = self.io.block_on(self.transport.execute_hedged(
                &format!("hub-{channel}"),
                &[gh_url.clone(), mirror_url.clone()],
                &allowed,
                Duration::from_secs(12),
                Some(1_100),
                cancel,
            ));
            let Ok(resp) = resp else {
                incomplete = true;
                continue;
            };
            if !resp.status.is_success() {
                incomplete = true;
                continue;
            }
            let Ok(doc) = serde_json::from_slice::<Value>(&resp.body) else {
                incomplete = true;
                continue;
            };
            if doc["apiVersion"].as_u64() != Some(info.plugin_protocol.api_version) {
                incomplete = true;
                continue;
            }
            checked.push(channel.clone());
            // tag-translations channel contains dictionaries rather than JS plugins
            if channel == "tag-translations" {
                continue;
            }
            let Some(rows) = doc["sources"].as_array() else {
                incomplete = true;
                continue;
            };
            for row in rows {
                let Some(entry) = parse_index_entry(row) else {
                    incomplete = true;
                    continue;
                };
                if !seen_keys.insert(entry.key.clone()) {
                    official_entries.remove(&entry.key);
                    incomplete = true;
                    continue;
                }
                official_entries.insert(entry.key.clone(), (channel.clone(), entry));
            }
        }

        let installed = self.db.list_plugins()?;
        let mut candidates = Vec::new();
        for row in installed {
            if !matches!(row.origin.as_str(), "builtin" | "official") {
                continue;
            }
            match official_entries.get(&row.key) {
                Some((channel, entry)) => {
                    let cur = SemVer::parse(&row.version);
                    let nxt = SemVer::parse(&entry.version);
                    if let (Some(c), Some(n)) = (cur, nxt) {
                        if n > c {
                            let compat = is_compatible(
                                &self.app_version,
                                &entry.min_app_version,
                                entry.max_app_version.as_deref(),
                            );
                            let mut urls = Vec::new();
                            if let Some(u) = &entry.url {
                                urls.push(u.clone());
                            }
                            if let Some(m) = &entry.mirror_url {
                                urls.push(m.clone());
                            }
                            if urls.is_empty() {
                                if let Some(file) = &entry.file {
                                    let (gh_idx, mirror_idx) = info.channel_urls(channel);
                                    urls.push(gh_idx.replace("index.json", file));
                                    urls.push(mirror_idx.replace("index.json", file));
                                }
                            }
                            candidates.push(PluginUpdateCandidate {
                                key: row.key,
                                name: entry.name.clone(),
                                current_version: row.version,
                                new_version: entry.version.clone(),
                                sha256: entry.sha256.clone(),
                                download_urls: urls,
                                channel: channel.clone(),
                                origin: "official".into(),
                                withdrawn: false,
                                compatible: compat,
                            });
                        }
                    }
                }
                None if !incomplete => {
                    candidates.push(PluginUpdateCandidate {
                        name: row.key.clone(),
                        key: row.key,
                        current_version: row.version,
                        new_version: String::new(),
                        sha256: String::new(),
                        download_urls: Vec::new(),
                        channel: String::new(),
                        origin: "official".into(),
                        withdrawn: true,
                        compatible: true,
                    });
                }
                None => {}
            }
        }
        Ok(UpdateCheckReport {
            candidates,
            incomplete,
            checked_channels: checked,
        })
    }

    pub fn fetch_third_party_repository(
        &self,
        repo_url: &str,
        cancel: &CancellationToken,
    ) -> Result<Vec<PluginIndexEntry>, HubError> {
        let base = Url::parse(repo_url).map_err(|_| HubError::Validation("invalid repo URL".into()))?;
        if !is_public_https_url(&base) {
            return Err(HubError::Validation("repo URL must be public HTTPS".into()));
        }
        let resp = self
            .io
            .block_on(self.transport.execute_hedged(
                "third-party-repo",
                &[base.to_string()],
                &[],
                Duration::from_secs(15),
                None,
                cancel,
            ))
            .map_err(|e| HubError::Network(e.to_string()))?;
        if !resp.status.is_success() {
            return Err(HubError::Network(format!("HTTP {}", resp.status.as_u16())));
        }
        let doc: Value = serde_json::from_slice(&resp.body)
            .map_err(|e| HubError::Validation(e.to_string()))?;
        let rows = doc
            .get("sources")
            .and_then(Value::as_array)
            .or_else(|| doc.as_array())
            .ok_or_else(|| HubError::Validation("repository has no sources list".into()))?;
        let mut out = Vec::new();
        for row in rows.iter().take(512) {
            if let Some(mut entry) = parse_index_entry(row) {
                if entry.url.is_none() {
                    if let Some(file) = &entry.file {
                        if let Ok(joined) = base.join(file) {
                            if is_public_https_url(&joined) {
                                entry.url = Some(joined.to_string());
                            }
                        }
                    }
                }
                if entry.url.is_some() {
                    out.push(entry);
                }
            }
        }
        Ok(out)
    }

    pub fn preview_plugin_bytes(
        &self,
        bytes: &[u8],
        source_url: &str,
        expected_sha256: Option<&str>,
        repository_url: Option<&str>,
        origin: &str,
    ) -> Result<PluginPreview, HubError> {
        let actual_sha = Self::sha256_hex(bytes);
        if let Some(expected) = expected_sha256.filter(|s| !s.is_empty()) {
            if !expected.eq_ignore_ascii_case(&actual_sha) {
                return Err(HubError::ShaMismatch);
            }
        }
        let script = std::str::from_utf8(bytes)
            .map_err(|_| HubError::Validation("plugin script must be UTF-8".into()))?
            .to_owned();
        let manifest = SourceRuntime::inspect_script(
            None,
            &script,
            InvocationBudget::new(Duration::from_secs(10)),
        )
        .map_err(|e| HubError::Runtime(e.to_string()))?;

        let key = manifest["key"]
            .as_str()
            .filter(|k| is_valid_plugin_key(k))
            .ok_or_else(|| HubError::Validation("invalid plugin key".into()))?
            .to_owned();
        let name = manifest["name"].as_str().unwrap_or(&key).to_owned();
        let version = manifest["version"].as_str().unwrap_or("0.0.1").to_owned();
        let min_app = manifest["minAppVersion"].as_str().unwrap_or("0.0.0").to_owned();
        let max_app = manifest["maxAppVersion"].as_str().map(str::to_owned);
        let compatible = is_compatible(&self.app_version, &min_app, max_app.as_deref());
        Ok(PluginPreview {
            key,
            name,
            version,
            min_app_version: min_app,
            max_app_version: max_app,
            sha256: actual_sha,
            source_url: source_url.to_owned(),
            repository_url: repository_url.map(str::to_owned),
            origin: origin.to_owned(),
            manifest_json: manifest.to_string(),
            script,
            compatible,
        })
    }

    pub fn preview_plugin_url(
        &self,
        urls: &[String],
        expected_sha256: Option<&str>,
        repository_url: Option<&str>,
        origin: &str,
        cancel: &CancellationToken,
    ) -> Result<PluginPreview, HubError> {
        let resp = self
            .io
            .block_on(self.transport.execute_hedged(
                "plugin-download",
                urls,
                &[],
                Duration::from_secs(20),
                Some(1_100),
                cancel,
            ))
            .map_err(|e| HubError::Network(e.to_string()))?;
        if !resp.status.is_success() {
            return Err(HubError::Network(format!("HTTP {}", resp.status.as_u16())));
        }
        self.preview_plugin_bytes(
            &resp.body,
            resp.final_url.as_str(),
            expected_sha256,
            repository_url,
            origin,
        )
    }

    pub fn install_preview(&self, preview: &PluginPreview) -> Result<(), HubError> {
        if !preview.compatible {
            return Err(HubError::Incompatible);
        }
        let manifest: Value = serde_json::from_str(&preview.manifest_json)
            .map_err(|e| HubError::Validation(e.to_string()))?;
        let sort_order = self
            .db
            .get_plugin(&preview.key)?
            .map(|r| r.sort_order)
            .unwrap_or_else(|| self.db.list_plugins().map(|l| l.len() as i64).unwrap_or(0));
        self.commit_plugin_atomic(
            &preview.key,
            &preview.origin,
            &preview.version,
            &preview.min_app_version,
            preview.max_app_version.clone(),
            &preview.sha256,
            &preview.source_url,
            preview.repository_url.clone(),
            sort_order,
            &manifest,
            &preview.script,
        )
    }

    pub fn uninstall_plugin(&self, key: &str, mark_withdrawn: bool) -> Result<(), HubError> {
        let script_path = self.db.plugin_script_path(key);
        if script_path.exists() {
            let _ = std::fs::remove_file(script_path);
        }
        self.db.clear_source_cookies(key)?;
        self.db.clear_source_kv(key)?;
        self.db.delete_plugin(key)?;
        if mark_withdrawn {
            self.db.mark_withdrawn(key)?;
        }
        Ok(())
    }

    #[allow(clippy::too_many_arguments)]
    fn commit_plugin_atomic(
        &self,
        key: &str,
        origin: &str,
        version: &str,
        min_app: &str,
        max_app: Option<String>,
        sha256: &str,
        url: &str,
        repository_url: Option<String>,
        sort_order: i64,
        manifest: &Value,
        script: &str,
    ) -> Result<(), HubError> {
        let prev_row = self.db.get_plugin(key)?;
        let script_path = self.db.plugin_script_path(key);
        let prev_script = std::fs::read_to_string(&script_path).ok();
        let prev_settings = self.db.read_source_kv(key, "settings")?;
        let prev_data = self.db.read_source_kv(key, "data")?;

        let journal = InstallJournal {
            key: key.to_owned(),
            previous_row: prev_row.clone(),
            previous_script: prev_script,
            previous_kv_settings: prev_settings,
            previous_kv_data: prev_data,
        };
        write_journal(&self.db, &journal)?;

        let generation = prev_row.as_ref().map(|r| r.install_generation + 1).unwrap_or(1);
        let enabled = prev_row.as_ref().map(|r| r.enabled).unwrap_or(true);
        let write_result = (|| -> Result<(), HubError> {
            std::fs::write(&script_path, script.as_bytes()).map_err(aurora_storage::StorageError::Io)?;
            self.db.upsert_plugin(&InstalledPluginRow {
                key: key.to_owned(),
                origin: origin.to_owned(),
                version: version.to_owned(),
                api_version: contract().plugin_protocol.api_version,
                min_app_version: min_app.to_owned(),
                max_app_version: max_app,
                sha256: sha256.to_owned(),
                url: url.to_owned(),
                repository_url,
                enabled,
                sort_order,
                category_override: prev_row.and_then(|r| r.category_override),
                install_generation: generation,
                manifest_json: manifest.to_string(),
                updated_at: now_ms(),
            })?;
            Ok(())
        })();

        match write_result {
            Ok(()) => {
                clear_journal(&self.db, key)?;
                Ok(())
            }
            Err(e) => {
                let _ = aurora_storage::recover_pending_journals(&self.db);
                Err(e)
            }
        }
    }
}

fn parse_index_entry(row: &Value) -> Option<PluginIndexEntry> {
    let key = row["key"].as_str()?.trim();
    if !is_valid_plugin_key(key) {
        return None;
    }
    let name = row["name"].as_str().unwrap_or(key).trim().to_owned();
    let version = row["version"].as_str()?.trim().to_owned();
    SemVer::parse(&version)?;
    let api_version = row["apiVersion"].as_u64().unwrap_or(1);
    let min_app_version = row["minAppVersion"].as_str()?.trim().to_owned();
    SemVer::parse(&min_app_version)?;
    let sha256 = row["sha256"].as_str().unwrap_or("").trim().to_owned();
    Some(PluginIndexEntry {
        key: key.to_owned(),
        name,
        version,
        api_version,
        min_app_version,
        max_app_version: row["maxAppVersion"].as_str().map(str::to_owned),
        file: row["file"].as_str().map(str::to_owned),
        url: row["url"].as_str().map(str::to_owned),
        mirror_url: row["mirrorUrl"].as_str().map(str::to_owned),
        sha256,
        description: row["description"].as_str().unwrap_or("").to_owned(),
        category: row["category"].as_str().unwrap_or("").to_owned(),
        plugin_type: row["type"].as_str().unwrap_or("").to_owned(),
        metadata_only: row["metadataOnly"].as_bool().unwrap_or(false),
        reverse_search_only: row["reverseSearchOnly"].as_bool().unwrap_or(false),
    })
}

fn now_ms() -> i64 {
    std::time::SystemTime::now()
        .duration_since(std::time::UNIX_EPOCH)
        .map(|d| d.as_millis() as i64)
        .unwrap_or(0)
}

#[cfg(test)]
mod tests {
    use super::*;

    const TEST_SCRIPT: &str = r#"
    Aurora.register({
      key: 'hub_demo', name: 'Hub Demo', version: '1.0.0', minAppVersion: '2.19.0',
      type: 'comic', category: 'doujin', homepage: 'https://example.com',
      feeds: [{ key: 'hot', label: '热门' }],
      async feed() { return { items: [], hasNext: false }; }
    });
    "#;

    #[test]
    fn rejects_sha256_mismatch_and_installs_valid_preview() {
        let dir = tempfile::tempdir().unwrap();
        let db = Arc::new(AuroraDb::open(dir.path(), &[9u8; 32]).unwrap());
        let transport = Arc::new(AuroraTransport::new(Arc::new(aurora_net::SourceHealthRegistry::new(Some(db.clone())))));
        let hub = PluginHub::new(db.clone(), transport, "2.20.0".into()).unwrap();

        let bad = hub.preview_plugin_bytes(TEST_SCRIPT.as_bytes(), "", Some(&"0".repeat(64)), None, "official");
        assert!(matches!(bad, Err(HubError::ShaMismatch)));

        let sha = PluginHub::sha256_hex(TEST_SCRIPT.as_bytes());
        let ok = hub.preview_plugin_bytes(TEST_SCRIPT.as_bytes(), "", Some(&sha), None, "official").unwrap();
        assert!(ok.compatible);
        hub.install_preview(&ok).unwrap();
        let installed = db.get_plugin("hub_demo").unwrap().unwrap();
        assert_eq!(installed.version, "1.0.0");
        assert_eq!(installed.sha256, sha);
    }

    #[test]
    fn seeds_bundled_plugin_and_rejects_incompatible_app_version() {
        let dir = tempfile::tempdir().unwrap();
        let db = Arc::new(AuroraDb::open(dir.path(), &[5u8; 32]).unwrap());
        let transport = Arc::new(AuroraTransport::new(Arc::new(aurora_net::SourceHealthRegistry::new(Some(db.clone())))));
        let hub = PluginHub::new(db.clone(), transport, "2.18.0".into()).unwrap();
        let sha = PluginHub::sha256_hex(TEST_SCRIPT.as_bytes());
        let index = serde_json::json!({
            "apiVersion": 1,
            "sources": [{
                "key": "hub_demo", "name": "Hub Demo", "version": "1.0.0",
                "minAppVersion": "2.19.0", "file": "hub_demo.js", "sha256": sha
            }]
        }).to_string();
        assert_eq!(hub.seed_bundled(&index, |name| if name == "hub_demo.js" { Some(TEST_SCRIPT.as_bytes().to_vec()) } else { None }).unwrap(), 1);
        let prev = hub.preview_plugin_bytes(TEST_SCRIPT.as_bytes(), "", Some(&sha), None, "url").unwrap();
        assert!(!prev.compatible);
        assert!(matches!(hub.install_preview(&prev), Err(HubError::Incompatible)));
    }
}
