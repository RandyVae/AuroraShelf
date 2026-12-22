use crate::crypto_box::{CryptoBoxError, SecretBox};
use rusqlite::{params, Connection, OptionalExtension};
use serde::{Deserialize, Serialize};
use std::path::{Path, PathBuf};
use std::sync::{Arc, Mutex};
use thiserror::Error;

#[derive(Debug, Error)]
pub enum StorageError {
    #[error("sqlite error: {0}")]
    Sql(#[from] rusqlite::Error),
    #[error("io error: {0}")]
    Io(#[from] std::io::Error),
    #[error("json error: {0}")]
    Json(#[from] serde_json::Error),
    #[error("crypto error: {0}")]
    Crypto(#[from] CryptoBoxError),
    #[error("lock poisoned")]
    Lock,
}

#[derive(Debug, Clone, Default, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct InstalledPluginRow {
    pub key: String,
    pub origin: String,
    pub version: String,
    pub api_version: u64,
    pub min_app_version: String,
    pub max_app_version: Option<String>,
    pub sha256: String,
    pub url: String,
    pub repository_url: Option<String>,
    pub enabled: bool,
    pub sort_order: i64,
    pub category_override: Option<String>,
    pub install_generation: i64,
    pub manifest_json: String,
    pub updated_at: i64,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct StoredCookieRow {
    pub source_key: String,
    pub domain: String,
    pub path: String,
    pub name: String,
    pub value: String,
    pub expires_at: Option<i64>,
    pub secure: bool,
    pub http_only: bool,
    pub same_site: Option<String>,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct HostHealthRow {
    pub host: String,
    pub source_key: String,
    pub ewma_ms: f64,
    pub consecutive_failures: i64,
    pub cooldown_until_ms: i64,
    pub learned_mirrors_json: String,
    pub updated_at: i64,
}

pub struct AuroraDb {
    root: PathBuf,
    conn: Arc<Mutex<Connection>>,
    secret: SecretBox,
}

impl AuroraDb {
    pub fn open(root: impl AsRef<Path>, device_key: &[u8]) -> Result<Self, StorageError> {
        let root = root.as_ref().to_path_buf();
        std::fs::create_dir_all(&root)?;
        std::fs::create_dir_all(root.join("plugins"))?;
        std::fs::create_dir_all(root.join("journals"))?;
        let secret = SecretBox::new(device_key)?;
        let db_path = root.join("aurora_core.db");
        let conn = Connection::open(&db_path)?;
        conn.pragma_update(None, "journal_mode", "WAL")?;
        conn.pragma_update(None, "foreign_keys", "ON")?;
        conn.busy_timeout(std::time::Duration::from_secs(5))?;
        migrate_v1(&conn)?;
        migrate_v2(&conn)?;
        let db = Self {
            root,
            conn: Arc::new(Mutex::new(conn)),
            secret,
        };
        crate::journal::recover_pending_journals(&db)?;
        Ok(db)
    }

    pub fn root(&self) -> &Path {
        &self.root
    }

    pub fn plugins_dir(&self) -> PathBuf {
        self.root.join("plugins")
    }

    pub fn plugin_script_path(&self, key: &str) -> PathBuf {
        self.plugins_dir().join(format!("{key}.js"))
    }

    pub fn secret(&self) -> &SecretBox {
        &self.secret
    }

    pub fn list_plugins(&self) -> Result<Vec<InstalledPluginRow>, StorageError> {
        let conn = self.conn.lock().map_err(|_| StorageError::Lock)?;
        let mut stmt = conn.prepare(
            "SELECT key, origin, version, api_version, min_app_version, max_app_version,
                    sha256, url, repository_url, enabled, sort_order, category_override,
                    install_generation, manifest_json, updated_at
             FROM installed_plugins
             ORDER BY sort_order ASC, key ASC",
        )?;
        let rows = stmt
            .query_map([], map_plugin_row)?
            .collect::<rusqlite::Result<Vec<_>>>()?;
        Ok(rows)
    }

    pub fn get_plugin(&self, key: &str) -> Result<Option<InstalledPluginRow>, StorageError> {
        let conn = self.conn.lock().map_err(|_| StorageError::Lock)?;
        conn.query_row(
            "SELECT key, origin, version, api_version, min_app_version, max_app_version,
                    sha256, url, repository_url, enabled, sort_order, category_override,
                    install_generation, manifest_json, updated_at
             FROM installed_plugins WHERE key = ?1",
            [key],
            map_plugin_row,
        )
        .optional()
        .map_err(Into::into)
    }

    pub fn upsert_plugin(&self, row: &InstalledPluginRow) -> Result<(), StorageError> {
        let conn = self.conn.lock().map_err(|_| StorageError::Lock)?;
        conn.execute(
            "INSERT INTO installed_plugins (
                key, origin, version, api_version, min_app_version, max_app_version,
                sha256, url, repository_url, enabled, sort_order, category_override,
                install_generation, manifest_json, updated_at
            ) VALUES (?1,?2,?3,?4,?5,?6,?7,?8,?9,?10,?11,?12,?13,?14,?15)
            ON CONFLICT(key) DO UPDATE SET
                origin = excluded.origin,
                version = excluded.version,
                api_version = excluded.api_version,
                min_app_version = excluded.min_app_version,
                max_app_version = excluded.max_app_version,
                sha256 = excluded.sha256,
                url = excluded.url,
                repository_url = excluded.repository_url,
                enabled = excluded.enabled,
                sort_order = excluded.sort_order,
                category_override = excluded.category_override,
                install_generation = excluded.install_generation,
                manifest_json = excluded.manifest_json,
                updated_at = excluded.updated_at",
            params![
                row.key,
                row.origin,
                row.version,
                row.api_version as i64,
                row.min_app_version,
                row.max_app_version,
                row.sha256,
                row.url,
                row.repository_url,
                if row.enabled { 1i64 } else { 0i64 },
                row.sort_order,
                row.category_override,
                row.install_generation,
                row.manifest_json,
                row.updated_at,
            ],
        )?;
        Ok(())
    }

    pub fn delete_plugin(&self, key: &str) -> Result<(), StorageError> {
        let conn = self.conn.lock().map_err(|_| StorageError::Lock)?;
        conn.execute("DELETE FROM installed_plugins WHERE key = ?1", [key])?;
        Ok(())
    }

    pub fn set_plugin_enabled(&self, key: &str, enabled: bool) -> Result<(), StorageError> {
        let conn = self.conn.lock().map_err(|_| StorageError::Lock)?;
        conn.execute(
            "UPDATE installed_plugins SET enabled = ?2, updated_at = ?3 WHERE key = ?1",
            params![key, if enabled { 1i64 } else { 0i64 }, now_ms()],
        )?;
        Ok(())
    }

    pub fn reorder_plugins(&self, ordered_keys: &[String]) -> Result<(), StorageError> {
        let mut conn = self.conn.lock().map_err(|_| StorageError::Lock)?;
        let tx = conn.transaction()?;
        for (idx, key) in ordered_keys.iter().enumerate() {
            tx.execute(
                "UPDATE installed_plugins SET sort_order = ?2 WHERE key = ?1",
                params![key, idx as i64],
            )?;
        }
        tx.commit()?;
        Ok(())
    }

    pub fn mark_withdrawn(&self, key: &str) -> Result<(), StorageError> {
        let conn = self.conn.lock().map_err(|_| StorageError::Lock)?;
        conn.execute(
            "INSERT OR REPLACE INTO withdrawn_official (key, withdrawn_at) VALUES (?1, ?2)",
            params![key, now_ms()],
        )?;
        Ok(())
    }

    pub fn is_withdrawn(&self, key: &str) -> Result<bool, StorageError> {
        let conn = self.conn.lock().map_err(|_| StorageError::Lock)?;
        let exists: i64 = conn.query_row(
            "SELECT EXISTS(SELECT 1 FROM withdrawn_official WHERE key = ?1)",
            [key],
            |r| r.get(0),
        )?;
        Ok(exists != 0)
    }

    pub fn read_source_kv(&self, source_key: &str, namespace: &str) -> Result<Option<String>, StorageError> {
        let conn = self.conn.lock().map_err(|_| StorageError::Lock)?;
        let blob: Option<Vec<u8>> = conn
            .query_row(
                "SELECT encrypted_blob FROM source_kv WHERE source_key = ?1 AND namespace = ?2",
                params![source_key, namespace],
                |r| r.get(0),
            )
            .optional()?;
        match blob {
            Some(bytes) => {
                let pt = self.secret.decrypt(&bytes)?;
                Ok(Some(String::from_utf8_lossy(&pt).into_owned()))
            }
            None => Ok(None),
        }
    }

    pub fn write_source_kv(&self, source_key: &str, namespace: &str, json: &str) -> Result<(), StorageError> {
        let ct = self.secret.encrypt(json.as_bytes())?;
        let conn = self.conn.lock().map_err(|_| StorageError::Lock)?;
        conn.execute(
            "INSERT INTO source_kv (source_key, namespace, encrypted_blob, updated_at)
             VALUES (?1, ?2, ?3, ?4)
             ON CONFLICT(source_key, namespace) DO UPDATE SET
               encrypted_blob = excluded.encrypted_blob,
               updated_at = excluded.updated_at",
            params![source_key, namespace, ct, now_ms()],
        )?;
        Ok(())
    }

    pub fn clear_source_kv(&self, source_key: &str) -> Result<(), StorageError> {
        let conn = self.conn.lock().map_err(|_| StorageError::Lock)?;
        conn.execute("DELETE FROM source_kv WHERE source_key = ?1", [source_key])?;
        Ok(())
    }

    pub fn list_source_cookies(&self, source_key: &str) -> Result<Vec<StoredCookieRow>, StorageError> {
        let conn = self.conn.lock().map_err(|_| StorageError::Lock)?;
        let mut stmt = conn.prepare(
            "SELECT source_key, domain, path, name, encrypted_value, expires_at, secure, http_only, same_site
             FROM source_cookies WHERE source_key = ?1",
        )?;
        let iter = stmt.query_map([source_key], |r| {
            Ok((
                r.get::<_, String>(0)?,
                r.get::<_, String>(1)?,
                r.get::<_, String>(2)?,
                r.get::<_, String>(3)?,
                r.get::<_, Vec<u8>>(4)?,
                r.get::<_, Option<i64>>(5)?,
                r.get::<_, i64>(6)? != 0,
                r.get::<_, i64>(7)? != 0,
                r.get::<_, Option<String>>(8)?,
            ))
        })?;
        let mut out = Vec::new();
        for item in iter {
            let (sk, domain, path, name, enc, exp, sec, ho, ss) = item?;
            if let Ok(pt) = self.secret.decrypt(&enc) {
                out.push(StoredCookieRow {
                    source_key: sk,
                    domain,
                    path,
                    name,
                    value: String::from_utf8_lossy(&pt).into_owned(),
                    expires_at: exp,
                    secure: sec,
                    http_only: ho,
                    same_site: ss,
                });
            }
        }
        Ok(out)
    }

    pub fn replace_source_cookies(&self, source_key: &str, cookies: &[StoredCookieRow]) -> Result<(), StorageError> {
        let mut conn = self.conn.lock().map_err(|_| StorageError::Lock)?;
        let tx = conn.transaction()?;
        tx.execute("DELETE FROM source_cookies WHERE source_key = ?1", [source_key])?;
        for c in cookies {
            let enc = self.secret.encrypt(c.value.as_bytes())?;
            tx.execute(
                "INSERT INTO source_cookies (source_key, domain, path, name, encrypted_value, expires_at, secure, http_only, same_site)
                 VALUES (?1,?2,?3,?4,?5,?6,?7,?8,?9)",
                params![
                    source_key,
                    c.domain,
                    c.path,
                    c.name,
                    enc,
                    c.expires_at,
                    if c.secure { 1i64 } else { 0i64 },
                    if c.http_only { 1i64 } else { 0i64 },
                    c.same_site,
                ],
            )?;
        }
        tx.commit()?;
        Ok(())
    }

    pub fn clear_source_cookies(&self, source_key: &str) -> Result<(), StorageError> {
        let conn = self.conn.lock().map_err(|_| StorageError::Lock)?;
        conn.execute("DELETE FROM source_cookies WHERE source_key = ?1", [source_key])?;
        Ok(())
    }

    pub fn load_host_health(&self) -> Result<Vec<HostHealthRow>, StorageError> {
        let conn = self.conn.lock().map_err(|_| StorageError::Lock)?;
        let mut stmt = conn.prepare(
            "SELECT host, source_key, ewma_ms, consecutive_failures, cooldown_until_ms, learned_mirrors_json, updated_at
             FROM host_health",
        )?;
        let rows = stmt
            .query_map([], |r| {
                Ok(HostHealthRow {
                    host: r.get(0)?,
                    source_key: r.get(1)?,
                    ewma_ms: r.get(2)?,
                    consecutive_failures: r.get(3)?,
                    cooldown_until_ms: r.get(4)?,
                    learned_mirrors_json: r.get(5)?,
                    updated_at: r.get(6)?,
                })
            })?
            .collect::<rusqlite::Result<Vec<_>>>()?;
        Ok(rows)
    }

    pub fn upsert_host_health(&self, row: &HostHealthRow) -> Result<(), StorageError> {
        let conn = self.conn.lock().map_err(|_| StorageError::Lock)?;
        conn.execute(
            "INSERT INTO host_health (host, source_key, ewma_ms, consecutive_failures, cooldown_until_ms, learned_mirrors_json, updated_at)
             VALUES (?1,?2,?3,?4,?5,?6,?7)
             ON CONFLICT(host) DO UPDATE SET
               source_key = excluded.source_key,
               ewma_ms = excluded.ewma_ms,
               consecutive_failures = excluded.consecutive_failures,
               cooldown_until_ms = excluded.cooldown_until_ms,
               learned_mirrors_json = excluded.learned_mirrors_json,
               updated_at = excluded.updated_at",
            params![
                row.host,
                row.source_key,
                row.ewma_ms,
                row.consecutive_failures,
                row.cooldown_until_ms,
                row.learned_mirrors_json,
                row.updated_at,
            ],
        )?;
        Ok(())
    }

    pub fn get_block_rules(&self) -> Result<Option<String>, StorageError> {
        let conn = self.conn.lock().map_err(|_| StorageError::Lock)?;
        conn.query_row(
            "SELECT config_json FROM block_rules WHERE id = 'default'",
            [],
            |r| r.get(0),
        )
        .optional()
        .map_err(Into::into)
    }

    pub fn save_block_rules(&self, config_json: &str) -> Result<(), StorageError> {
        let conn = self.conn.lock().map_err(|_| StorageError::Lock)?;
        conn.execute(
            "INSERT INTO block_rules (id, config_json, updated_at) VALUES ('default', ?1, ?2)
             ON CONFLICT(id) DO UPDATE SET config_json = excluded.config_json, updated_at = excluded.updated_at",
            params![config_json, now_ms()],
        )?;
        Ok(())
    }

    pub fn record_search_history(&self, bucket: &str, keyword: &str, max_items: usize) -> Result<(), StorageError> {
        let trimmed = keyword.trim();
        if trimmed.is_empty() {
            return Ok(());
        }
        let mut conn = self.conn.lock().map_err(|_| StorageError::Lock)?;
        let tx = conn.transaction()?;
        let prev_max: i64 = tx.query_row(
            "SELECT COALESCE(MAX(updated_at), 0) FROM search_history WHERE bucket = ?1",
            [bucket],
            |r| r.get(0),
        )?;
        let ts = now_ms().max(prev_max + 1);
        tx.execute(
            "INSERT INTO search_history (bucket, keyword, updated_at) VALUES (?1, ?2, ?3)
             ON CONFLICT(bucket, keyword) DO UPDATE SET updated_at = excluded.updated_at",
            params![bucket, trimmed, ts],
        )?;
        tx.execute(
            "DELETE FROM search_history WHERE bucket = ?1 AND keyword NOT IN (
                SELECT keyword FROM search_history WHERE bucket = ?1 ORDER BY updated_at DESC, keyword DESC LIMIT ?2
            )",
            params![bucket, max_items.max(1) as i64],
        )?;
        tx.commit()?;
        Ok(())
    }

    pub fn get_search_history(&self, bucket: &str, limit: usize) -> Result<Vec<String>, StorageError> {
        let conn = self.conn.lock().map_err(|_| StorageError::Lock)?;
        let mut stmt = conn.prepare(
            "SELECT keyword FROM search_history WHERE bucket = ?1 ORDER BY updated_at DESC, keyword DESC LIMIT ?2",
        )?;
        let rows = stmt
            .query_map(params![bucket, limit.max(1) as i64], |r| r.get(0))?
            .collect::<rusqlite::Result<Vec<_>>>()?;
        Ok(rows)
    }

    pub fn clear_search_history(&self, bucket: &str) -> Result<(), StorageError> {
        let conn = self.conn.lock().map_err(|_| StorageError::Lock)?;
        conn.execute("DELETE FROM search_history WHERE bucket = ?1", [bucket])?;
        Ok(())
    }

    pub fn get_flag(&self, name: &str) -> Result<Option<String>, StorageError> {
        let conn = self.conn.lock().map_err(|_| StorageError::Lock)?;
        conn.query_row("SELECT value FROM app_flags WHERE name = ?1", [name], |r| r.get(0))
            .optional()
            .map_err(Into::into)
    }

    pub fn set_flag(&self, name: &str, value: &str) -> Result<(), StorageError> {
        let conn = self.conn.lock().map_err(|_| StorageError::Lock)?;
        conn.execute(
            "INSERT INTO app_flags (name, value) VALUES (?1, ?2)
             ON CONFLICT(name) DO UPDATE SET value = excluded.value",
            params![name, value],
        )?;
        Ok(())
    }

    pub fn list_flags(&self) -> Result<Vec<(String, String)>, StorageError> {
        let conn = self.conn.lock().map_err(|_| StorageError::Lock)?;
        let mut stmt = conn.prepare("SELECT name, value FROM app_flags ORDER BY name ASC")?;
        let rows = stmt
            .query_map([], |r| Ok((r.get(0)?, r.get(1)?)))?
            .collect::<rusqlite::Result<Vec<_>>>()?;
        Ok(rows)
    }

    pub(crate) fn with_conn<T>(
        &self,
        f: impl FnOnce(&mut Connection) -> Result<T, StorageError>,
    ) -> Result<T, StorageError> {
        let mut conn = self.conn.lock().map_err(|_| StorageError::Lock)?;
        f(&mut conn)
    }
}

fn map_plugin_row(r: &rusqlite::Row<'_>) -> rusqlite::Result<InstalledPluginRow> {
    Ok(InstalledPluginRow {
        key: r.get(0)?,
        origin: r.get(1)?,
        version: r.get(2)?,
        api_version: r.get::<_, i64>(3)? as u64,
        min_app_version: r.get(4)?,
        max_app_version: r.get(5)?,
        sha256: r.get(6)?,
        url: r.get(7)?,
        repository_url: r.get(8)?,
        enabled: r.get::<_, i64>(9)? != 0,
        sort_order: r.get(10)?,
        category_override: r.get(11)?,
        install_generation: r.get(12)?,
        manifest_json: r.get(13)?,
        updated_at: r.get(14)?,
    })
}

fn migrate_v1(conn: &Connection) -> Result<(), StorageError> {
    conn.execute_batch(
        "
        CREATE TABLE IF NOT EXISTS schema_meta (
            key TEXT PRIMARY KEY,
            value TEXT NOT NULL
        );
        CREATE TABLE IF NOT EXISTS installed_plugins (
            key TEXT PRIMARY KEY,
            origin TEXT NOT NULL,
            version TEXT NOT NULL,
            api_version INTEGER NOT NULL,
            min_app_version TEXT NOT NULL,
            max_app_version TEXT,
            sha256 TEXT NOT NULL,
            url TEXT NOT NULL,
            repository_url TEXT,
            enabled INTEGER NOT NULL DEFAULT 1,
            sort_order INTEGER NOT NULL DEFAULT 0,
            category_override TEXT,
            install_generation INTEGER NOT NULL DEFAULT 1,
            manifest_json TEXT NOT NULL,
            updated_at INTEGER NOT NULL
        );
        CREATE TABLE IF NOT EXISTS withdrawn_official (
            key TEXT PRIMARY KEY,
            withdrawn_at INTEGER NOT NULL
        );
        CREATE TABLE IF NOT EXISTS source_kv (
            source_key TEXT NOT NULL,
            namespace TEXT NOT NULL,
            encrypted_blob BLOB NOT NULL,
            updated_at INTEGER NOT NULL,
            PRIMARY KEY (source_key, namespace)
        );
        CREATE TABLE IF NOT EXISTS source_cookies (
            source_key TEXT NOT NULL,
            domain TEXT NOT NULL,
            path TEXT NOT NULL,
            name TEXT NOT NULL,
            encrypted_value BLOB NOT NULL,
            expires_at INTEGER,
            secure INTEGER NOT NULL DEFAULT 0,
            http_only INTEGER NOT NULL DEFAULT 0,
            same_site TEXT,
            PRIMARY KEY (source_key, domain, path, name)
        );
        CREATE TABLE IF NOT EXISTS host_health (
            host TEXT PRIMARY KEY,
            source_key TEXT NOT NULL,
            ewma_ms REAL NOT NULL,
            consecutive_failures INTEGER NOT NULL DEFAULT 0,
            cooldown_until_ms INTEGER NOT NULL DEFAULT 0,
            learned_mirrors_json TEXT NOT NULL DEFAULT '[]',
            updated_at INTEGER NOT NULL
        );
        CREATE TABLE IF NOT EXISTS block_rules (
            id TEXT PRIMARY KEY,
            config_json TEXT NOT NULL,
            updated_at INTEGER NOT NULL
        );
        CREATE TABLE IF NOT EXISTS search_history (
            bucket TEXT NOT NULL,
            keyword TEXT NOT NULL,
            updated_at INTEGER NOT NULL,
            PRIMARY KEY (bucket, keyword)
        );
        CREATE TABLE IF NOT EXISTS app_flags (
            name TEXT PRIMARY KEY,
            value TEXT NOT NULL
        );

        -- Phase-2-ready subscription tables (no destructive migration required later)
        CREATE TABLE IF NOT EXISTS subscriptions (
            identity TEXT PRIMARY KEY,
            source TEXT NOT NULL,
            dimension TEXT NOT NULL,
            target TEXT NOT NULL,
            label TEXT NOT NULL,
            enabled INTEGER NOT NULL DEFAULT 1,
            notify INTEGER NOT NULL DEFAULT 1,
            created_at INTEGER NOT NULL,
            UNIQUE (source, dimension, target)
        );
        CREATE TABLE IF NOT EXISTS subscription_checks (
            identity TEXT PRIMARY KEY REFERENCES subscriptions(identity) ON DELETE CASCADE,
            context_hash TEXT NOT NULL DEFAULT '',
            baseline INTEGER NOT NULL DEFAULT 0,
            seen_count INTEGER NOT NULL DEFAULT 0,
            progress TEXT NOT NULL DEFAULT '{}',
            last_success INTEGER NOT NULL DEFAULT 0,
            next_due INTEGER NOT NULL DEFAULT 0,
            failures INTEGER NOT NULL DEFAULT 0,
            error_code TEXT NOT NULL DEFAULT '',
            lease_owner TEXT NOT NULL DEFAULT '',
            lease_until INTEGER NOT NULL DEFAULT 0
        );
        CREATE TABLE IF NOT EXISTS subscription_seen (
            identity TEXT NOT NULL REFERENCES subscriptions(identity) ON DELETE CASCADE,
            content_id TEXT NOT NULL,
            PRIMARY KEY (identity, content_id)
        );
        CREATE TABLE IF NOT EXISTS subscription_events (
            event_key TEXT PRIMARY KEY,
            source TEXT NOT NULL,
            content_id TEXT NOT NULL,
            identity TEXT NOT NULL,
            title TEXT NOT NULL,
            route TEXT NOT NULL,
            created_at INTEGER NOT NULL,
            unread INTEGER NOT NULL DEFAULT 1,
            notification_id INTEGER NOT NULL DEFAULT 0,
            notify INTEGER NOT NULL DEFAULT 1,
            delivered INTEGER NOT NULL DEFAULT 0,
            attempts INTEGER NOT NULL DEFAULT 0,
            next_attempt INTEGER NOT NULL DEFAULT 0
        );
        CREATE INDEX IF NOT EXISTS idx_sub_events_order ON subscription_events (created_at DESC, event_key ASC);
        CREATE TABLE IF NOT EXISTS subscription_event_targets (
            event_key TEXT NOT NULL REFERENCES subscription_events(event_key) ON DELETE CASCADE,
            identity TEXT NOT NULL REFERENCES subscriptions(identity) ON DELETE CASCADE,
            PRIMARY KEY (event_key, identity)
        );
        INSERT OR IGNORE INTO schema_meta (key, value) VALUES ('version', '1');
        ",
    )?;
    Ok(())
}

fn migrate_v2(conn: &Connection) -> Result<(), StorageError> {
    conn.execute_batch(
        "
        CREATE TABLE IF NOT EXISTS library_tracks (
            track_key TEXT PRIMARY KEY,
            source_key TEXT NOT NULL,
            work_id TEXT NOT NULL,
            title TEXT NOT NULL,
            cover_url TEXT NOT NULL DEFAULT '',
            media_kind TEXT NOT NULL DEFAULT 'comic',
            known_chapter_count INTEGER NOT NULL DEFAULT 0,
            latest_chapter_id TEXT NOT NULL DEFAULT '',
            latest_chapter_title TEXT NOT NULL DEFAULT '',
            unread_chapters INTEGER NOT NULL DEFAULT 0,
            auto_cache INTEGER NOT NULL DEFAULT 0,
            last_checked_ms INTEGER NOT NULL DEFAULT 0,
            updated_at INTEGER NOT NULL,
            UNIQUE(source_key, work_id)
        );
        CREATE TABLE IF NOT EXISTS novel_progress (
            work_key TEXT PRIMARY KEY,
            source_key TEXT NOT NULL,
            work_id TEXT NOT NULL,
            title TEXT NOT NULL,
            chapter_id TEXT NOT NULL,
            chapter_title TEXT NOT NULL DEFAULT '',
            chapter_index INTEGER NOT NULL DEFAULT 0,
            char_offset INTEGER NOT NULL DEFAULT 0,
            updated_at INTEGER NOT NULL
        );
        CREATE TABLE IF NOT EXISTS novel_bookmarks (
            bookmark_id TEXT PRIMARY KEY,
            work_key TEXT NOT NULL,
            chapter_id TEXT NOT NULL,
            chapter_title TEXT NOT NULL,
            char_offset INTEGER NOT NULL DEFAULT 0,
            snippet TEXT NOT NULL,
            note TEXT NOT NULL DEFAULT '',
            created_at INTEGER NOT NULL
        );
        CREATE INDEX IF NOT EXISTS idx_novel_bookmarks_work ON novel_bookmarks (work_key, created_at DESC);
        CREATE TABLE IF NOT EXISTS tavern_cards (
            card_id TEXT PRIMARY KEY,
            name TEXT NOT NULL,
            creator TEXT NOT NULL DEFAULT '',
            tags_json TEXT NOT NULL DEFAULT '[]',
            avatar_b64 TEXT NOT NULL DEFAULT '',
            card_json TEXT NOT NULL,
            updated_at INTEGER NOT NULL
        );
        CREATE TABLE IF NOT EXISTS tavern_sessions (
            session_id TEXT PRIMARY KEY,
            card_id TEXT NOT NULL REFERENCES tavern_cards(card_id) ON DELETE CASCADE,
            title TEXT NOT NULL,
            user_name TEXT NOT NULL DEFAULT 'User',
            messages_json TEXT NOT NULL,
            updated_at INTEGER NOT NULL
        );
        CREATE INDEX IF NOT EXISTS idx_tavern_sessions_card ON tavern_sessions (card_id, updated_at DESC);
        INSERT OR REPLACE INTO schema_meta (key, value) VALUES ('version', '2');
        ",
    )?;
    Ok(())
}

pub fn now_ms() -> i64 {
    std::time::SystemTime::now()
        .duration_since(std::time::UNIX_EPOCH)
        .map(|d| d.as_millis() as i64)
        .unwrap_or(0)
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn opens_wal_db_with_encrypted_kv_cookies_and_subscription_tables() {
        let dir = tempfile::tempdir().unwrap();
        let key = [42u8; 32];
        let db = AuroraDb::open(dir.path(), &key).unwrap();
        db.write_source_kv("nhentai", "settings", r#"{"lang":"zh"}"#).unwrap();
        assert_eq!(
            db.read_source_kv("nhentai", "settings").unwrap().as_deref(),
            Some(r#"{"lang":"zh"}"#)
        );
        db.replace_source_cookies(
            "nhentai",
            &[StoredCookieRow {
                source_key: "nhentai".into(),
                domain: "nhentai.net".into(),
                path: "/".into(),
                name: "sessionid".into(),
                value: "abc123".into(),
                expires_at: None,
                secure: true,
                http_only: true,
                same_site: Some("Lax".into()),
            }],
        )
        .unwrap();
        let cookies = db.list_source_cookies("nhentai").unwrap();
        assert_eq!(cookies.len(), 1);
        assert_eq!(cookies[0].value, "abc123");

        db.record_search_history("all", "one", 2).unwrap();
        db.record_search_history("all", "two", 2).unwrap();
        db.record_search_history("all", "three", 2).unwrap();
        assert_eq!(db.get_search_history("all", 10).unwrap(), vec!["three", "two"]);

        // Ensure Phase-2 subscription table exists
        let conn = db.conn.lock().unwrap();
        let count: i64 = conn.query_row("SELECT count(*) FROM subscriptions", [], |r| r.get(0)).unwrap();
        assert_eq!(count, 0);
    }
}
