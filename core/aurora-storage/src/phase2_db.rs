use crate::db::{now_ms, AuroraDb, StorageError};
use rusqlite::{params, OptionalExtension};
use serde::{Deserialize, Serialize};
use sha2::{Digest, Sha256};

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct SubscriptionRow {
    pub identity: String,
    pub source: String,
    pub dimension: String,
    pub target: String,
    pub label: String,
    pub enabled: bool,
    pub notify: bool,
    pub created_at: i64,
    pub baseline: bool,
    pub seen_count: i64,
    pub last_success: i64,
    pub next_due: i64,
    pub failures: i64,
    pub error_code: String,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct SubscriptionCheckItem {
    pub content_id: String,
    pub title: String,
    pub route: String,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct SubscriptionEventRow {
    pub event_key: String,
    pub source: String,
    pub content_id: String,
    pub identity: String,
    pub title: String,
    pub route: String,
    pub created_at: i64,
    pub unread: bool,
    pub notify: bool,
    pub delivered: bool,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct LibraryTrackRow {
    pub track_key: String,
    pub source_key: String,
    pub work_id: String,
    pub title: String,
    pub cover_url: String,
    pub media_kind: String,
    pub known_chapter_count: i64,
    pub latest_chapter_id: String,
    pub latest_chapter_title: String,
    pub unread_chapters: i64,
    pub auto_cache: bool,
    pub last_checked_ms: i64,
    pub updated_at: i64,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct NovelProgressRow {
    pub work_key: String,
    pub source_key: String,
    pub work_id: String,
    pub title: String,
    pub chapter_id: String,
    pub chapter_title: String,
    pub chapter_index: i64,
    pub char_offset: i64,
    pub updated_at: i64,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct NovelBookmarkRow {
    pub bookmark_id: String,
    pub work_key: String,
    pub chapter_id: String,
    pub chapter_title: String,
    pub char_offset: i64,
    pub snippet: String,
    pub note: String,
    pub created_at: i64,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct TavernCardRow {
    pub card_id: String,
    pub name: String,
    pub creator: String,
    pub tags_json: String,
    pub avatar_b64: String,
    pub card_json: String,
    pub updated_at: i64,
}

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct TavernSessionRow {
    pub session_id: String,
    pub card_id: String,
    pub title: String,
    pub user_name: String,
    pub messages_json: String,
    pub updated_at: i64,
}

pub fn subscription_identity(source: &str, dimension: &str, target: &str) -> String {
    let mut hasher = Sha256::new();
    hasher.update(source.as_bytes());
    hasher.update(b"\0");
    hasher.update(dimension.as_bytes());
    hasher.update(b"\0");
    hasher.update(target.as_bytes());
    hex::encode(hasher.finalize())
}

pub fn event_dedup_key(source: &str, content_id: &str) -> String {
    let mut hasher = Sha256::new();
    hasher.update(source.as_bytes());
    hasher.update(b"\0");
    hasher.update(content_id.as_bytes());
    hex::encode(hasher.finalize())
}

impl AuroraDb {
    // ---- Subscriptions (5-table state machine) ----

    pub fn upsert_subscription(
        &self,
        source: &str,
        dimension: &str,
        target: &str,
        label: &str,
        notify: bool,
    ) -> Result<String, StorageError> {
        let identity = subscription_identity(source, dimension, target);
        let ts = now_ms();
        self.with_conn(|conn| {
            let tx = conn.transaction()?;
            tx.execute(
                "INSERT INTO subscriptions (identity, source, dimension, target, label, enabled, notify, created_at)
                 VALUES (?1, ?2, ?3, ?4, ?5, 1, ?6, ?7)
                 ON CONFLICT(source, dimension, target) DO UPDATE SET
                   label = excluded.label,
                   notify = excluded.notify,
                   enabled = 1",
                params![identity, source, dimension, target, label, if notify { 1i64 } else { 0i64 }, ts],
            )?;
            tx.execute(
                "INSERT OR IGNORE INTO subscription_checks (identity, next_due) VALUES (?1, 0)",
                [&identity],
            )?;
            tx.commit()?;
            Ok(identity)
        })
    }

    pub fn list_subscriptions(&self) -> Result<Vec<SubscriptionRow>, StorageError> {
        self.with_conn(|conn| {
            let mut stmt = conn.prepare(
                "SELECT s.identity, s.source, s.dimension, s.target, s.label, s.enabled, s.notify, s.created_at,
                        COALESCE(c.baseline, 0), COALESCE(c.seen_count, 0), COALESCE(c.last_success, 0),
                        COALESCE(c.next_due, 0), COALESCE(c.failures, 0), COALESCE(c.error_code, '')
                 FROM subscriptions s
                 LEFT JOIN subscription_checks c ON c.identity = s.identity
                 ORDER BY s.created_at DESC, s.identity ASC",
            )?;
            let rows = stmt
                .query_map([], |r| {
                    Ok(SubscriptionRow {
                        identity: r.get(0)?,
                        source: r.get(1)?,
                        dimension: r.get(2)?,
                        target: r.get(3)?,
                        label: r.get(4)?,
                        enabled: r.get::<_, i64>(5)? != 0,
                        notify: r.get::<_, i64>(6)? != 0,
                        created_at: r.get(7)?,
                        baseline: r.get::<_, i64>(8)? != 0,
                        seen_count: r.get(9)?,
                        last_success: r.get(10)?,
                        next_due: r.get(11)?,
                        failures: r.get(12)?,
                        error_code: r.get(13)?,
                    })
                })?
                .collect::<rusqlite::Result<Vec<_>>>()?;
            Ok(rows)
        })
    }

    pub fn set_subscription_flags(
        &self,
        identity: &str,
        enabled: bool,
        notify: bool,
    ) -> Result<(), StorageError> {
        self.with_conn(|conn| {
            conn.execute(
                "UPDATE subscriptions SET enabled = ?2, notify = ?3 WHERE identity = ?1",
                params![identity, if enabled { 1i64 } else { 0i64 }, if notify { 1i64 } else { 0i64 }],
            )?;
            Ok(())
        })
    }

    pub fn delete_subscription(&self, identity: &str) -> Result<(), StorageError> {
        self.with_conn(|conn| {
            let tx = conn.transaction()?;
            tx.execute("DELETE FROM subscriptions WHERE identity = ?1", [identity])?;
            // Clean up orphan events that no longer map to any active subscription target.
            tx.execute(
                "DELETE FROM subscription_events
                 WHERE event_key NOT IN (SELECT DISTINCT event_key FROM subscription_event_targets)",
                [],
            )?;
            tx.commit()?;
            Ok(())
        })
    }

    pub fn try_acquire_subscription_lease(
        &self,
        identity: &str,
        owner: &str,
        now: i64,
        lease_ms: i64,
    ) -> Result<bool, StorageError> {
        self.with_conn(|conn| {
            let changed = conn.execute(
                "UPDATE subscription_checks
                 SET lease_owner = ?2, lease_until = ?3
                 WHERE identity = ?1 AND (lease_until <= ?4 OR lease_owner = '' OR lease_owner = ?2)",
                params![identity, owner, now + lease_ms, now],
            )?;
            Ok(changed > 0)
        })
    }

    /// Commits a successful subscription check.
    /// First check (`baseline == 0`) seeds `subscription_seen` silently without raising events.
    /// Subsequent checks deduplicate events across subscriptions via `sha256(source\0content_id)`.
    pub fn record_subscription_check_success(
        &self,
        identity: &str,
        source: &str,
        notify: bool,
        items: &[SubscriptionCheckItem],
        next_interval_ms: i64,
    ) -> Result<usize, StorageError> {
        let ts = now_ms();
        self.with_conn(|conn| {
            let tx = conn.transaction()?;
            let prev_baseline: i64 = tx
                .query_row(
                    "SELECT baseline FROM subscription_checks WHERE identity = ?1",
                    [identity],
                    |r| r.get(0),
                )
                .optional()?
                .unwrap_or(0);

            let mut new_events = 0usize;
            for (idx, item) in items.iter().enumerate() {
                if item.content_id.trim().is_empty() {
                    continue;
                }
                let inserted_seen = tx.execute(
                    "INSERT OR IGNORE INTO subscription_seen (identity, content_id) VALUES (?1, ?2)",
                    params![identity, item.content_id],
                )?;
                if prev_baseline != 0 && inserted_seen > 0 {
                    let ekey = event_dedup_key(source, &item.content_id);
                    let ev_ts = ts - idx as i64;
                    let ev_inserted = tx.execute(
                        "INSERT OR IGNORE INTO subscription_events
                         (event_key, source, content_id, identity, title, route, created_at, unread, notification_id, notify, delivered, attempts, next_attempt)
                         VALUES (?1, ?2, ?3, ?4, ?5, ?6, ?7, 1, 0, ?8, 0, 0, 0)",
                        params![
                            ekey,
                            source,
                            item.content_id,
                            identity,
                            item.title,
                            item.route,
                            ev_ts,
                            if notify { 1i64 } else { 0i64 },
                        ],
                    )?;
                    tx.execute(
                        "INSERT OR IGNORE INTO subscription_event_targets (event_key, identity) VALUES (?1, ?2)",
                        params![ekey, identity],
                    )?;
                    if ev_inserted > 0 {
                        new_events += 1;
                    }
                }
            }

            let seen_count: i64 = tx.query_row(
                "SELECT COUNT(*) FROM subscription_seen WHERE identity = ?1",
                [identity],
                |r| r.get(0),
            )?;
            tx.execute(
                "INSERT INTO subscription_checks (identity, baseline, seen_count, last_success, next_due, failures, error_code, lease_owner, lease_until)
                 VALUES (?1, 1, ?2, ?3, ?4, 0, '', '', 0)
                 ON CONFLICT(identity) DO UPDATE SET
                   baseline = 1,
                   seen_count = excluded.seen_count,
                   last_success = excluded.last_success,
                   next_due = excluded.next_due,
                   failures = 0,
                   error_code = '',
                   lease_owner = '',
                   lease_until = 0",
                params![identity, seen_count, ts, ts + next_interval_ms.max(60_000)],
            )?;
            tx.commit()?;
            Ok(new_events)
        })
    }

    pub fn record_subscription_check_failure(
        &self,
        identity: &str,
        error_code: &str,
    ) -> Result<(), StorageError> {
        let ts = now_ms();
        self.with_conn(|conn| {
            let prev_failures: i64 = conn
                .query_row(
                    "SELECT failures FROM subscription_checks WHERE identity = ?1",
                    [identity],
                    |r| r.get(0),
                )
                .optional()?
                .unwrap_or(0);
            let failures = prev_failures + 1;
            let shift = (failures - 1).clamp(0, 8) as u32;
            let backoff_ms = (15 * 60_000i64).saturating_mul(1i64 << shift).min(24 * 3_600_000i64);
            conn.execute(
                "UPDATE subscription_checks
                 SET failures = ?2, error_code = ?3, next_due = ?4, lease_owner = '', lease_until = 0
                 WHERE identity = ?1",
                params![identity, failures, error_code, ts + backoff_ms],
            )?;
            Ok(())
        })
    }

    pub fn list_subscription_events(
        &self,
        unread_only: bool,
        limit: usize,
        before_ms: Option<i64>,
    ) -> Result<Vec<SubscriptionEventRow>, StorageError> {
        self.with_conn(|conn| {
            let sql = match (unread_only, before_ms.is_some()) {
                (true, true) => "SELECT event_key, source, content_id, identity, title, route, created_at, unread, notify, delivered FROM subscription_events WHERE unread = 1 AND created_at < ?1 ORDER BY created_at DESC, event_key ASC LIMIT ?2",
                (true, false) => "SELECT event_key, source, content_id, identity, title, route, created_at, unread, notify, delivered FROM subscription_events WHERE unread = 1 ORDER BY created_at DESC, event_key ASC LIMIT ?1",
                (false, true) => "SELECT event_key, source, content_id, identity, title, route, created_at, unread, notify, delivered FROM subscription_events WHERE created_at < ?1 ORDER BY created_at DESC, event_key ASC LIMIT ?2",
                (false, false) => "SELECT event_key, source, content_id, identity, title, route, created_at, unread, notify, delivered FROM subscription_events ORDER BY created_at DESC, event_key ASC LIMIT ?1",
            };
            let mut stmt = conn.prepare(sql)?;
            let map_row = |r: &rusqlite::Row<'_>| {
                Ok(SubscriptionEventRow {
                    event_key: r.get(0)?,
                    source: r.get(1)?,
                    content_id: r.get(2)?,
                    identity: r.get(3)?,
                    title: r.get(4)?,
                    route: r.get(5)?,
                    created_at: r.get(6)?,
                    unread: r.get::<_, i64>(7)? != 0,
                    notify: r.get::<_, i64>(8)? != 0,
                    delivered: r.get::<_, i64>(9)? != 0,
                })
            };
            let lim = limit.clamp(1, 200) as i64;
            let rows = if let Some(b) = before_ms {
                stmt.query_map(params![b, lim], map_row)?
                    .collect::<rusqlite::Result<Vec<_>>>()?
            } else {
                stmt.query_map(params![lim], map_row)?
                    .collect::<rusqlite::Result<Vec<_>>>()?
            };
            Ok(rows)
        })
    }

    pub fn unread_subscription_event_count(&self) -> Result<i64, StorageError> {
        self.with_conn(|conn| {
            conn.query_row("SELECT COUNT(*) FROM subscription_events WHERE unread = 1", [], |r| r.get(0))
                .map_err(Into::into)
        })
    }

    pub fn mark_subscription_event_read(&self, event_key: &str) -> Result<(), StorageError> {
        self.with_conn(|conn| {
            conn.execute("UPDATE subscription_events SET unread = 0 WHERE event_key = ?1", [event_key])?;
            Ok(())
        })
    }

    pub fn mark_all_subscription_events_read(&self) -> Result<(), StorageError> {
        self.with_conn(|conn| {
            conn.execute("UPDATE subscription_events SET unread = 0 WHERE unread = 1", [])?;
            Ok(())
        })
    }

    pub fn pop_undelivered_notifications(&self, limit: usize) -> Result<Vec<SubscriptionEventRow>, StorageError> {
        self.with_conn(|conn| {
            let tx = conn.transaction()?;
            let rows = {
                let mut stmt = tx.prepare(
                    "SELECT event_key, source, content_id, identity, title, route, created_at, unread, notify, delivered
                     FROM subscription_events
                     WHERE notify = 1 AND delivered = 0 AND unread = 1
                     ORDER BY created_at DESC LIMIT ?1",
                )?;
                let collected = stmt
                    .query_map([limit.clamp(1, 20) as i64], |r| {
                        Ok(SubscriptionEventRow {
                            event_key: r.get(0)?,
                            source: r.get(1)?,
                            content_id: r.get(2)?,
                            identity: r.get(3)?,
                            title: r.get(4)?,
                            route: r.get(5)?,
                            created_at: r.get(6)?,
                            unread: r.get::<_, i64>(7)? != 0,
                            notify: r.get::<_, i64>(8)? != 0,
                            delivered: r.get::<_, i64>(9)? != 0,
                        })
                    })?
                    .collect::<rusqlite::Result<Vec<_>>>()?;
                collected
            };
            for ev in &rows {
                tx.execute(
                    "UPDATE subscription_events SET delivered = 1 WHERE event_key = ?1",
                    [&ev.event_key],
                )?;
            }
            tx.commit()?;
            Ok(rows)
        })
    }

    pub(crate) fn list_subscription_seen_pairs(&self) -> Result<Vec<(String, String)>, StorageError> {
        self.with_conn(|conn| {
            let mut stmt = conn.prepare("SELECT identity, content_id FROM subscription_seen")?;
            let rows = stmt
                .query_map([], |r| Ok((r.get(0)?, r.get(1)?)))?
                .collect::<rusqlite::Result<Vec<_>>>()?;
            Ok(rows)
        })
    }

    pub(crate) fn insert_subscription_seen(&self, identity: &str, content_id: &str) -> Result<(), StorageError> {
        self.with_conn(|conn| {
            conn.execute(
                "INSERT OR IGNORE INTO subscription_seen (identity, content_id) VALUES (?1, ?2)",
                params![identity, content_id],
            )?;
            Ok(())
        })
    }

    // ---- Library Series Tracking ----

    #[allow(clippy::too_many_arguments)]
    pub fn upsert_library_track(
        &self,
        source_key: &str,
        work_id: &str,
        title: &str,
        cover_url: &str,
        media_kind: &str,
        known_chapter_count: i64,
        latest_chapter_id: &str,
        latest_chapter_title: &str,
        auto_cache: bool,
    ) -> Result<String, StorageError> {
        let track_key = format!("{source_key}:{work_id}");
        let ts = now_ms();
        self.with_conn(|conn| {
            conn.execute(
                "INSERT INTO library_tracks (
                    track_key, source_key, work_id, title, cover_url, media_kind,
                    known_chapter_count, latest_chapter_id, latest_chapter_title,
                    unread_chapters, auto_cache, last_checked_ms, updated_at
                 ) VALUES (?1,?2,?3,?4,?5,?6,?7,?8,?9,0,?10,?11,?11)
                 ON CONFLICT(source_key, work_id) DO UPDATE SET
                    title = excluded.title,
                    cover_url = excluded.cover_url,
                    auto_cache = excluded.auto_cache,
                    updated_at = excluded.updated_at",
                params![
                    track_key,
                    source_key,
                    work_id,
                    title,
                    cover_url,
                    media_kind,
                    known_chapter_count,
                    latest_chapter_id,
                    latest_chapter_title,
                    if auto_cache { 1i64 } else { 0i64 },
                    ts,
                ],
            )?;
            Ok(track_key)
        })
    }

    pub fn list_library_tracks(&self) -> Result<Vec<LibraryTrackRow>, StorageError> {
        self.with_conn(|conn| {
            let mut stmt = conn.prepare(
                "SELECT track_key, source_key, work_id, title, cover_url, media_kind,
                        known_chapter_count, latest_chapter_id, latest_chapter_title,
                        unread_chapters, auto_cache, last_checked_ms, updated_at
                 FROM library_tracks ORDER BY unread_chapters DESC, updated_at DESC",
            )?;
            let rows = stmt
                .query_map([], |r| {
                    Ok(LibraryTrackRow {
                        track_key: r.get(0)?,
                        source_key: r.get(1)?,
                        work_id: r.get(2)?,
                        title: r.get(3)?,
                        cover_url: r.get(4)?,
                        media_kind: r.get(5)?,
                        known_chapter_count: r.get(6)?,
                        latest_chapter_id: r.get(7)?,
                        latest_chapter_title: r.get(8)?,
                        unread_chapters: r.get(9)?,
                        auto_cache: r.get::<_, i64>(10)? != 0,
                        last_checked_ms: r.get(11)?,
                        updated_at: r.get(12)?,
                    })
                })?
                .collect::<rusqlite::Result<Vec<_>>>()?;
            Ok(rows)
        })
    }

    pub fn remove_library_track(&self, track_key: &str) -> Result<(), StorageError> {
        self.with_conn(|conn| {
            conn.execute("DELETE FROM library_tracks WHERE track_key = ?1", [track_key])?;
            Ok(())
        })
    }

    pub fn mark_library_track_read(&self, track_key: &str) -> Result<(), StorageError> {
        self.with_conn(|conn| {
            conn.execute(
                "UPDATE library_tracks SET unread_chapters = 0, updated_at = ?2 WHERE track_key = ?1",
                params![track_key, now_ms()],
            )?;
            Ok(())
        })
    }

    pub fn set_library_track_auto_cache(&self, track_key: &str, auto_cache: bool) -> Result<(), StorageError> {
        self.with_conn(|conn| {
            conn.execute(
                "UPDATE library_tracks SET auto_cache = ?2, updated_at = ?3 WHERE track_key = ?1",
                params![track_key, if auto_cache { 1i64 } else { 0i64 }, now_ms()],
            )?;
            Ok(())
        })
    }

    pub fn update_library_track_chapters(
        &self,
        track_key: &str,
        new_count: i64,
        latest_chapter_id: &str,
        latest_chapter_title: &str,
    ) -> Result<i64, StorageError> {
        let ts = now_ms();
        self.with_conn(|conn| {
            let prev: Option<(i64, i64)> = conn
                .query_row(
                    "SELECT known_chapter_count, unread_chapters FROM library_tracks WHERE track_key = ?1",
                    [track_key],
                    |r| Ok((r.get(0)?, r.get(1)?)),
                )
                .optional()?;
            let Some((old_count, old_unread)) = prev else {
                return Ok(0);
            };
            let delta = (new_count - old_count).max(0);
            let next_count = new_count.max(old_count);
            conn.execute(
                "UPDATE library_tracks
                 SET known_chapter_count = ?2, latest_chapter_id = ?3, latest_chapter_title = ?4,
                     unread_chapters = ?5, last_checked_ms = ?6, updated_at = ?6
                 WHERE track_key = ?1",
                params![track_key, next_count, latest_chapter_id, latest_chapter_title, old_unread + delta, ts],
            )?;
            Ok(delta)
        })
    }

    // ---- Novel Progress & Bookmarks ----

    #[allow(clippy::too_many_arguments)]
    pub fn save_novel_progress(
        &self,
        source_key: &str,
        work_id: &str,
        title: &str,
        chapter_id: &str,
        chapter_title: &str,
        chapter_index: i64,
        char_offset: i64,
    ) -> Result<(), StorageError> {
        let work_key = format!("{source_key}:{work_id}");
        self.with_conn(|conn| {
            conn.execute(
                "INSERT INTO novel_progress (work_key, source_key, work_id, title, chapter_id, chapter_title, chapter_index, char_offset, updated_at)
                 VALUES (?1,?2,?3,?4,?5,?6,?7,?8,?9)
                 ON CONFLICT(work_key) DO UPDATE SET
                   title = excluded.title,
                   chapter_id = excluded.chapter_id,
                   chapter_title = excluded.chapter_title,
                   chapter_index = excluded.chapter_index,
                   char_offset = excluded.char_offset,
                   updated_at = excluded.updated_at",
                params![work_key, source_key, work_id, title, chapter_id, chapter_title, chapter_index, char_offset, now_ms()],
            )?;
            Ok(())
        })
    }

    pub fn get_novel_progress(&self, work_key: &str) -> Result<Option<NovelProgressRow>, StorageError> {
        self.with_conn(|conn| {
            conn.query_row(
                "SELECT work_key, source_key, work_id, title, chapter_id, chapter_title, chapter_index, char_offset, updated_at
                 FROM novel_progress WHERE work_key = ?1",
                [work_key],
                |r| {
                    Ok(NovelProgressRow {
                        work_key: r.get(0)?,
                        source_key: r.get(1)?,
                        work_id: r.get(2)?,
                        title: r.get(3)?,
                        chapter_id: r.get(4)?,
                        chapter_title: r.get(5)?,
                        chapter_index: r.get(6)?,
                        char_offset: r.get(7)?,
                        updated_at: r.get(8)?,
                    })
                },
            )
            .optional()
            .map_err(Into::into)
        })
    }

    pub fn list_recent_novels(&self, limit: usize) -> Result<Vec<NovelProgressRow>, StorageError> {
        self.with_conn(|conn| {
            let mut stmt = conn.prepare(
                "SELECT work_key, source_key, work_id, title, chapter_id, chapter_title, chapter_index, char_offset, updated_at
                 FROM novel_progress ORDER BY updated_at DESC LIMIT ?1",
            )?;
            let rows = stmt
                .query_map([limit.clamp(1, 100) as i64], |r| {
                    Ok(NovelProgressRow {
                        work_key: r.get(0)?,
                        source_key: r.get(1)?,
                        work_id: r.get(2)?,
                        title: r.get(3)?,
                        chapter_id: r.get(4)?,
                        chapter_title: r.get(5)?,
                        chapter_index: r.get(6)?,
                        char_offset: r.get(7)?,
                        updated_at: r.get(8)?,
                    })
                })?
                .collect::<rusqlite::Result<Vec<_>>>()?;
            Ok(rows)
        })
    }

    pub fn add_novel_bookmark(&self, row: &NovelBookmarkRow) -> Result<(), StorageError> {
        self.with_conn(|conn| {
            conn.execute(
                "INSERT OR REPLACE INTO novel_bookmarks (bookmark_id, work_key, chapter_id, chapter_title, char_offset, snippet, note, created_at)
                 VALUES (?1,?2,?3,?4,?5,?6,?7,?8)",
                params![row.bookmark_id, row.work_key, row.chapter_id, row.chapter_title, row.char_offset, row.snippet, row.note, row.created_at],
            )?;
            Ok(())
        })
    }

    pub fn list_novel_bookmarks(&self, work_key: Option<&str>) -> Result<Vec<NovelBookmarkRow>, StorageError> {
        self.with_conn(|conn| {
            let map_row = |r: &rusqlite::Row<'_>| {
                Ok(NovelBookmarkRow {
                    bookmark_id: r.get(0)?,
                    work_key: r.get(1)?,
                    chapter_id: r.get(2)?,
                    chapter_title: r.get(3)?,
                    char_offset: r.get(4)?,
                    snippet: r.get(5)?,
                    note: r.get(6)?,
                    created_at: r.get(7)?,
                })
            };
            if let Some(wk) = work_key {
                let mut stmt = conn.prepare(
                    "SELECT bookmark_id, work_key, chapter_id, chapter_title, char_offset, snippet, note, created_at
                     FROM novel_bookmarks WHERE work_key = ?1 ORDER BY created_at DESC",
                )?;
                let rows = stmt.query_map([wk], map_row)?.collect::<rusqlite::Result<Vec<_>>>()?;
                Ok(rows)
            } else {
                let mut stmt = conn.prepare(
                    "SELECT bookmark_id, work_key, chapter_id, chapter_title, char_offset, snippet, note, created_at
                     FROM novel_bookmarks ORDER BY created_at DESC LIMIT 200",
                )?;
                let rows = stmt.query_map([], map_row)?.collect::<rusqlite::Result<Vec<_>>>()?;
                Ok(rows)
            }
        })
    }

    pub fn delete_novel_bookmark(&self, bookmark_id: &str) -> Result<(), StorageError> {
        self.with_conn(|conn| {
            conn.execute("DELETE FROM novel_bookmarks WHERE bookmark_id = ?1", [bookmark_id])?;
            Ok(())
        })
    }

    // ---- AI Tavern Cards & Sessions ----

    pub fn upsert_tavern_card(&self, row: &TavernCardRow) -> Result<(), StorageError> {
        self.with_conn(|conn| {
            conn.execute(
                "INSERT INTO tavern_cards (card_id, name, creator, tags_json, avatar_b64, card_json, updated_at)
                 VALUES (?1,?2,?3,?4,?5,?6,?7)
                 ON CONFLICT(card_id) DO UPDATE SET
                   name = excluded.name,
                   creator = excluded.creator,
                   tags_json = excluded.tags_json,
                   avatar_b64 = excluded.avatar_b64,
                   card_json = excluded.card_json,
                   updated_at = excluded.updated_at",
                params![row.card_id, row.name, row.creator, row.tags_json, row.avatar_b64, row.card_json, row.updated_at],
            )?;
            Ok(())
        })
    }

    pub fn list_tavern_cards(&self) -> Result<Vec<TavernCardRow>, StorageError> {
        self.with_conn(|conn| {
            let mut stmt = conn.prepare(
                "SELECT card_id, name, creator, tags_json, avatar_b64, card_json, updated_at
                 FROM tavern_cards ORDER BY updated_at DESC",
            )?;
            let rows = stmt
                .query_map([], |r| {
                    Ok(TavernCardRow {
                        card_id: r.get(0)?,
                        name: r.get(1)?,
                        creator: r.get(2)?,
                        tags_json: r.get(3)?,
                        avatar_b64: r.get(4)?,
                        card_json: r.get(5)?,
                        updated_at: r.get(6)?,
                    })
                })?
                .collect::<rusqlite::Result<Vec<_>>>()?;
            Ok(rows)
        })
    }

    pub fn get_tavern_card(&self, card_id: &str) -> Result<Option<TavernCardRow>, StorageError> {
        self.with_conn(|conn| {
            conn.query_row(
                "SELECT card_id, name, creator, tags_json, avatar_b64, card_json, updated_at
                 FROM tavern_cards WHERE card_id = ?1",
                [card_id],
                |r| {
                    Ok(TavernCardRow {
                        card_id: r.get(0)?,
                        name: r.get(1)?,
                        creator: r.get(2)?,
                        tags_json: r.get(3)?,
                        avatar_b64: r.get(4)?,
                        card_json: r.get(5)?,
                        updated_at: r.get(6)?,
                    })
                },
            )
            .optional()
            .map_err(Into::into)
        })
    }

    pub fn delete_tavern_card(&self, card_id: &str) -> Result<(), StorageError> {
        self.with_conn(|conn| {
            conn.execute("DELETE FROM tavern_cards WHERE card_id = ?1", [card_id])?;
            Ok(())
        })
    }

    pub fn upsert_tavern_session(&self, row: &TavernSessionRow) -> Result<(), StorageError> {
        self.with_conn(|conn| {
            conn.execute(
                "INSERT INTO tavern_sessions (session_id, card_id, title, user_name, messages_json, updated_at)
                 VALUES (?1,?2,?3,?4,?5,?6)
                 ON CONFLICT(session_id) DO UPDATE SET
                   title = excluded.title,
                   user_name = excluded.user_name,
                   messages_json = excluded.messages_json,
                   updated_at = excluded.updated_at",
                params![row.session_id, row.card_id, row.title, row.user_name, row.messages_json, row.updated_at],
            )?;
            Ok(())
        })
    }

    pub fn list_tavern_sessions(&self, card_id: Option<&str>) -> Result<Vec<TavernSessionRow>, StorageError> {
        self.with_conn(|conn| {
            let map_row = |r: &rusqlite::Row<'_>| {
                Ok(TavernSessionRow {
                    session_id: r.get(0)?,
                    card_id: r.get(1)?,
                    title: r.get(2)?,
                    user_name: r.get(3)?,
                    messages_json: r.get(4)?,
                    updated_at: r.get(5)?,
                })
            };
            if let Some(cid) = card_id {
                let mut stmt = conn.prepare(
                    "SELECT session_id, card_id, title, user_name, messages_json, updated_at
                     FROM tavern_sessions WHERE card_id = ?1 ORDER BY updated_at DESC",
                )?;
                let rows = stmt.query_map([cid], map_row)?.collect::<rusqlite::Result<Vec<_>>>()?;
                Ok(rows)
            } else {
                let mut stmt = conn.prepare(
                    "SELECT session_id, card_id, title, user_name, messages_json, updated_at
                     FROM tavern_sessions ORDER BY updated_at DESC LIMIT 100",
                )?;
                let rows = stmt.query_map([], map_row)?.collect::<rusqlite::Result<Vec<_>>>()?;
                Ok(rows)
            }
        })
    }

    pub fn delete_tavern_session(&self, session_id: &str) -> Result<(), StorageError> {
        self.with_conn(|conn| {
            conn.execute("DELETE FROM tavern_sessions WHERE session_id = ?1", [session_id])?;
            Ok(())
        })
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn subscription_baseline_dedup_lease_and_backoff() {
        let dir = tempfile::tempdir().unwrap();
        let db = AuroraDb::open(dir.path(), &[11u8; 32]).unwrap();
        let id1 = db.upsert_subscription("nhentai", "search", "stockings", "丝袜", true).unwrap();
        let id2 = db.upsert_subscription("nhentai", "tag", "female:stockings", "丝袜标签", true).unwrap();
        assert!(db.try_acquire_subscription_lease(&id1, "w1", 1000, 60_000).unwrap());
        assert!(!db.try_acquire_subscription_lease(&id1, "w2", 2000, 60_000).unwrap());

        // First check seeds baseline silently (0 events).
        let seed_items = vec![SubscriptionCheckItem {
            content_id: "100".into(),
            title: "Old".into(),
            route: "nhentai:100".into(),
        }];
        assert_eq!(db.record_subscription_check_success(&id1, "nhentai", true, &seed_items, 3_600_000).unwrap(), 0);
        assert_eq!(db.record_subscription_check_success(&id2, "nhentai", true, &seed_items, 3_600_000).unwrap(), 0);

        // Second check adds one shared new work -> deduplicated across id1 and id2!
        let new_items = vec![
            SubscriptionCheckItem { content_id: "100".into(), title: "Old".into(), route: "nhentai:100".into() },
            SubscriptionCheckItem { content_id: "200".into(), title: "New Work".into(), route: "nhentai:200".into() },
        ];
        assert_eq!(db.record_subscription_check_success(&id1, "nhentai", true, &new_items, 3_600_000).unwrap(), 1);
        assert_eq!(db.record_subscription_check_success(&id2, "nhentai", true, &new_items, 3_600_000).unwrap(), 0);
        assert_eq!(db.unread_subscription_event_count().unwrap(), 1);

        let popped = db.pop_undelivered_notifications(5).unwrap();
        assert_eq!(popped.len(), 1);
        assert!(db.pop_undelivered_notifications(5).unwrap().is_empty());

        db.record_subscription_check_failure(&id1, "NETWORK").unwrap();
        let subs = db.list_subscriptions().unwrap();
        let s1 = subs.iter().find(|s| s.identity == id1).unwrap();
        assert_eq!(s1.failures, 1);
        assert_eq!(s1.error_code, "NETWORK");
    }
}
