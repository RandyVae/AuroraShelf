use http::HeaderMap;
use regex::Regex;
use std::sync::LazyLock;

static CF_BODY_RE: LazyLock<Regex> = LazyLock::new(|| {
    Regex::new(
        r#"(?i)_cf_chl_opt\s*=|\bid\s*=\s*["'](?:challenge-form|cf-challenge-running)["']|challenges\.cloudflare\.com/turnstile|<title[^>]*>\s*(?:Just a moment(?:\.{3}|…)?\s*</title>|Attention Required!?\s*\|\s*Cloudflare\b)"#,
    )
    .expect("valid cf regex")
});

pub fn is_html_content(headers: &HeaderMap, body: &[u8]) -> bool {
    if let Some(ct) = headers
        .get(http::header::CONTENT_TYPE)
        .and_then(|v| v.to_str().ok())
    {
        let mime = ct.split(';').next().unwrap_or("").trim();
        if mime.eq_ignore_ascii_case("text/html") || mime.eq_ignore_ascii_case("application/xhtml+xml") {
            return true;
        }
    }
    let trimmed = body
        .strip_prefix(b"\xef\xbb\xbf")
        .unwrap_or(body)
        .trim_ascii_start();
    let lower_head: Vec<u8> = trimmed.iter().take(64).map(|b| b.to_ascii_lowercase()).collect();
    lower_head.starts_with(b"<!doctype html")
        || lower_head.starts_with(b"<html")
        || lower_head.starts_with(b"<head")
        || lower_head.starts_with(b"<title")
}

/// Detects anti-bot challenge pages strictly so the app can surface a user-visible manual
/// verification sheet (`CLOUDFLARE` error). Never attempts to solve or bypass challenges.
pub fn detect_cloudflare_challenge(status: u16, headers: &HeaderMap, body: &[u8]) -> bool {
    if let Some(val) = headers.get("cf-mitigated").and_then(|v| v.to_str().ok()) {
        if val.trim().eq_ignore_ascii_case("challenge") {
            return true;
        }
    }
    if !matches!(status, 403 | 429 | 503) {
        return false;
    }
    if !is_html_content(headers, body) {
        return false;
    }
    let prefix = &body[..body.len().min(65_536)];
    let text = String::from_utf8_lossy(prefix);
    CF_BODY_RE.is_match(&text)
}

#[cfg(test)]
mod tests {
    use super::*;
    use http::HeaderValue;

    #[test]
    fn detects_cf_header_and_html_markers() {
        let mut h = HeaderMap::new();
        h.insert("cf-mitigated", HeaderValue::from_static("challenge"));
        assert!(detect_cloudflare_challenge(403, &h, b""));

        let h2 = HeaderMap::new();
        let html = b"<!DOCTYPE html><html><head><title>Just a moment...</title></head></html>";
        assert!(detect_cloudflare_challenge(403, &h2, html));
        assert!(!detect_cloudflare_challenge(200, &h2, html));
        assert!(!detect_cloudflare_challenge(403, &h2, b"{\"error\":\"forbidden\"}"));
    }
}
