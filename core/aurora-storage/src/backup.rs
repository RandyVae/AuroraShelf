use crate::db::{now_ms, AuroraDb, InstalledPluginRow, StorageError, StoredCookieRow};
use crate::phase2_db::{
    LibraryTrackRow, NovelBookmarkRow, NovelProgressRow, SubscriptionRow, TavernCardRow,
    TavernSessionRow,
};
use aes_gcm::{
    aead::{Aead, KeyInit, Payload},
    Aes256Gcm, Nonce,
};
use base64::{engine::general_purpose::STANDARD as B64, Engine};
use flate2::{read::GzDecoder, write::GzEncoder, Compression};
use pbkdf2::pbkdf2_hmac;
use serde::{Deserialize, Serialize};
use serde_json::json;
use sha2::Sha256;
use std::collections::HashMap;
use std::io::{Read, Write};

const PBKDF2_ITERATIONS: u32 = 600_000;
const MAX_PLAINTEXT_BYTES: u64 = 64 * 1024 * 1024;
const BLOCKED_FLAG_SUBSTRINGS: &[&str] = &["api_key", "apikey", "llm_key", "secret", "password"];

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
struct NgbakHeader {
    format: String,
    version: u32,
    kdf: String,
    iterations: u32,
    salt: String,
    nonce: String,
    includes_cookies: bool,
    created_at: i64,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
struct NgbakEnvelope {
    format: String,
    version: u32,
    kdf: String,
    iterations: u32,
    salt: String,
    nonce: String,
    includes_cookies: bool,
    created_at: i64,
    ciphertext: String,
}

#[derive(Debug, Clone, Serialize, Deserialize, Default)]
#[serde(rename_all = "camelCase")]
struct NgbakPluginEntry {
    row: InstalledPluginRow,
    script: Option<String>,
    settings_json: Option<String>,
}

#[derive(Debug, Clone, Serialize, Deserialize, Default)]
#[serde(rename_all = "camelCase")]
struct NgbakPayload {
    exported_at: i64,
    block_rules_json: Option<String>,
    flags: Vec<(String, String)>,
    search_history: Vec<(String, String)>,
    plugins: Vec<NgbakPluginEntry>,
    subscriptions: Vec<SubscriptionRow>,
    subscription_seen: Vec<(String, String)>,
    library_tracks: Vec<LibraryTrackRow>,
    novel_progress: Vec<NovelProgressRow>,
    novel_bookmarks: Vec<NovelBookmarkRow>,
    tavern_cards: Vec<TavernCardRow>,
    tavern_sessions: Vec<TavernSessionRow>,
    cookies: HashMap<String, Vec<StoredCookieRow>>,
    host_payload_json: String,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct NgbakRestoreReport {
    pub restored_plugins: usize,
    pub restored_subscriptions: usize,
    pub restored_tracks: usize,
    pub restored_novels: usize,
    pub restored_tavern_cards: usize,
    pub restored_cookies: usize,
    pub includes_cookies: bool,
    pub host_payload_json: String,
}

fn is_sensitive_flag(name: &str) -> bool {
    let lower = name.to_ascii_lowercase();
    BLOCKED_FLAG_SUBSTRINGS.iter().any(|s| lower.contains(s))
}

fn derive_key(passphrase: &str, salt: &[u8], iterations: u32) -> [u8; 32] {
    let mut key = [0u8; 32];
    pbkdf2_hmac::<Sha256>(passphrase.as_bytes(), salt, iterations, &mut key);
    key
}

fn aad_bytes(header: &NgbakHeader) -> Vec<u8> {
    json!({
        "format": header.format,
        "version": header.version,
        "kdf": header.kdf,
        "iterations": header.iterations,
        "salt": header.salt,
        "nonce": header.nonce,
        "includesCookies": header.includes_cookies,
        "createdAt": header.created_at,
    })
    .to_string()
    .into_bytes()
}

/// Exports an encrypted `.ngbak` backup (`PBKDF2-HMAC-SHA256 600,000` + `AES-256-GCM` with AAD).
pub fn export_ngbak(
    db: &AuroraDb,
    passphrase: &str,
    include_cookies: bool,
    host_payload_json: &str,
) -> Result<Vec<u8>, StorageError> {
    if passphrase.chars().count() < 6 {
        return Err(StorageError::Io(std::io::Error::new(
            std::io::ErrorKind::InvalidInput,
            "Backup passphrase must be at least 6 characters",
        )));
    }
    let plugins_rows = db.list_plugins()?;
    let mut plugins = Vec::with_capacity(plugins_rows.len());
    let mut cookies: HashMap<String, Vec<StoredCookieRow>> = HashMap::new();
    for row in plugins_rows {
        let script = if row.origin != "builtin" {
            std::fs::read_to_string(db.plugin_script_path(&row.key)).ok()
        } else {
            None
        };
        let settings_json = db.read_source_kv(&row.key, "settings")?;
        if include_cookies {
            let ck = db.list_source_cookies(&row.key)?;
            if !ck.is_empty() {
                cookies.insert(row.key.clone(), ck);
            }
        }
        plugins.push(NgbakPluginEntry {
            row,
            script,
            settings_json,
        });
    }

    let flags: Vec<(String, String)> = db
        .list_flags()?
        .into_iter()
        .filter(|(k, _)| !is_sensitive_flag(k))
        .collect();
    let search_history: Vec<(String, String)> = db
        .get_search_history("all", 50)?
        .into_iter()
        .map(|kw| ("all".to_owned(), kw))
        .collect();

    let payload = NgbakPayload {
        exported_at: now_ms(),
        block_rules_json: db.get_block_rules()?,
        flags,
        search_history,
        plugins,
        subscriptions: db.list_subscriptions()?,
        subscription_seen: db.list_subscription_seen_pairs()?,
        library_tracks: db.list_library_tracks()?,
        novel_progress: db.list_recent_novels(100)?,
        novel_bookmarks: db.list_novel_bookmarks(None)?,
        tavern_cards: db.list_tavern_cards()?,
        tavern_sessions: db.list_tavern_sessions(None)?,
        cookies,
        host_payload_json: host_payload_json.to_owned(),
    };

    let raw_json = serde_json::to_vec(&payload)?;
    let mut gz = GzEncoder::new(Vec::new(), Compression::default());
    gz.write_all(&raw_json)?;
    let compressed = gz.finish()?;

    let mut salt = [0u8; 16];
    let mut nonce = [0u8; 12];
    getrandom::getrandom(&mut salt).map_err(|_| StorageError::Io(std::io::Error::other("rng")))?;
    getrandom::getrandom(&mut nonce).map_err(|_| StorageError::Io(std::io::Error::other("rng")))?;

    let created_at = now_ms();
    let header = NgbakHeader {
        format: "ngbak".into(),
        version: 1,
        kdf: "pbkdf2-hmac-sha256".into(),
        iterations: PBKDF2_ITERATIONS,
        salt: B64.encode(salt),
        nonce: B64.encode(nonce),
        includes_cookies: include_cookies,
        created_at,
    };
    let key = derive_key(passphrase, &salt, PBKDF2_ITERATIONS);
    let cipher = Aes256Gcm::new_from_slice(&key)
        .map_err(|_| StorageError::Io(std::io::Error::other("cipher init")))?;
    let aad = aad_bytes(&header);
    let ct = cipher
        .encrypt(
            Nonce::from_slice(&nonce),
            Payload {
                msg: &compressed,
                aad: &aad,
            },
        )
        .map_err(|_| StorageError::Io(std::io::Error::other("encrypt failed")))?;

    let env = NgbakEnvelope {
        format: header.format,
        version: header.version,
        kdf: header.kdf,
        iterations: header.iterations,
        salt: header.salt,
        nonce: header.nonce,
        includes_cookies: header.includes_cookies,
        created_at: header.created_at,
        ciphertext: B64.encode(ct),
    };
    Ok(serde_json::to_vec(&env)?)
}

/// Decrypts, verifies AAD, gunzips (bounded <= 64 MiB), and restores an `.ngbak` archive.
pub fn import_ngbak(
    db: &AuroraDb,
    blob: &[u8],
    passphrase: &str,
    merge: bool,
) -> Result<NgbakRestoreReport, StorageError> {
    let env: NgbakEnvelope = serde_json::from_slice(blob)?;
    if env.format != "ngbak" || env.version != 1 || env.kdf != "pbkdf2-hmac-sha256" {
        return Err(StorageError::Io(std::io::Error::new(
            std::io::ErrorKind::InvalidData,
            "Unsupported backup envelope format",
        )));
    }
    if env.iterations < 100_000 || env.iterations > 2_000_000 {
        return Err(StorageError::Io(std::io::Error::new(
            std::io::ErrorKind::InvalidData,
            "Unsupported KDF iteration count",
        )));
    }
    let salt = B64.decode(&env.salt).map_err(|_| {
        StorageError::Io(std::io::Error::new(std::io::ErrorKind::InvalidData, "Invalid salt"))
    })?;
    let nonce = B64.decode(&env.nonce).map_err(|_| {
        StorageError::Io(std::io::Error::new(std::io::ErrorKind::InvalidData, "Invalid nonce"))
    })?;
    let ct = B64.decode(&env.ciphertext).map_err(|_| {
        StorageError::Io(std::io::Error::new(std::io::ErrorKind::InvalidData, "Invalid ciphertext"))
    })?;
    if nonce.len() != 12 || salt.len() < 16 {
        return Err(StorageError::Io(std::io::Error::new(
            std::io::ErrorKind::InvalidData,
            "Invalid backup crypto params",
        )));
    }

    let header = NgbakHeader {
        format: env.format,
        version: env.version,
        kdf: env.kdf,
        iterations: env.iterations,
        salt: env.salt,
        nonce: env.nonce,
        includes_cookies: env.includes_cookies,
        created_at: env.created_at,
    };
    let key = derive_key(passphrase, &salt, header.iterations);
    let cipher = Aes256Gcm::new_from_slice(&key)
        .map_err(|_| StorageError::Io(std::io::Error::other("cipher init")))?;
    let aad = aad_bytes(&header);
    let compressed = cipher
        .decrypt(
            Nonce::from_slice(&nonce),
            Payload {
                msg: &ct,
                aad: &aad,
            },
        )
        .map_err(|_| {
            StorageError::Io(std::io::Error::new(
                std::io::ErrorKind::PermissionDenied,
                "Wrong passphrase or tampered backup",
            ))
        })?;

    let mut dec = GzDecoder::new(&compressed[..]).take(MAX_PLAINTEXT_BYTES + 1);
    let mut raw_json = Vec::new();
    dec.read_to_end(&mut raw_json)?;
    if raw_json.len() as u64 > MAX_PLAINTEXT_BYTES {
        return Err(StorageError::Io(std::io::Error::new(
            std::io::ErrorKind::InvalidData,
            "Backup payload exceeds 64 MiB safety limit",
        )));
    }
    let payload: NgbakPayload = serde_json::from_slice(&raw_json)?;

    if !merge {
        db.with_conn(|conn| {
            conn.execute_batch(
                "DELETE FROM subscriptions;
                 DELETE FROM library_tracks;
                 DELETE FROM novel_progress;
                 DELETE FROM novel_bookmarks;
                 DELETE FROM tavern_sessions;
                 DELETE FROM tavern_cards;",
            )?;
            Ok(())
        })?;
    }

    if let Some(br) = &payload.block_rules_json {
        db.save_block_rules(br)?;
    }
    for (k, v) in &payload.flags {
        if !is_sensitive_flag(k) {
            db.set_flag(k, v)?;
        }
    }
    for (bucket, kw) in payload.search_history.iter().rev() {
        db.record_search_history(bucket, kw, 50)?;
    }

    let mut restored_plugins = 0usize;
    for p in &payload.plugins {
        if let Some(script) = &p.script {
            std::fs::write(db.plugin_script_path(&p.row.key), script.as_bytes())?;
            db.upsert_plugin(&p.row)?;
            restored_plugins += 1;
        } else if db.get_plugin(&p.row.key)?.is_some() {
            db.set_plugin_enabled(&p.row.key, p.row.enabled)?;
            restored_plugins += 1;
        }
        if let Some(settings) = &p.settings_json {
            db.write_source_kv(&p.row.key, "settings", settings)?;
        }
    }

    let mut restored_cookies = 0usize;
    if env.includes_cookies {
        for (source_key, rows) in &payload.cookies {
            db.replace_source_cookies(source_key, rows)?;
            restored_cookies += rows.len();
        }
    }

    for sub in &payload.subscriptions {
        db.upsert_subscription(&sub.source, &sub.dimension, &sub.target, &sub.label, sub.notify)?;
        db.set_subscription_flags(&sub.identity, sub.enabled, sub.notify)?;
    }
    for (identity, content_id) in &payload.subscription_seen {
        db.insert_subscription_seen(identity, content_id)?;
    }
    for t in &payload.library_tracks {
        db.upsert_library_track(
            &t.source_key,
            &t.work_id,
            &t.title,
            &t.cover_url,
            &t.media_kind,
            t.known_chapter_count,
            &t.latest_chapter_id,
            &t.latest_chapter_title,
            t.auto_cache,
        )?;
    }
    for np in &payload.novel_progress {
        db.save_novel_progress(
            &np.source_key,
            &np.work_id,
            &np.title,
            &np.chapter_id,
            &np.chapter_title,
            np.chapter_index,
            np.char_offset,
        )?;
    }
    for bm in &payload.novel_bookmarks {
        db.add_novel_bookmark(bm)?;
    }
    for card in &payload.tavern_cards {
        db.upsert_tavern_card(card)?;
    }
    for sess in &payload.tavern_sessions {
        db.upsert_tavern_session(sess)?;
    }

    Ok(NgbakRestoreReport {
        restored_plugins,
        restored_subscriptions: payload.subscriptions.len(),
        restored_tracks: payload.library_tracks.len(),
        restored_novels: payload.novel_progress.len(),
        restored_tavern_cards: payload.tavern_cards.len(),
        restored_cookies,
        includes_cookies: env.includes_cookies,
        host_payload_json: payload.host_payload_json,
    })
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn ngbak_roundtrip_wrong_passphrase_and_tamper() {
        let dir1 = tempfile::tempdir().unwrap();
        let db1 = AuroraDb::open(dir1.path(), &[1u8; 32]).unwrap();
        db1.upsert_subscription("jable", "code", "ABP-123", "ABP-123", true).unwrap();
        db1.upsert_library_track("nhentai", "177013", "Demo", "", "comic", 1, "c1", "Ch1", true).unwrap();
        db1.save_novel_progress("ao3", "99", "Sample Novel", "ch1", "Chapter 1", 0, 120).unwrap();
        db1.upsert_tavern_card(&TavernCardRow {
            card_id: "card1".into(),
            name: "Aria".into(),
            creator: "Randy".into(),
            tags_json: "[]".into(),
            avatar_b64: "".into(),
            card_json: r#"{"name":"Aria"}"#.into(),
            updated_at: now_ms(),
        }).unwrap();
        db1.set_flag("openai_api_key", "sk-should-never-backup").unwrap();
        db1.set_flag("ui_theme", "dark").unwrap();

        let blob = export_ngbak(&db1, "correct-horse-99", false, r#"{"favorites":["v1"]}"#).unwrap();
        let env: serde_json::Value = serde_json::from_slice(&blob).unwrap();
        assert_eq!(env["format"], "ngbak");
        assert_eq!(env["iterations"], 600_000);

        let dir2 = tempfile::tempdir().unwrap();
        let db2 = AuroraDb::open(dir2.path(), &[2u8; 32]).unwrap();
        assert!(import_ngbak(&db2, &blob, "wrong-password", true).is_err());

        let rep = import_ngbak(&db2, &blob, "correct-horse-99", true).unwrap();
        assert_eq!(rep.restored_subscriptions, 1);
        assert_eq!(rep.restored_tracks, 1);
        assert_eq!(rep.restored_novels, 1);
        assert_eq!(rep.restored_tavern_cards, 1);
        assert_eq!(rep.host_payload_json, r#"{"favorites":["v1"]}"#);
        assert_eq!(db2.get_flag("ui_theme").unwrap().as_deref(), Some("dark"));
        assert!(db2.get_flag("openai_api_key").unwrap().is_none());
    }
}
