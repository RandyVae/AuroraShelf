use regex::Regex;
use serde::{Deserialize, Serialize};
use serde_json::Value;
use std::collections::HashSet;

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct WorkReference {
    pub source_key: String,
    pub work_id: String,
    pub matched_by: String,
}

fn match_full_work_id(pattern: &str, text: &str) -> Option<String> {
    if pattern.trim().is_empty()
        || text.is_empty()
        || text.len() > 4096
        || !text.bytes().any(|b| b.is_ascii_digit())
    {
        return None;
    }
    let re = Regex::new(pattern).ok()?;
    let caps = re.captures(text)?;
    if caps.get(0)?.as_str() != text {
        return None;
    }
    let first = caps.get(usize::from(caps.len() > 1))?.as_str().trim();
    if first.is_empty() {
        return None;
    }
    match caps.get(2) {
        Some(second) if second.as_str().trim().is_empty() => None,
        Some(second) => Some(format!("{first}/{}", second.as_str().trim())),
        None => Some(first.to_owned()),
    }
}

/// Offline zero-network recognizer matching pasted URLs (`linkPatterns`) and numeric work IDs (`idPattern`).
pub fn match_work_references(
    catalog_json: &str,
    query: &str,
    domain: &str,
    links_only: bool,
) -> Vec<WorkReference> {
    let text = query.trim();
    if text.is_empty() || text.len() > 16384 {
        return Vec::new();
    }
    let Ok(sites) = serde_json::from_str::<Vec<Value>>(catalog_json) else {
        return Vec::new();
    };
    let mut link_hits = Vec::new();
    let mut id_hits = Vec::new();
    let allow_id = !links_only && text.bytes().any(|b| b.is_ascii_digit());

    for site in sites.iter().filter(|s| s["enabled"] != false && s["detail"] != false) {
        let Some(key) = site["key"].as_str().filter(|k| !k.is_empty()) else {
            continue;
        };
        let mut seen = HashSet::new();
        for pattern in site["linkPatterns"]
            .as_array()
            .into_iter()
            .flatten()
            .filter_map(Value::as_str)
        {
            if pattern.trim().is_empty() {
                continue;
            }
            let Ok(re) = Regex::new(pattern) else {
                continue;
            };
            for caps in re.captures_iter(text).take(6) {
                if let Some(m) = caps.get(usize::from(caps.len() > 1)) {
                    let id = m.as_str().trim();
                    if !id.is_empty() && seen.insert(id.to_owned()) {
                        link_hits.push(WorkReference {
                            source_key: key.to_owned(),
                            work_id: id.to_owned(),
                            matched_by: "link".into(),
                        });
                        if link_hits.len() >= 6 {
                            return link_hits;
                        }
                    }
                }
            }
        }
        if allow_id
            && id_hits.len() < 6
            && (domain.is_empty() || site["category"].as_str() == Some(domain))
        {
            if let Some(id) = site["idPattern"]
                .as_str()
                .and_then(|p| match_full_work_id(p, text))
            {
                id_hits.push(WorkReference {
                    source_key: key.to_owned(),
                    work_id: id,
                    matched_by: "id".into(),
                });
            }
        }
    }
    if link_hits.is_empty() {
        id_hits
    } else {
        link_hits
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use serde_json::json;

    #[test]
    fn links_take_priority_over_broad_id_patterns() {
        let catalog = json!([
            {"key":"broad","enabled":true,"detail":true,"category":"doujin","idPattern":".+"},
            {"key":"nhentai","enabled":true,"detail":true,"category":"doujin","linkPatterns":[r"nhentai\.net/g/(\d+)"],"idPattern":r"^\d{3,7}$"}
        ]).to_string();
        let hits = match_work_references(&catalog, "check https://nhentai.net/g/177013/ and https://nhentai.net/g/177013/", "", false);
        assert_eq!(hits.len(), 1);
        assert_eq!(hits[0].source_key, "nhentai");
        assert_eq!(hits[0].work_id, "177013");
        assert_eq!(hits[0].matched_by, "link");
    }

    #[test]
    fn id_matching_requires_full_match_and_digits() {
        let catalog = json!([
            {"key":"nhentai","enabled":true,"detail":true,"category":"doujin","idPattern":r"^\d{3,7}$"}
        ]).to_string();
        assert_eq!(match_work_references(&catalog, "abc", "doujin", false).len(), 0);
        let hits = match_work_references(&catalog, "404123", "doujin", false);
        assert_eq!(hits.len(), 1);
        assert_eq!(hits[0].work_id, "404123");
        assert!(match_work_references(&catalog, "404123", "jav", false).is_empty());
    }
}
