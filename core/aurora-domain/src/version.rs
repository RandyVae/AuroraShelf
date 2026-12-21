use std::cmp::Ordering;
use std::fmt;

#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash)]
pub struct SemVer {
    pub major: u64,
    pub minor: u64,
    pub patch: u64,
}

impl SemVer {
    pub fn parse(raw: &str) -> Option<Self> {
        let trimmed = raw.trim();
        let mut parts = trimmed.split('.');
        let major = parse_segment(parts.next()?)?;
        let minor = parse_segment(parts.next()?)?;
        let patch = parse_segment(parts.next()?)?;
        if parts.next().is_some() {
            return None;
        }
        Some(Self { major, minor, patch })
    }
}

fn parse_segment(seg: &str) -> Option<u64> {
    if seg.is_empty() || !seg.bytes().all(|b| b.is_ascii_digit()) {
        return None;
    }
    if seg.len() > 1 && seg.starts_with('0') {
        return None;
    }
    seg.parse::<u64>().ok()
}

impl Ord for SemVer {
    fn cmp(&self, other: &Self) -> Ordering {
        self.major
            .cmp(&other.major)
            .then_with(|| self.minor.cmp(&other.minor))
            .then_with(|| self.patch.cmp(&other.patch))
    }
}

impl PartialOrd for SemVer {
    fn partial_cmp(&self, other: &Self) -> Option<Ordering> {
        Some(self.cmp(other))
    }
}

impl fmt::Display for SemVer {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        write!(f, "{}.{}.{}", self.major, self.minor, self.patch)
    }
}

/// Checks `min_app <= app < max_app` (when `max_app` is present).
pub fn is_compatible(app_version: &str, min_app: &str, max_app: Option<&str>) -> bool {
    let Some(app) = SemVer::parse(app_version) else {
        return false;
    };
    let Some(min) = SemVer::parse(min_app) else {
        return false;
    };
    if app < min {
        return false;
    }
    if let Some(max_raw) = max_app {
        if !max_raw.trim().is_empty() {
            let Some(max) = SemVer::parse(max_raw) else {
                return false;
            };
            if max <= min || app >= max {
                return false;
            }
        }
    }
    true
}

pub fn is_valid_plugin_key(key: &str) -> bool {
    if key.is_empty() || key.len() > 100 || key.starts_with('_') {
        return false;
    }
    key.bytes()
        .all(|b| b.is_ascii_alphanumeric() || b == b'_' || b == b'-')
}

pub fn is_valid_sha256_hex(hex: &str) -> bool {
    hex.len() == 64 && hex.bytes().all(|b| b.is_ascii_hexdigit())
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn semver_rejects_leading_zeros_and_extra_parts() {
        assert_eq!(SemVer::parse("2.19.6"), Some(SemVer { major: 2, minor: 19, patch: 6 }));
        assert_eq!(SemVer::parse("0.0.1"), Some(SemVer { major: 0, minor: 0, patch: 1 }));
        assert_eq!(SemVer::parse("01.2.3"), None);
        assert_eq!(SemVer::parse("1.2"), None);
        assert_eq!(SemVer::parse("1.2.3-beta"), None);
        assert_eq!(SemVer::parse("1.2.3.4"), None);
    }

    #[test]
    fn compatibility_window_is_half_open() {
        assert!(is_compatible("2.20.0", "2.19.0", None));
        assert!(is_compatible("2.20.0", "2.20.0", Some("3.0.0")));
        assert!(!is_compatible("3.0.0", "2.20.0", Some("3.0.0")));
        assert!(!is_compatible("2.19.6", "2.20.0", None));
        assert!(!is_compatible("2.20.0", "2.20.0", Some("2.20.0")));
    }

    #[test]
    fn plugin_key_validation() {
        assert!(is_valid_plugin_key("nhentai"));
        assert!(is_valid_plugin_key("catalog-javdb_1"));
        assert!(!is_valid_plugin_key("_internal"));
        assert!(!is_valid_plugin_key("../evil"));
        assert!(!is_valid_plugin_key(""));
    }
}
