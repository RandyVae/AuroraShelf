use regex::{Regex, RegexBuilder};
use serde::{Deserialize, Serialize};
use std::collections::BTreeMap;

#[derive(Debug, Clone, Deserialize, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct BlockPreset {
    pub id: String,
    pub label: String,
    pub entries: Vec<String>,
    pub strong_entries: Vec<String>,
    #[serde(default)]
    pub enabled: bool,
    #[serde(default)]
    pub strong_enabled: bool,
    #[serde(default)]
    pub title_enabled: bool,
}

#[derive(Debug, Clone, Default, Deserialize, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct BlockConfig {
    #[serde(default)]
    pub blocked_tags: Vec<String>,
    #[serde(default)]
    pub aliases: BTreeMap<String, Vec<String>>,
    #[serde(default)]
    pub presets: Vec<BlockPreset>,
    #[serde(default)]
    pub blocked_authors: Vec<String>,
    #[serde(default = "default_true")]
    pub match_titles_for_plain: bool,
}

fn default_true() -> bool {
    true
}

#[derive(Debug, Clone, Default, Deserialize, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct WorkMetadata {
    #[serde(default)]
    pub id: String,
    #[serde(default)]
    pub title: String,
    #[serde(default)]
    pub tags: Vec<String>,
    #[serde(default)]
    pub authors: Vec<String>,
    #[serde(default)]
    pub uploader: String,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct FilterOutcome {
    pub blocked: bool,
    pub reason: Option<String>,
}

enum Matcher {
    Exact(String),
    Wildcard(Regex),
    Regex(Regex),
}

impl Matcher {
    fn matches(&self, text: &str) -> bool {
        match self {
            Matcher::Exact(needle) => text.to_lowercase() == *needle,
            Matcher::Wildcard(re) | Matcher::Regex(re) => re.is_match(text),
        }
    }

    fn matches_title(&self, title: &str) -> bool {
        match self {
            Matcher::Exact(needle) => {
                let lower = title.to_lowercase();
                if needle.is_ascii() && needle.bytes().all(|b| b.is_ascii_alphanumeric() || b == b' ' || b == b'-' || b == b'_') {
                    let pattern = format!(r"(?i)\b{}\b", regex::escape(needle));
                    Regex::new(&pattern).is_ok_and(|re| re.is_match(title))
                } else {
                    lower.contains(needle)
                }
            }
            Matcher::Wildcard(re) | Matcher::Regex(re) => re.is_match(title),
        }
    }
}

enum CompiledRule {
    TagOnly {
        raw: String,
        namespace: Option<String>,
        matcher: Matcher,
    },
    TitleOnly {
        raw: String,
        matcher: Matcher,
    },
    Plain {
        raw: String,
        matcher: Matcher,
        match_title: bool,
    },
}

impl CompiledRule {
    fn compile(raw: &str, match_title_for_plain: bool) -> Option<Self> {
        let trimmed = raw.trim();
        if trimmed.is_empty() {
            return None;
        }
        let lower = trimmed.to_lowercase();
        if let Some(rest) = lower.strip_prefix("title:") {
            let orig_rest = &trimmed[6..];
            let matcher = build_matcher(orig_rest, false)?;
            let _ = rest;
            return Some(CompiledRule::TitleOnly {
                raw: trimmed.to_owned(),
                matcher,
            });
        }
        if let Some(rest) = lower.strip_prefix("tag:") {
            let orig_rest = &trimmed[4..];
            let matcher = build_matcher(orig_rest, true)?;
            let _ = rest;
            return Some(CompiledRule::TagOnly {
                raw: trimmed.to_owned(),
                namespace: None,
                matcher,
            });
        }
        if !lower.starts_with("regex:") {
            if let Some(colon_pos) = trimmed.find(':') {
                let ns = trimmed[..colon_pos].trim().to_lowercase();
                let value = trimmed[colon_pos + 1..].trim();
                if !ns.is_empty() && !value.is_empty() && ns.bytes().all(|b| b.is_ascii_alphanumeric() || b == b'_' || b == b'-') {
                    let matcher = build_matcher(value, true)?;
                    return Some(CompiledRule::TagOnly {
                        raw: trimmed.to_owned(),
                        namespace: Some(ns),
                        matcher,
                    });
                }
            }
        }
        let matcher = build_matcher(trimmed, true)?;
        Some(CompiledRule::Plain {
            raw: trimmed.to_owned(),
            matcher,
            match_title: match_title_for_plain,
        })
    }

    fn match_work(&self, work: &WorkMetadata) -> Option<&str> {
        match self {
            CompiledRule::TitleOnly { raw, matcher } => {
                if matcher.matches_title(&work.title) {
                    Some(raw.as_str())
                } else {
                    None
                }
            }
            CompiledRule::TagOnly { raw, namespace, matcher } => {
                for tag in &work.tags {
                    let (tag_ns, tag_val) = split_tag(tag);
                    if let Some(req_ns) = namespace {
                        if tag_ns.as_deref() != Some(req_ns.as_str()) {
                            continue;
                        }
                    }
                    if matcher.matches(tag_val) {
                        return Some(raw.as_str());
                    }
                }
                None
            }
            CompiledRule::Plain { raw, matcher, match_title } => {
                for tag in &work.tags {
                    let (_, tag_val) = split_tag(tag);
                    if matcher.matches(tag) || matcher.matches(tag_val) {
                        return Some(raw.as_str());
                    }
                }
                if *match_title && matcher.matches_title(&work.title) {
                    return Some(raw.as_str());
                }
                None
            }
        }
    }
}

fn split_tag(tag: &str) -> (Option<String>, &str) {
    let trimmed = tag.trim();
    if let Some(pos) = trimmed.find(':') {
        let ns = trimmed[..pos].trim().to_lowercase();
        let val = trimmed[pos + 1..].trim();
        if !ns.is_empty() && !val.is_empty() && ns.bytes().all(|b| b.is_ascii_alphanumeric() || b == b'_' || b == b'-') {
            return (Some(ns), val);
        }
    }
    (None, trimmed)
}

fn build_matcher(expr: &str, anchor_wildcard: bool) -> Option<Matcher> {
    let trimmed = expr.trim();
    if trimmed.is_empty() {
        return None;
    }
    if trimmed.len() >= 6 && trimmed[..6].eq_ignore_ascii_case("regex:") {
        let body = trimmed[6..].trim();
        if body.is_empty() || body.len() > 256 {
            return None;
        }
        // Invalid regex is intentionally ignored so a user typo never blanks feeds.
        let re = RegexBuilder::new(body)
            .case_insensitive(true)
            .size_limit(64 * 1024)
            .build()
            .ok()?;
        return Some(Matcher::Regex(re));
    }
    if trimmed.contains('*') || trimmed.contains('?') {
        let mut pat = String::with_capacity(trimmed.len() + 8);
        if anchor_wildcard {
            pat.push('^');
        }
        for ch in trimmed.chars() {
            match ch {
                '*' => pat.push_str(".*"),
                '?' => pat.push('.'),
                other => pat.push_str(&regex::escape(&other.to_string())),
            }
        }
        if anchor_wildcard {
            pat.push('$');
        }
        let re = RegexBuilder::new(&pat)
            .case_insensitive(true)
            .size_limit(64 * 1024)
            .build()
            .ok()?;
        return Some(Matcher::Wildcard(re));
    }
    Some(Matcher::Exact(trimmed.to_lowercase()))
}

pub struct ContentFilter {
    rules: Vec<CompiledRule>,
    blocked_authors: Vec<String>,
}

impl ContentFilter {
    pub fn compile(config: &BlockConfig) -> Self {
        let mut rules = Vec::new();
        for term in &config.blocked_tags {
            if let Some(r) = CompiledRule::compile(term, config.match_titles_for_plain) {
                rules.push(r);
            }
            if let Some(alias_list) = config.aliases.get(term) {
                for alias in alias_list {
                    if let Some(r) = CompiledRule::compile(alias, config.match_titles_for_plain) {
                        rules.push(r);
                    }
                }
            }
        }
        for preset in &config.presets {
            if !preset.enabled {
                continue;
            }
            for entry in &preset.entries {
                if let Some(r) = CompiledRule::compile(entry, preset.title_enabled) {
                    rules.push(r);
                }
            }
            if preset.strong_enabled {
                for entry in &preset.strong_entries {
                    if let Some(r) = CompiledRule::compile(entry, preset.title_enabled) {
                        rules.push(r);
                    }
                }
            }
        }
        let blocked_authors = config
            .blocked_authors
            .iter()
            .map(|a| a.trim().to_lowercase())
            .filter(|a| !a.is_empty())
            .collect();
        Self { rules, blocked_authors }
    }

    pub fn evaluate(&self, work: &WorkMetadata) -> FilterOutcome {
        if !self.blocked_authors.is_empty() {
            let uploader = work.uploader.trim().to_lowercase();
            if !uploader.is_empty() && self.blocked_authors.iter().any(|b| b == &uploader) {
                return FilterOutcome {
                    blocked: true,
                    reason: Some(format!("author:{}", work.uploader)),
                };
            }
            for author in &work.authors {
                let lower = author.trim().to_lowercase();
                if !lower.is_empty() && self.blocked_authors.iter().any(|b| b == &lower) {
                    return FilterOutcome {
                        blocked: true,
                        reason: Some(format!("author:{}", author)),
                    };
                }
            }
        }
        for rule in &self.rules {
            if let Some(reason) = rule.match_work(work) {
                return FilterOutcome {
                    blocked: true,
                    reason: Some(reason.to_owned()),
                };
            }
        }
        FilterOutcome {
            blocked: false,
            reason: None,
        }
    }

    pub fn is_empty(&self) -> bool {
        self.rules.is_empty() && self.blocked_authors.is_empty()
    }
}

pub fn default_block_presets() -> Vec<BlockPreset> {
    vec![
        BlockPreset {
            id: "ai_generated".into(),
            label: "AI 生成内容".into(),
            entries: vec![
                "tag:ai generated".into(),
                "tag:ai-generated".into(),
                "tag:regex:^ai[\\s_-]*(?:generated|art)$".into(),
            ],
            strong_entries: vec![
                "title:regex:(?:ai生成|ai绘图|ai繪圖|ai\\s*generated)".into(),
            ],
            enabled: false,
            strong_enabled: false,
            title_enabled: false,
        },
        BlockPreset {
            id: "gore_extreme".into(),
            label: "血腥/猎奇".into(),
            entries: vec![
                "tag:guro".into(),
                "tag:gore".into(),
                "tag:scat".into(),
                "tag:snuff".into(),
            ],
            strong_entries: vec![
                "title:regex:(?:猎奇|獵奇|血腥|guro|gore)".into(),
            ],
            enabled: false,
            strong_enabled: false,
            title_enabled: false,
        },
        BlockPreset {
            id: "bl_yaoi".into(),
            label: "BL / 耽美".into(),
            entries: vec![
                "tag:yaoi".into(),
                "tag:boys love".into(),
                "tag:male:males only".into(),
                "tag:耽美".into(),
            ],
            strong_entries: vec![
                "title:regex:(?:\\bBL\\b|耽美|腐向|yaoi)".into(),
            ],
            enabled: false,
            strong_enabled: false,
            title_enabled: false,
        },
        BlockPreset {
            id: "yuri_gl".into(),
            label: "百合 / GL".into(),
            entries: vec![
                "tag:yuri".into(),
                "tag:girls love".into(),
                "tag:百合".into(),
            ],
            strong_entries: vec![
                "title:regex:(?:\\bGL\\b|百合|yuri)".into(),
            ],
            enabled: false,
            strong_enabled: false,
            title_enabled: false,
        },
        BlockPreset {
            id: "ntr".into(),
            label: "NTR / 绿帽".into(),
            entries: vec![
                "tag:netorare".into(),
                "tag:ntr".into(),
                "tag:cuckold".into(),
                "tag:绿帽".into(),
                "tag:綠帽".into(),
            ],
            strong_entries: vec![
                "title:regex:(?:\\bntr\\b|牛头人|牛頭人|绿帽|綠帽)".into(),
            ],
            enabled: false,
            strong_enabled: false,
            title_enabled: false,
        },
        BlockPreset {
            id: "futa".into(),
            label: "扶她".into(),
            entries: vec![
                "tag:futanari".into(),
                "tag:futa".into(),
                "tag:扶她".into(),
            ],
            strong_entries: vec![],
            enabled: false,
            strong_enabled: false,
            title_enabled: false,
        },
    ]
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn supports_namespace_tag_title_wildcard_and_regex() {
        let cfg = BlockConfig {
            blocked_tags: vec![
                "female:regex:^step.*mother$".into(),
                "tag:scat".into(),
                "title:spoiler".into(),
                "guro*".into(),
            ],
            ..Default::default()
        };
        let filter = ContentFilter::compile(&cfg);
        assert!(filter.evaluate(&WorkMetadata {
            title: "Normal".into(),
            tags: vec!["female:step-mother".into()],
            ..Default::default()
        }).blocked);
        assert!(!filter.evaluate(&WorkMetadata {
            title: "Normal".into(),
            tags: vec!["male:step-mother".into()],
            ..Default::default()
        }).blocked);
        assert!(filter.evaluate(&WorkMetadata {
            title: "This has Spoiler inside".into(),
            ..Default::default()
        }).blocked);
        assert!(filter.evaluate(&WorkMetadata {
            title: "Test".into(),
            tags: vec!["guroesque".into()],
            ..Default::default()
        }).blocked);
    }

    #[test]
    fn invalid_regex_never_crashes_or_blocks_all() {
        let cfg = BlockConfig {
            blocked_tags: vec!["regex:([unclosed".into(), "title:regex:((bad".into()],
            ..Default::default()
        };
        let filter = ContentFilter::compile(&cfg);
        assert!(filter.is_empty());
        assert!(!filter.evaluate(&WorkMetadata { title: "Anything".into(), ..Default::default() }).blocked);
    }

    #[test]
    fn plain_english_word_matches_whole_word_in_title() {
        let cfg = BlockConfig {
            blocked_tags: vec!["ai".into()],
            match_titles_for_plain: true,
            ..Default::default()
        };
        let filter = ContentFilter::compile(&cfg);
        assert!(!filter.evaluate(&WorkMetadata { title: "Maid story".into(), ..Default::default() }).blocked);
        assert!(filter.evaluate(&WorkMetadata { title: "AI story".into(), ..Default::default() }).blocked);
    }
}
