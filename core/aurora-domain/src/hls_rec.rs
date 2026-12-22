use regex::Regex;
use serde::{Deserialize, Serialize};
use std::sync::LazyLock;
use url::Url;

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct HlsSegment {
    pub sequence: u64,
    pub duration_ms: u64,
    pub url: String,
    pub map_url: Option<String>,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct ParsedHlsPlaylist {
    pub is_master: bool,
    pub ended: bool,
    pub media_sequence: u64,
    pub target_duration_ms: u64,
    pub encryption_method: String,
    pub unsupported_drm: bool,
    pub variant_url: Option<String>,
    pub segments: Vec<HlsSegment>,
}

static URI_ATTR_RE: LazyLock<Regex> =
    LazyLock::new(|| Regex::new(r#"URI="([^"]+)""#).unwrap());
static METHOD_ATTR_RE: LazyLock<Regex> =
    LazyLock::new(|| Regex::new(r#"METHOD=([A-Za-z0-9-]+)"#).unwrap());
static BANDWIDTH_RE: LazyLock<Regex> =
    LazyLock::new(|| Regex::new(r#"BANDWIDTH=(\d+)"#).unwrap());

fn resolve_url(base: &Url, raw: &str) -> Option<String> {
    let trimmed = raw.trim();
    if trimmed.is_empty() {
        return None;
    }
    base.join(trimmed).ok().map(|u| u.to_string())
}

/// Parses an HLS media (or master) playlist so the live recorder can poll and deduplicate
/// rolling `.ts` / fMP4 segments across volume boundaries without re-encoding.
pub fn parse_hls_media_playlist(base_url: &str, m3u8_text: &str) -> Result<ParsedHlsPlaylist, String> {
    let base = Url::parse(base_url).map_err(|e| format!("Invalid HLS base URL: {e}"))?;
    let text = m3u8_text.trim_start_matches('\u{feff}');
    if !text.contains("#EXTM3U") {
        return Err("Missing #EXTM3U header".into());
    }

    let mut media_sequence: u64 = 0;
    let mut target_duration_ms: u64 = 6_000;
    let mut ended = false;
    let mut current_map: Option<String> = None;
    let mut pending_duration_ms: Option<u64> = None;
    let mut encryption_method = "NONE".to_owned();
    let mut unsupported_drm = false;
    let mut segments = Vec::new();
    let mut seg_idx: u64 = 0;

    let mut is_master = false;
    let mut pending_bw: Option<u64> = None;
    let mut best_bw: u64 = 0;
    let mut best_variant: Option<String> = None;

    for raw_line in text.lines() {
        let line = raw_line.trim();
        if line.is_empty() {
            continue;
        }
        if let Some(rest) = line.strip_prefix("#EXT-X-MEDIA-SEQUENCE:") {
            media_sequence = rest.trim().parse::<u64>().unwrap_or(0);
            continue;
        }
        if let Some(rest) = line.strip_prefix("#EXT-X-TARGETDURATION:") {
            let secs = rest.trim().parse::<f64>().unwrap_or(6.0).max(0.5);
            target_duration_ms = (secs * 1000.0).round() as u64;
            continue;
        }
        if line == "#EXT-X-ENDLIST" {
            ended = true;
            continue;
        }
        if line.starts_with("#EXT-X-MAP:") {
            if let Some(cap) = URI_ATTR_RE.captures(line) {
                current_map = resolve_url(&base, &cap[1]);
            }
            continue;
        }
        if line.starts_with("#EXT-X-KEY:") {
            if let Some(cap) = METHOD_ATTR_RE.captures(line) {
                let m = cap[1].to_ascii_uppercase();
                encryption_method = m.clone();
                if m != "NONE" && m != "AES-128" {
                    unsupported_drm = true;
                }
            }
            continue;
        }
        if line.starts_with("#EXT-X-STREAM-INF:") {
            is_master = true;
            pending_bw = BANDWIDTH_RE
                .captures(line)
                .and_then(|c| c[1].parse::<u64>().ok())
                .or(Some(1));
            continue;
        }
        if let Some(rest) = line.strip_prefix("#EXTINF:") {
            let dur_part = rest.split(',').next().unwrap_or("0").trim();
            let secs = dur_part.parse::<f64>().unwrap_or(0.0).max(0.0);
            pending_duration_ms = Some((secs * 1000.0).round() as u64);
            continue;
        }
        if line.starts_with('#') {
            continue;
        }

        if is_master {
            if let Some(bw) = pending_bw.take() {
                if let Some(resolved) = resolve_url(&base, line) {
                    if best_variant.is_none() || bw >= best_bw {
                        best_bw = bw;
                        best_variant = Some(resolved);
                    }
                }
            }
        } else if let Some(dur_ms) = pending_duration_ms.take() {
            if let Some(resolved) = resolve_url(&base, line) {
                segments.push(HlsSegment {
                    sequence: media_sequence + seg_idx,
                    duration_ms: dur_ms,
                    url: resolved,
                    map_url: current_map.clone(),
                });
                seg_idx += 1;
            }
        }
    }

    Ok(ParsedHlsPlaylist {
        is_master,
        ended,
        media_sequence,
        target_duration_ms,
        encryption_method,
        unsupported_drm,
        variant_url: best_variant,
        segments,
    })
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn parses_media_and_master_playlists() {
        let media = "#EXTM3U\n#EXT-X-TARGETDURATION:4\n#EXT-X-MEDIA-SEQUENCE:42\n#EXT-X-MAP:URI=\"init.mp4\"\n#EXTINF:2.5,\nseg42.m4s\n#EXTINF:3.0,\nseg43.m4s\n";
        let p = parse_hls_media_playlist("https://cdn.example/live/index.m3u8", media).unwrap();
        assert!(!p.is_master);
        assert!(!p.ended);
        assert_eq!(p.media_sequence, 42);
        assert_eq!(p.segments.len(), 2);
        assert_eq!(p.segments[0].sequence, 42);
        assert_eq!(p.segments[0].map_url.as_deref(), Some("https://cdn.example/live/init.mp4"));
        assert_eq!(p.segments[1].url, "https://cdn.example/live/seg43.m4s");

        let master = "#EXTM3U\n#EXT-X-STREAM-INF:BANDWIDTH=800000\nlow.m3u8\n#EXT-X-STREAM-INF:BANDWIDTH=2500000\nhd.m3u8\n";
        let mp = parse_hls_media_playlist("https://cdn.example/live/master.m3u8", master).unwrap();
        assert!(mp.is_master);
        assert_eq!(mp.variant_url.as_deref(), Some("https://cdn.example/live/hd.m3u8"));
    }
}
