use aurora_storage::{AuroraDb, HostHealthRow};
use std::collections::{HashMap, HashSet};
use std::sync::{Arc, Mutex};
use url::Url;

const EWMA_ALPHA: f64 = 0.30;
const DEFAULT_EWMA_MS: f64 = 1200.0;
const BASE_COOLDOWN_MS: i64 = 30_000;
const MAX_COOLDOWN_MS: i64 = 300_000;
const MAX_MIRRORS_PER_SOURCE: usize = 12;

#[derive(Debug, Clone)]
pub struct HealthSnapshot {
    pub host: String,
    pub source_key: String,
    pub ewma_ms: f64,
    pub consecutive_failures: u32,
    pub cooldown_until_ms: i64,
}

#[derive(Default)]
struct State {
    hosts: HashMap<String, HealthSnapshot>,
    manifest_mirrors: HashMap<String, Vec<String>>,
    learned_mirrors: HashMap<String, Vec<String>>,
}

/// Fuses our Netgrey EWMA latency scorer, exponential circuit breaker (30s->60s->120s->240s->300s),
/// and multi-mirror candidate ranking into the shared Rust core.
pub struct SourceHealthRegistry {
    state: Mutex<State>,
    db: Option<Arc<AuroraDb>>,
}

impl SourceHealthRegistry {
    pub fn new(db: Option<Arc<AuroraDb>>) -> Self {
        let mut st = State::default();
        if let Some(ref store) = db {
            if let Ok(rows) = store.load_host_health() {
                for r in rows {
                    st.hosts.insert(
                        r.host.clone(),
                        HealthSnapshot {
                            host: r.host,
                            source_key: r.source_key.clone(),
                            ewma_ms: r.ewma_ms,
                            consecutive_failures: r.consecutive_failures.max(0) as u32,
                            cooldown_until_ms: r.cooldown_until_ms,
                        },
                    );
                    if !r.source_key.is_empty() {
                        if let Ok(mirrors) = serde_json::from_str::<Vec<String>>(&r.learned_mirrors_json) {
                            if !mirrors.is_empty() {
                                st.learned_mirrors.insert(r.source_key, mirrors);
                            }
                        }
                    }
                }
            }
        }
        Self {
            state: Mutex::new(st),
            db,
        }
    }

    pub fn apply_manifest_mirrors(&self, mirrors: HashMap<String, Vec<String>>) {
        let mut st = self.state.lock().unwrap_or_else(|e| e.into_inner());
        for (source, list) in mirrors {
            let clean: Vec<String> = list
                .into_iter()
                .filter_map(|u| normalize_origin(&u))
                .collect();
            if !clean.is_empty() {
                st.manifest_mirrors.insert(source, clean);
            }
        }
    }

    pub fn record_success(
        &self,
        source_key: &str,
        url_or_host: &str,
        latency_ms: f64,
        final_redirect_url: Option<&str>,
    ) {
        let Some(host) = extract_host(url_or_host) else {
            return;
        };
        let now = now_ms();
        let (snap, learned_json) = {
            let mut st = self.state.lock().unwrap_or_else(|e| e.into_inner());
            let entry = st.hosts.entry(host.clone()).or_insert_with(|| HealthSnapshot {
                host: host.clone(),
                source_key: source_key.to_owned(),
                ewma_ms: latency_ms.max(1.0),
                consecutive_failures: 0,
                cooldown_until_ms: 0,
            });
            entry.ewma_ms = if entry.consecutive_failures > 0 {
                latency_ms.max(1.0)
            } else {
                EWMA_ALPHA * latency_ms.max(1.0) + (1.0 - EWMA_ALPHA) * entry.ewma_ms
            };
            entry.consecutive_failures = 0;
            entry.cooldown_until_ms = 0;
            if !source_key.is_empty() {
                entry.source_key = source_key.to_owned();
            }
            let snap = entry.clone();

            if !source_key.is_empty() {
                if let Some(final_url) = final_redirect_url {
                    if let Some(origin) = normalize_origin(final_url) {
                        let list = st.learned_mirrors.entry(source_key.to_owned()).or_default();
                        if list.first().map(String::as_str) != Some(origin.as_str()) {
                            list.retain(|x| x != &origin);
                            list.insert(0, origin);
                            list.truncate(MAX_MIRRORS_PER_SOURCE);
                        }
                    }
                }
            }
            let learned_json = st
                .learned_mirrors
                .get(source_key)
                .and_then(|v| serde_json::to_string(v).ok())
                .unwrap_or_else(|| "[]".into());
            (snap, learned_json)
        };
        if let Some(ref db) = self.db {
            let _ = db.upsert_host_health(&HostHealthRow {
                host: snap.host,
                source_key: snap.source_key,
                ewma_ms: snap.ewma_ms,
                consecutive_failures: snap.consecutive_failures as i64,
                cooldown_until_ms: snap.cooldown_until_ms,
                learned_mirrors_json: learned_json,
                updated_at: now,
            });
        }
    }

    pub fn record_failure(&self, source_key: &str, url_or_host: &str, hard_block: bool) {
        let Some(host) = extract_host(url_or_host) else {
            return;
        };
        let now = now_ms();
        let (snap, learned_json) = {
            let mut st = self.state.lock().unwrap_or_else(|e| e.into_inner());
            let entry = st.hosts.entry(host.clone()).or_insert_with(|| HealthSnapshot {
                host: host.clone(),
                source_key: source_key.to_owned(),
                ewma_ms: DEFAULT_EWMA_MS,
                consecutive_failures: 0,
                cooldown_until_ms: 0,
            });
            entry.consecutive_failures = entry.consecutive_failures.saturating_add(1);
            let should_trip = hard_block || entry.consecutive_failures >= 2;
            if should_trip {
                let shift = (entry.consecutive_failures.saturating_sub(1)).min(4);
                let backoff = (BASE_COOLDOWN_MS << shift).min(MAX_COOLDOWN_MS);
                entry.cooldown_until_ms = now + backoff;
            }
            let snap = entry.clone();
            let learned_json = st
                .learned_mirrors
                .get(source_key)
                .and_then(|v| serde_json::to_string(v).ok())
                .unwrap_or_else(|| "[]".into());
            (snap, learned_json)
        };
        if let Some(ref db) = self.db {
            let _ = db.upsert_host_health(&HostHealthRow {
                host: snap.host,
                source_key: snap.source_key,
                ewma_ms: snap.ewma_ms,
                consecutive_failures: snap.consecutive_failures as i64,
                cooldown_until_ms: snap.cooldown_until_ms,
                learned_mirrors_json: learned_json,
                updated_at: now,
            });
        }
    }

    pub fn expand_candidates(&self, source_key: &str, primary_url: &str) -> Vec<String> {
        let Ok(parsed) = Url::parse(primary_url) else {
            return vec![primary_url.to_owned()];
        };
        let primary_origin = format!(
            "{}://{}",
            parsed.scheme(),
            parsed.host_str().unwrap_or_default()
        );
        let suffix = match parsed.query() {
            Some(q) => format!("{}?{q}", parsed.path()),
            None => parsed.path().to_owned(),
        };
        let st = self.state.lock().unwrap_or_else(|e| e.into_inner());
        let mut seen = HashSet::new();
        let mut origins = Vec::new();
        if let Some(list) = st.learned_mirrors.get(source_key) {
            for o in list {
                if seen.insert(o.clone()) {
                    origins.push(o.clone());
                }
            }
        }
        if seen.insert(primary_origin.clone()) {
            origins.push(primary_origin);
        }
        if let Some(list) = st.manifest_mirrors.get(source_key) {
            for o in list {
                if seen.insert(o.clone()) {
                    origins.push(o.clone());
                }
            }
        }
        drop(st);
        let urls: Vec<String> = origins.into_iter().map(|o| format!("{o}{suffix}")).collect();
        self.rank_candidates(&urls)
    }

    pub fn rank_candidates(&self, candidates: &[String]) -> Vec<String> {
        self.rank_candidates_at(candidates, now_ms())
    }

    pub fn rank_candidates_at(&self, candidates: &[String], now: i64) -> Vec<String> {
        if candidates.len() <= 1 {
            return candidates.to_vec();
        }
        let st = self.state.lock().unwrap_or_else(|e| e.into_inner());
        let mut scored: Vec<(bool, i64, f64, usize, String)> = candidates
            .iter()
            .enumerate()
            .map(|(idx, raw)| {
                let host = extract_host(raw).unwrap_or_default();
                if let Some(h) = st.hosts.get(&host) {
                    let open = h.cooldown_until_ms > now;
                    (open, h.cooldown_until_ms, h.ewma_ms, idx, raw.clone())
                } else {
                    (false, 0, DEFAULT_EWMA_MS, idx, raw.clone())
                }
            })
            .collect();
        scored.sort_by(|a, b| {
            a.0.cmp(&b.0)
                .then_with(|| if a.0 { a.1.cmp(&b.1) } else { std::cmp::Ordering::Equal })
                .then_with(|| a.2.partial_cmp(&b.2).unwrap_or(std::cmp::Ordering::Equal))
                .then_with(|| a.3.cmp(&b.3))
        });
        scored.into_iter().map(|x| x.4).collect()
    }

    pub fn is_circuit_open(&self, host_or_url: &str) -> bool {
        let Some(host) = extract_host(host_or_url) else {
            return false;
        };
        let st = self.state.lock().unwrap_or_else(|e| e.into_inner());
        st.hosts
            .get(&host)
            .is_some_and(|h| h.cooldown_until_ms > now_ms())
    }
}

fn extract_host(raw: &str) -> Option<String> {
    if let Ok(u) = Url::parse(raw) {
        return u.host_str().map(|s| s.to_ascii_lowercase());
    }
    let clean = raw.trim().to_ascii_lowercase();
    if clean.is_empty() {
        None
    } else {
        Some(clean)
    }
}

fn normalize_origin(raw: &str) -> Option<String> {
    let u = Url::parse(raw.trim()).ok()?;
    if u.scheme() != "https" || !u.username().is_empty() || u.password().is_some() {
        return None;
    }
    let host = u.host_str()?;
    Some(format!("https://{}", host.to_ascii_lowercase()))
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

    #[test]
    fn ewma_ranking_and_exponential_circuit_breaker() {
        let reg = SourceHealthRegistry::new(None);
        reg.record_success("demo", "https://fast.example.com/", 120.0, None);
        reg.record_success("demo", "https://slow.example.com/", 950.0, None);
        let ranked = reg.rank_candidates(&[
            "https://slow.example.com/p".into(),
            "https://fast.example.com/p".into(),
        ]);
        assert_eq!(ranked[0], "https://fast.example.com/p");

        reg.record_failure("demo", "https://fast.example.com/", true);
        assert!(reg.is_circuit_open("fast.example.com"));
        let ranked2 = reg.rank_candidates(&[
            "https://fast.example.com/p".into(),
            "https://slow.example.com/p".into(),
        ]);
        assert_eq!(ranked2[0], "https://slow.example.com/p");
    }
}
