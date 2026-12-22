use crate::{HubError, PluginHub};
use aurora_net::AuroraTransport;
use aurora_runtime::{InvocationBudget, LiveHostCapabilities, SourceRuntime};
use aurora_storage::{now_ms_pub, AuroraDb, SubscriptionCheckItem};
use serde::{Deserialize, Serialize};
use serde_json::{json, Value};
use std::rc::Rc;
use std::sync::Arc;
use std::time::Duration;

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct SubscriptionRunSummary {
    pub checked_subscriptions: usize,
    pub new_events: usize,
    pub failed_subscriptions: usize,
    pub checked_tracks: usize,
    pub updated_tracks: usize,
    pub auto_cache_targets: Vec<AutoCacheTarget>,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct AutoCacheTarget {
    pub source_key: String,
    pub work_id: String,
    pub chapter_id: String,
    pub chapter_title: String,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct ReverseSearchEngineResult {
    pub source_key: String,
    pub source_name: String,
    pub items: Value,
    pub error: Option<String>,
}

fn open_plugin_runtime(
    db: &Arc<AuroraDb>,
    transport: &Arc<AuroraTransport>,
    key: &str,
) -> Result<(SourceRuntime, Value), HubError> {
    let row = db
        .get_plugin(key)?
        .ok_or_else(|| HubError::NotFound(key.to_owned()))?;
    if !row.enabled {
        return Err(HubError::Validation(format!("Plugin {key} is disabled")));
    }
    let script = std::fs::read_to_string(db.plugin_script_path(key))
        .map_err(aurora_storage::StorageError::Io)?;
    let manifest: Value =
        serde_json::from_str(&row.manifest_json).map_err(|e| HubError::Validation(e.to_string()))?;
    let mut domains: Vec<String> = manifest["domains"]
        .as_array()
        .into_iter()
        .flatten()
        .filter_map(Value::as_str)
        .map(str::to_owned)
        .collect();
    if let Ok(Some(raw_settings)) = db.read_source_kv(key, "settings") {
        if let Ok(sv) = serde_json::from_str::<Value>(&raw_settings) {
            if let Some(server_url) = sv["serverUrl"].as_str() {
                if let Ok(parsed) = url::Url::parse(server_url.trim()) {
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
    let caps = LiveHostCapabilities::open(key.to_owned(), domains, transport.clone(), db.clone())
        .map_err(|e| HubError::Runtime(e.to_string()))?;
    let settings = caps.sanitized_settings();
    let rt = SourceRuntime::open(
        key,
        &script,
        &settings,
        Rc::new(caps),
        InvocationBudget::new(Duration::from_secs(25)),
    )
    .map_err(|e| HubError::Runtime(e.to_string()))?;
    Ok((rt, manifest))
}

impl PluginHub {
    /// Seeds bundled scripts for any plugin channel (`sources`, `metadata`, `reverse-search`).
    pub fn seed_bundled_channel(
        &self,
        _channel: &str,
        index_json: &str,
        load_asset: impl Fn(&str) -> Option<Vec<u8>>,
    ) -> Result<usize, HubError> {
        self.seed_bundled(index_json, load_asset)
    }

    /// Executes due plugin subscription checks using SQLite leases + exponential backoff,
    /// and reconciles tracked multi-chapter works in `library_tracks`.
    pub fn run_due_subscriptions(
        &self,
        force_all: bool,
        interval_ms: i64,
        owner: &str,
    ) -> Result<SubscriptionRunSummary, HubError> {
        let now = now_ms_pub();
        let subs = self.db.list_subscriptions()?;
        let mut checked_subscriptions = 0usize;
        let mut new_events = 0usize;
        let mut failed_subscriptions = 0usize;

        for sub in subs {
            if !sub.enabled {
                continue;
            }
            if !force_all && sub.next_due > now {
                continue;
            }
            if !self
                .db
                .try_acquire_subscription_lease(&sub.identity, owner, now, 5 * 60_000)?
            {
                continue;
            }
            checked_subscriptions += 1;
            let spec = json!({
                "source": sub.source,
                "dimension": sub.dimension,
                "target": sub.target,
                "label": sub.label,
            });
            let result = (|| -> Result<Vec<SubscriptionCheckItem>, HubError> {
                let (rt, manifest) = open_plugin_runtime(&self.db, &self.transport, &sub.source)?;
                let has_sub_updates = manifest["capabilities"]["subscriptionUpdates"]
                    .as_bool()
                    .unwrap_or(false);
                let out = if has_sub_updates {
                    rt.invoke(
                        "updateSubscriptions.check",
                        &[spec, json!({ "cursor": "" })],
                        InvocationBudget::new(Duration::from_secs(25)),
                    )
                } else {
                    rt.invoke(
                        "search",
                        &[json!({ "keyword": sub.target, "page": 1 })],
                        InvocationBudget::new(Duration::from_secs(25)),
                    )
                }
                .map_err(|e| HubError::Runtime(e.to_string()))?;
                if out["ok"].as_bool() == Some(false) {
                    let code = out["error"]["code"].as_str().unwrap_or("PLUGIN");
                    return Err(HubError::Runtime(code.to_owned()));
                }
                let raw_items = out["value"]["items"].as_array().cloned().unwrap_or_default();
                let items = raw_items
                    .into_iter()
                    .take(60)
                    .filter_map(|it| {
                        let cid = it["id"].as_str().or_else(|| it["workId"].as_str())?.trim();
                        if cid.is_empty() {
                            return None;
                        }
                        let title = it["title"].as_str().unwrap_or(cid).trim().to_owned();
                        let wid = it["workId"].as_str().unwrap_or(cid);
                        Some(SubscriptionCheckItem {
                            content_id: cid.to_owned(),
                            title,
                            route: format!("plugin:{}:{}", sub.source, wid),
                        })
                    })
                    .collect();
                Ok(items)
            })();

            match result {
                Ok(items) => {
                    let added = self.db.record_subscription_check_success(
                        &sub.identity,
                        &sub.source,
                        sub.notify,
                        &items,
                        interval_ms,
                    )?;
                    new_events += added;
                }
                Err(err) => {
                    failed_subscriptions += 1;
                    let code = err.to_string();
                    let _ = self.db.record_subscription_check_failure(&sub.identity, &code);
                }
            }
        }

        // Check tracked series (plugin sources only; native comic tracks are reconciled by host apps).
        let tracks = self.db.list_library_tracks()?;
        let mut checked_tracks = 0usize;
        let mut updated_tracks = 0usize;
        let mut auto_cache_targets = Vec::new();
        for track in tracks {
            if track.source_key.starts_with("native:") {
                continue;
            }
            if !force_all && now - track.last_checked_ms < interval_ms {
                continue;
            }
            checked_tracks += 1;
            if let Ok((rt, _)) = open_plugin_runtime(&self.db, &self.transport, &track.source_key) {
                if let Ok(out) = rt.invoke(
                    "detail",
                    &[json!(track.work_id)],
                    InvocationBudget::new(Duration::from_secs(20)),
                ) {
                    if out["ok"].as_bool() != Some(false) {
                        let chapters = out["value"]["chapters"].as_array().cloned().unwrap_or_default();
                        if !chapters.is_empty() {
                            let last = chapters.last().unwrap();
                            let last_id = last["id"].as_str().unwrap_or("").to_owned();
                            let last_title = last["title"].as_str().unwrap_or(&last_id).to_owned();
                            if let Ok(delta) = self.db.update_library_track_chapters(
                                &track.track_key,
                                chapters.len() as i64,
                                &last_id,
                                &last_title,
                            ) {
                                if delta > 0 {
                                    updated_tracks += 1;
                                    if track.auto_cache && !last_id.is_empty() {
                                        auto_cache_targets.push(AutoCacheTarget {
                                            source_key: track.source_key.clone(),
                                            work_id: track.work_id.clone(),
                                            chapter_id: last_id,
                                            chapter_title: last_title,
                                        });
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }

        Ok(SubscriptionRunSummary {
            checked_subscriptions,
            new_events,
            failed_subscriptions,
            checked_tracks,
            updated_tracks,
            auto_cache_targets,
        })
    }

    /// Runs all enabled `reverseSearch` plugins sequentially/bounded with an EXIF-stripped Base64 image.
    pub fn run_reverse_search_all(
        &self,
        image_base64: &str,
        mime_type: &str,
    ) -> Result<Vec<ReverseSearchEngineResult>, HubError> {
        let plugins = self.db.list_plugins()?;
        let mut results = Vec::new();
        let payload = json!({
            "base64": image_base64,
            "mimeType": mime_type,
        });
        for row in plugins {
            if !row.enabled {
                continue;
            }
            let manifest: Value = match serde_json::from_str(&row.manifest_json) {
                Ok(v) => v,
                Err(_) => continue,
            };
            if manifest["capabilities"]["reverseSearch"].as_bool() != Some(true) {
                continue;
            }
            let name = manifest["name"].as_str().unwrap_or(&row.key).to_owned();
            match open_plugin_runtime(&self.db, &self.transport, &row.key).and_then(|(rt, _)| {
                rt.invoke(
                    "reverseSearch",
                    &[payload.clone()],
                    InvocationBudget::new(Duration::from_secs(20)),
                )
                .map_err(|e| HubError::Runtime(e.to_string()))
            }) {
                Ok(out) => {
                    if out["ok"].as_bool() == Some(false) {
                        let msg = out["error"]["message"]
                            .as_str()
                            .or_else(|| out["error"]["code"].as_str())
                            .unwrap_or("Error")
                            .to_owned();
                        results.push(ReverseSearchEngineResult {
                            source_key: row.key,
                            source_name: name,
                            items: json!([]),
                            error: Some(msg),
                        });
                    } else {
                        results.push(ReverseSearchEngineResult {
                            source_key: row.key,
                            source_name: name,
                            items: out["value"].clone(),
                            error: None,
                        });
                    }
                }
                Err(err) => {
                    results.push(ReverseSearchEngineResult {
                        source_key: row.key,
                        source_name: name,
                        items: json!([]),
                        error: Some(err.to_string()),
                    });
                }
            }
        }
        Ok(results)
    }
}
