use crate::db::{AuroraDb, InstalledPluginRow, StorageError};
use serde::{Deserialize, Serialize};
use std::io::Write;
use std::path::PathBuf;

/// Per-plugin atomic install/update rollback journal.
/// Written before replacing a script or row; cleared after commit.
/// Any leftover journal on startup rolls the plugin back cleanly.
#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct InstallJournal {
    pub key: String,
    pub previous_row: Option<InstalledPluginRow>,
    pub previous_script: Option<String>,
    pub previous_kv_settings: Option<String>,
    pub previous_kv_data: Option<String>,
}

fn journal_path(db: &AuroraDb, key: &str) -> PathBuf {
    db.root().join("journals").join(format!("plugin_install_{key}.json"))
}

pub fn write_journal(db: &AuroraDb, journal: &InstallJournal) -> Result<(), StorageError> {
    let target = journal_path(db, &journal.key);
    let parent = target.parent().unwrap();
    let bytes = serde_json::to_vec(journal)?;
    let mut tmp = tempfile::NamedTempFile::new_in(parent)?;
    tmp.write_all(&bytes)?;
    tmp.as_file().sync_all()?;
    tmp.persist(&target).map_err(|e| StorageError::Io(e.error))?;
    Ok(())
}

pub fn clear_journal(db: &AuroraDb, key: &str) -> Result<(), StorageError> {
    let target = journal_path(db, key);
    if target.exists() {
        std::fs::remove_file(target)?;
    }
    Ok(())
}

pub fn recover_pending_journals(db: &AuroraDb) -> Result<(), StorageError> {
    let dir = db.root().join("journals");
    if !dir.exists() {
        return Ok(());
    }
    for entry in std::fs::read_dir(&dir)? {
        let entry = entry?;
        let path = entry.path();
        let name = path.file_name().and_then(|n| n.to_str()).unwrap_or("");
        if !name.starts_with("plugin_install_") || !name.ends_with(".json") {
            continue;
        }
        let raw = match std::fs::read(&path) {
            Ok(b) => b,
            Err(_) => continue,
        };
        let Ok(journal) = serde_json::from_slice::<InstallJournal>(&raw) else {
            let _ = std::fs::remove_file(&path);
            continue;
        };
        let script_path = db.plugin_script_path(&journal.key);
        if let Some(prev_script) = &journal.previous_script {
            let _ = std::fs::write(&script_path, prev_script.as_bytes());
        } else if script_path.exists() {
            let _ = std::fs::remove_file(&script_path);
        }
        if let Some(prev_row) = &journal.previous_row {
            let _ = db.upsert_plugin(prev_row);
        } else {
            let _ = db.delete_plugin(&journal.key);
        }
        if let Some(prev_settings) = &journal.previous_kv_settings {
            let _ = db.write_source_kv(&journal.key, "settings", prev_settings);
        }
        if let Some(prev_data) = &journal.previous_kv_data {
            let _ = db.write_source_kv(&journal.key, "data", prev_data);
        }
        let _ = std::fs::remove_file(&path);
    }
    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn journal_recovers_previous_plugin_and_script_on_reopen() {
        let dir = tempfile::tempdir().unwrap();
        let key = [11u8; 32];
        {
            let db = AuroraDb::open(dir.path(), &key).unwrap();
            let old = InstalledPluginRow {
                key: "demo".into(),
                origin: "official".into(),
                version: "1.0.0".into(),
                api_version: 1,
                min_app_version: "2.19.0".into(),
                max_app_version: None,
                sha256: "a".repeat(64),
                url: "https://example.com/demo.js".into(),
                repository_url: None,
                enabled: true,
                sort_order: 0,
                category_override: None,
                install_generation: 1,
                manifest_json: "{}".into(),
                updated_at: 1,
            };
            db.upsert_plugin(&old).unwrap();
            std::fs::write(db.plugin_script_path("demo"), "old-script").unwrap();
            write_journal(
                &db,
                &InstallJournal {
                    key: "demo".into(),
                    previous_row: Some(old.clone()),
                    previous_script: Some("old-script".into()),
                    previous_kv_settings: None,
                    previous_kv_data: None,
                },
            )
            .unwrap();
            // Simulate crash after overwriting with broken version
            std::fs::write(db.plugin_script_path("demo"), "broken-script").unwrap();
            let mut broken = old;
            broken.version = "2.0.0".into();
            db.upsert_plugin(&broken).unwrap();
        }
        let reopened = AuroraDb::open(dir.path(), &key).unwrap();
        let restored = reopened.get_plugin("demo").unwrap().unwrap();
        assert_eq!(restored.version, "1.0.0");
        assert_eq!(std::fs::read_to_string(reopened.plugin_script_path("demo")).unwrap(), "old-script");
    }
}
