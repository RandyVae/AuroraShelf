use regex::Regex;
use serde::{Deserialize, Serialize};
use std::sync::LazyLock;

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct LyricCue {
    pub start_ms: i64,
    pub end_ms: i64,
    pub text: String,
}

static LRC_TAG_RE: LazyLock<Regex> =
    LazyLock::new(|| Regex::new(r"\[(\d{1,3}):(\d{1,2})(?:[.:](\d{1,3}))?\]").unwrap());
static ARROW_RE: LazyLock<Regex> = LazyLock::new(|| {
    Regex::new(r"^\s*(?:(\d{1,2}):)?(\d{1,2}):(\d{2})(?:[.,](\d{1,3}))?\s*-->\s*(?:(\d{1,2}):)?(\d{1,2}):(\d{2})(?:[.,](\d{1,3}))?").unwrap()
});
static INLINE_TAG_RE: LazyLock<Regex> = LazyLock::new(|| Regex::new(r"<[^>]+>").unwrap());

fn fraction_to_ms(frac: Option<&str>) -> i64 {
    match frac {
        Some(f) if f.len() == 1 => f.parse::<i64>().unwrap_or(0) * 100,
        Some(f) if f.len() == 2 => f.parse::<i64>().unwrap_or(0) * 10,
        Some(f) if f.len() >= 3 => f[..3].parse::<i64>().unwrap_or(0),
        _ => 0,
    }
}

fn hms_to_ms(h: Option<&str>, m: &str, s: &str, frac: Option<&str>) -> i64 {
    let hours = h.and_then(|v| v.parse::<i64>().ok()).unwrap_or(0);
    let mins = m.parse::<i64>().unwrap_or(0);
    let secs = s.parse::<i64>().unwrap_or(0);
    let ms = fraction_to_ms(frac);
    hours * 3_600_000 + mins * 60_000 + secs * 1_000 + ms
}

fn strip_inline_markup(raw: &str) -> String {
    INLINE_TAG_RE
        .replace_all(raw, "")
        .replace("&amp;", "&")
        .replace("&lt;", "<")
        .replace("&gt;", ">")
        .replace("&nbsp;", " ")
        .trim()
        .to_owned()
}

/// Auto-detects and parses LRC, WebVTT, or SRT subtitle text into sorted timed cues.
pub fn parse_timed_lyrics(raw: &str) -> Vec<LyricCue> {
    let normalized = raw.trim_start_matches('\u{feff}').replace("\r\n", "\n").replace('\r', "\n");
    if normalized.trim().is_empty() {
        return Vec::new();
    }

    let is_vtt_or_srt = normalized.starts_with("WEBVTT") || normalized.contains("-->");
    let mut cues = if is_vtt_or_srt {
        parse_cue_blocks(&normalized)
    } else {
        parse_lrc(&normalized)
    };

    cues.sort_by_key(|c| (c.start_ms, c.end_ms));
    // Fill missing end times from subsequent cue start time (or +4s for the final line).
    let len = cues.len();
    for i in 0..len {
        if cues[i].end_ms <= cues[i].start_ms {
            let next_start = if i + 1 < len {
                cues[i + 1].start_ms
            } else {
                cues[i].start_ms + 4_000
            };
            cues[i].end_ms = next_start.max(cues[i].start_ms + 250);
        }
    }
    cues
}

fn parse_cue_blocks(text: &str) -> Vec<LyricCue> {
    let mut cues = Vec::new();
    let lines: Vec<&str> = text.lines().collect();
    let mut i = 0;
    while i < lines.len() {
        let line = lines[i].trim();
        if line.is_empty() || line == "WEBVTT" || line.starts_with("NOTE") || line.starts_with("STYLE") {
            i += 1;
            continue;
        }
        if let Some(cap) = ARROW_RE.captures(line) {
            let start_ms = hms_to_ms(
                cap.get(1).map(|m| m.as_str()),
                &cap[2],
                &cap[3],
                cap.get(4).map(|m| m.as_str()),
            );
            let end_ms = hms_to_ms(
                cap.get(5).map(|m| m.as_str()),
                &cap[6],
                &cap[7],
                cap.get(8).map(|m| m.as_str()),
            );
            i += 1;
            let mut body_lines = Vec::new();
            while i < lines.len() && !lines[i].trim().is_empty() {
                let cleaned = strip_inline_markup(lines[i]);
                if !cleaned.is_empty() {
                    body_lines.push(cleaned);
                }
                i += 1;
            }
            if !body_lines.is_empty() {
                cues.push(LyricCue {
                    start_ms,
                    end_ms,
                    text: body_lines.join("\n"),
                });
            }
            continue;
        }
        i += 1;
    }
    cues
}

fn parse_lrc(text: &str) -> Vec<LyricCue> {
    let mut cues = Vec::new();
    let mut offset_ms: i64 = 0;
    for line in text.lines() {
        let trimmed = line.trim();
        if trimmed.is_empty() {
            continue;
        }
        if let Some(rest) = trimmed.strip_prefix("[offset:").and_then(|s| s.strip_suffix(']')) {
            offset_ms = rest.trim().parse::<i64>().unwrap_or(0);
            continue;
        }
        let mut timestamps = Vec::new();
        let mut last_end = 0;
        for cap in LRC_TAG_RE.captures_iter(trimmed) {
            let m = cap.get(0).unwrap();
            if m.start() != last_end {
                break;
            }
            let mins = cap[1].parse::<i64>().unwrap_or(0);
            let secs = cap[2].parse::<i64>().unwrap_or(0);
            let ms = fraction_to_ms(cap.get(3).map(|x| x.as_str()));
            timestamps.push((mins * 60_000 + secs * 1_000 + ms + offset_ms).max(0));
            last_end = m.end();
        }
        if timestamps.is_empty() {
            continue;
        }
        let body = strip_inline_markup(&trimmed[last_end..]);
        if body.is_empty() {
            continue;
        }
        for ts in timestamps {
            cues.push(LyricCue {
                start_ms: ts,
                end_ms: 0,
                text: body.clone(),
            });
        }
    }
    cues
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn parses_lrc_vtt_and_srt() {
        let lrc = "[00:01.50][00:10.00]Hello\n[00:05.25]<i>World</i>\n";
        let cues = parse_timed_lyrics(lrc);
        assert_eq!(cues.len(), 3);
        assert_eq!(cues[0].start_ms, 1500);
        assert_eq!(cues[0].end_ms, 5250);
        assert_eq!(cues[1].text, "World");
        assert_eq!(cues[2].start_ms, 10000);

        let vtt = "WEBVTT\n\n00:00:02.000 --> 00:00:04.500\nLine 1\n\n00:05.000 --> 00:07.250\n<b>Line 2</b>\n";
        let vcues = parse_timed_lyrics(vtt);
        assert_eq!(vcues.len(), 2);
        assert_eq!(vcues[0].start_ms, 2000);
        assert_eq!(vcues[0].end_ms, 4500);
        assert_eq!(vcues[1].text, "Line 2");

        let srt = "1\n00:00:01,200 --> 00:00:03,400\nこんにちは\n\n2\n00:00:04,000 --> 00:00:06,000\n世界\n";
        let scues = parse_timed_lyrics(srt);
        assert_eq!(scues.len(), 2);
        assert_eq!(scues[0].start_ms, 1200);
        assert_eq!(scues[0].text, "こんにちは");
    }
}
