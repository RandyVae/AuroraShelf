use base64::{engine::general_purpose::STANDARD as B64, Engine};
use flate2::read::ZlibDecoder;
use regex::RegexBuilder;
use serde::{Deserialize, Serialize};
use serde_json::{json, Value};
use std::io::Read;

const PNG_SIG: &[u8; 8] = b"\x89PNG\r\n\x1a\n";
const MAX_PNG_TEXT_BYTES: u64 = 16 * 1024 * 1024;

#[derive(Debug, Clone, Serialize, Deserialize, Default)]
#[serde(rename_all = "camelCase")]
pub struct WorldbookEntry {
    #[serde(default)]
    pub keys: Vec<String>,
    #[serde(default)]
    pub secondary_keys: Vec<String>,
    #[serde(default)]
    pub content: String,
    #[serde(default)]
    pub constant: bool,
    #[serde(default = "default_true")]
    pub enabled: bool,
    #[serde(default)]
    pub insertion_order: i64,
    #[serde(default)]
    pub comment: String,
}

fn default_true() -> bool {
    true
}

#[derive(Debug, Clone, Serialize, Deserialize, Default)]
#[serde(rename_all = "camelCase")]
pub struct TavernCard {
    pub spec: String,
    pub name: String,
    pub description: String,
    pub personality: String,
    pub scenario: String,
    pub first_mes: String,
    pub alternate_greetings: Vec<String>,
    pub mes_example: String,
    pub system_prompt: String,
    pub post_history_instructions: String,
    pub creator_notes: String,
    pub creator: String,
    pub tags: Vec<String>,
    pub worldbook: Vec<WorldbookEntry>,
    pub avatar_b64: String,
}

/// Parses an AI Tavern character card from either raw UTF-8 JSON (V1/V2/V3)
/// or a PNG image carrying a Base64-encoded `chara`/`ccv3` `tEXt` or `zTXt` chunk.
pub fn parse_tavern_card_bytes(bytes: &[u8]) -> Result<TavernCard, String> {
    let (json_text, avatar_b64) = if bytes.len() >= 8 && &bytes[..8] == PNG_SIG {
        let extracted = extract_png_card_json(bytes)?;
        (extracted, B64.encode(bytes))
    } else {
        let text = std::str::from_utf8(bytes)
            .map_err(|_| "Character card is neither valid PNG nor UTF-8 JSON".to_owned())?;
        (text.to_owned(), String::new())
    };
    let doc: Value = serde_json::from_str(&json_text)
        .map_err(|e| format!("Invalid character card JSON: {e}"))?;
    let spec = doc["spec"].as_str().unwrap_or("chara_card_v1").to_owned();
    let root = if doc.get("data").is_some_and(Value::is_object) {
        &doc["data"]
    } else {
        &doc
    };

    let str_field = |k: &str| root[k].as_str().unwrap_or("").trim().to_owned();
    let name = str_field("name");
    if name.is_empty() {
        return Err("Character card missing name".into());
    }
    let tags = root["tags"]
        .as_array()
        .map(|arr| {
            arr.iter()
                .filter_map(Value::as_str)
                .map(|s| s.trim().to_owned())
                .filter(|s| !s.is_empty())
                .collect()
        })
        .unwrap_or_default();
    let alternate_greetings = root["alternate_greetings"]
        .as_array()
        .map(|arr| {
            arr.iter()
                .filter_map(Value::as_str)
                .map(str::to_owned)
                .collect()
        })
        .unwrap_or_default();

    let worldbook = parse_worldbook(root.get("character_book"));
    Ok(TavernCard {
        spec,
        name,
        description: str_field("description"),
        personality: str_field("personality"),
        scenario: str_field("scenario"),
        first_mes: str_field("first_mes"),
        alternate_greetings,
        mes_example: str_field("mes_example"),
        system_prompt: str_field("system_prompt"),
        post_history_instructions: str_field("post_history_instructions"),
        creator_notes: str_field("creator_notes"),
        creator: str_field("creator"),
        tags,
        worldbook,
        avatar_b64,
    })
}

fn parse_worldbook(raw: Option<&Value>) -> Vec<WorldbookEntry> {
    let Some(entries) = raw.and_then(|v| v.get("entries")).and_then(Value::as_array) else {
        return Vec::new();
    };
    let mut out = Vec::new();
    for entry in entries {
        let enabled = entry["enabled"].as_bool().unwrap_or(true);
        if !enabled {
            continue;
        }
        let content = entry["content"].as_str().unwrap_or("").trim().to_owned();
        if content.is_empty() {
            continue;
        }
        let keys = entry["keys"]
            .as_array()
            .map(|a| {
                a.iter()
                    .filter_map(Value::as_str)
                    .map(|s| s.trim().to_owned())
                    .filter(|s| !s.is_empty())
                    .collect()
            })
            .unwrap_or_default();
        let secondary_keys = entry["secondary_keys"]
            .as_array()
            .map(|a| {
                a.iter()
                    .filter_map(Value::as_str)
                    .map(|s| s.trim().to_owned())
                    .filter(|s| !s.is_empty())
                    .collect()
            })
            .unwrap_or_default();
        out.push(WorldbookEntry {
            keys,
            secondary_keys,
            content,
            constant: entry["constant"].as_bool().unwrap_or(false),
            enabled,
            insertion_order: entry["insertion_order"].as_i64().unwrap_or(100),
            comment: entry["comment"].as_str().unwrap_or("").to_owned(),
        });
    }
    out
}

fn extract_png_card_json(bytes: &[u8]) -> Result<String, String> {
    let mut pos = 8usize;
    let mut chara_b64: Option<String> = None;
    let mut ccv3_b64: Option<String> = None;

    while pos + 12 <= bytes.len() {
        let len = u32::from_be_bytes([bytes[pos], bytes[pos + 1], bytes[pos + 2], bytes[pos + 3]]) as usize;
        pos += 4;
        let chunk_type = &bytes[pos..pos + 4];
        pos += 4;
        if pos + len + 4 > bytes.len() {
            break;
        }
        let data = &bytes[pos..pos + len];
        pos += len + 4; // skip CRC

        if chunk_type == b"tEXt" {
            if let Some(nul) = data.iter().position(|&b| b == 0) {
                let kw = String::from_utf8_lossy(&data[..nul]).to_ascii_lowercase();
                let val = String::from_utf8_lossy(&data[nul + 1..]).trim().to_owned();
                if kw == "ccv3" {
                    ccv3_b64 = Some(val);
                } else if kw == "chara" {
                    chara_b64 = Some(val);
                }
            }
        } else if chunk_type == b"zTXt" {
            if let Some(nul) = data.iter().position(|&b| b == 0) {
                let kw = String::from_utf8_lossy(&data[..nul]).to_ascii_lowercase();
                if (kw == "chara" || kw == "ccv3") && nul + 2 <= data.len() && data[nul + 1] == 0 {
                    let mut dec = ZlibDecoder::new(&data[nul + 2..]).take(MAX_PNG_TEXT_BYTES);
                    let mut text = String::new();
                    if dec.read_to_string(&mut text).is_ok() {
                        if kw == "ccv3" {
                            ccv3_b64 = Some(text.trim().to_owned());
                        } else {
                            chara_b64 = Some(text.trim().to_owned());
                        }
                    }
                }
            }
        } else if chunk_type == b"IEND" {
            break;
        }
    }

    let chosen = ccv3_b64.or(chara_b64).ok_or_else(|| "PNG does not contain chara/ccv3 metadata".to_owned())?;
    let clean: String = chosen.chars().filter(|c| !c.is_whitespace()).collect();
    let decoded = B64
        .decode(clean.as_bytes())
        .map_err(|e| format!("Invalid Base64 in PNG card chunk: {e}"))?;
    String::from_utf8(decoded).map_err(|e| format!("Decoded card JSON is not UTF-8: {e}"))
}

fn expand_macros(text: &str, char_name: &str, user_name: &str) -> String {
    text.replace("{{char}}", char_name)
        .replace("{{user}}", user_name)
        .replace("<BOT>", char_name)
        .replace("<USER>", user_name)
}

fn key_matches(haystack_lower: &str, haystack_raw: &str, key: &str) -> bool {
    let trimmed = key.trim();
    if trimmed.is_empty() {
        return false;
    }
    if let Some(rest) = trimmed.strip_prefix('/') {
        if let Some(end) = rest.rfind('/') {
            let pattern = &rest[..end];
            let flags = &rest[end + 1..];
            if let Ok(re) = RegexBuilder::new(pattern)
                .case_insensitive(flags.contains('i'))
                .size_limit(1 << 20)
                .build()
            {
                return re.is_match(haystack_raw);
            }
        }
    }
    haystack_lower.contains(&trimmed.to_ascii_lowercase())
}

/// Evaluates worldbook/lorebook entries against recent chat messages and constructs an
/// OpenAI-compatible `messages` JSON array bounded by `max_context_chars`.
pub fn build_tavern_messages(
    card_json: &str,
    history_json: &str,
    user_name: &str,
    max_context_chars: usize,
) -> Result<String, String> {
    let card: TavernCard = serde_json::from_str(card_json)
        .map_err(|e| format!("Invalid card struct JSON: {e}"))?;
    let history: Vec<Value> = serde_json::from_str(history_json)
        .map_err(|e| format!("Invalid chat history JSON: {e}"))?;
    let budget = max_context_chars.max(1_024);
    let user = if user_name.trim().is_empty() { "User" } else { user_name.trim() };

    let scan_window: String = history
        .iter()
        .rev()
        .take(6)
        .filter_map(|m| m["content"].as_str())
        .collect::<Vec<_>>()
        .join("\n");
    let scan_lower = scan_window.to_ascii_lowercase();

    let mut active_wb: Vec<&WorldbookEntry> = card
        .worldbook
        .iter()
        .filter(|e| {
            if !e.enabled || e.content.trim().is_empty() {
                return false;
            }
            if e.constant {
                return true;
            }
            let primary = e.keys.iter().any(|k| key_matches(&scan_lower, &scan_window, k));
            if !primary {
                return false;
            }
            if e.secondary_keys.is_empty() {
                true
            } else {
                e.secondary_keys
                    .iter()
                    .any(|k| key_matches(&scan_lower, &scan_window, k))
            }
        })
        .collect();
    active_wb.sort_by_key(|e| e.insertion_order);

    let wb_budget = budget / 3;
    let mut wb_text = String::new();
    for entry in active_wb {
        let expanded = expand_macros(&entry.content, &card.name, user);
        if wb_text.chars().count() + expanded.chars().count() > wb_budget {
            break;
        }
        if !wb_text.is_empty() {
            wb_text.push_str("\n\n");
        }
        wb_text.push_str(&expanded);
    }

    let mut sys_parts = Vec::new();
    if !card.system_prompt.is_empty() {
        sys_parts.push(expand_macros(&card.system_prompt, &card.name, user));
    } else {
        sys_parts.push(format!("Stay in character as {}. Respond concisely and naturally.", card.name));
    }
    if !card.description.is_empty() {
        sys_parts.push(format!("Description:\n{}", expand_macros(&card.description, &card.name, user)));
    }
    if !card.personality.is_empty() {
        sys_parts.push(format!("Personality: {}", expand_macros(&card.personality, &card.name, user)));
    }
    if !card.scenario.is_empty() {
        sys_parts.push(format!("Scenario: {}", expand_macros(&card.scenario, &card.name, user)));
    }
    if !wb_text.is_empty() {
        sys_parts.push(format!("World Info:\n{wb_text}"));
    }
    if !card.mes_example.is_empty() {
        let ex = expand_macros(&card.mes_example, &card.name, user);
        if ex.chars().count() <= budget / 4 {
            sys_parts.push(format!("Example Dialogue:\n{ex}"));
        }
    }
    if !card.post_history_instructions.is_empty() {
        sys_parts.push(expand_macros(&card.post_history_instructions, &card.name, user));
    }

    let system_content = sys_parts.join("\n\n");
    let mut used = system_content.chars().count();
    let mut kept_history = Vec::new();
    for msg in history.iter().rev() {
        let role = msg["role"].as_str().unwrap_or("user");
        let content = msg["content"].as_str().unwrap_or("");
        if content.trim().is_empty() {
            continue;
        }
        let len = content.chars().count();
        if used + len > budget && !kept_history.is_empty() {
            break;
        }
        used += len;
        kept_history.push(json!({
            "role": if role == "assistant" || role == "system" { role } else { "user" },
            "content": expand_macros(content, &card.name, user),
        }));
    }
    kept_history.reverse();

    let mut messages = Vec::with_capacity(kept_history.len() + 1);
    messages.push(json!({ "role": "system", "content": system_content }));
    messages.extend(kept_history);
    serde_json::to_string(&messages).map_err(|e| e.to_string())
}

#[cfg(test)]
mod tests {
    use super::*;

    fn make_png_with_text(keyword: &str, value: &str) -> Vec<u8> {
        let mut out = PNG_SIG.to_vec();
        let mut chunk_data = keyword.as_bytes().to_vec();
        chunk_data.push(0);
        chunk_data.extend_from_slice(value.as_bytes());
        out.extend_from_slice(&(chunk_data.len() as u32).to_be_bytes());
        out.extend_from_slice(b"tEXt");
        out.extend_from_slice(&chunk_data);
        out.extend_from_slice(&0u32.to_be_bytes()); // crc ignored by reader
        out.extend_from_slice(&0u32.to_be_bytes());
        out.extend_from_slice(b"IEND");
        out.extend_from_slice(&0u32.to_be_bytes());
        out
    }

    #[test]
    fn parses_png_v2_card_and_triggers_worldbook() {
        let raw_card = json!({
            "spec": "chara_card_v2",
            "data": {
                "name": "Aria",
                "description": "{{char}} helps {{user}} explore the harbor.",
                "first_mes": "Welcome, {{user}}!",
                "character_book": {
                    "entries": [
                        { "keys": ["lighthouse"], "content": "The old lighthouse blinks violet.", "enabled": true, "insertion_order": 20 },
                        { "keys": ["unused"], "content": "Should not trigger.", "enabled": true, "insertion_order": 30 },
                        { "keys": [], "constant": true, "content": "Port currency is silver crowns.", "enabled": true, "insertion_order": 10 }
                    ]
                }
            }
        });
        let png = make_png_with_text("chara", &B64.encode(raw_card.to_string().as_bytes()));
        let card = parse_tavern_card_bytes(&png).unwrap();
        assert_eq!(card.name, "Aria");
        assert!(!card.avatar_b64.is_empty());
        assert_eq!(card.worldbook.len(), 3);

        let history = json!([
            { "role": "user", "content": "Tell me about the lighthouse." }
        ]).to_string();
        let msgs_raw = build_tavern_messages(&serde_json::to_string(&card).unwrap(), &history, "Randy", 4096).unwrap();
        let msgs: Vec<Value> = serde_json::from_str(&msgs_raw).unwrap();
        let sys = msgs[0]["content"].as_str().unwrap();
        assert!(sys.contains("Aria helps Randy"));
        assert!(sys.contains("silver crowns"));
        assert!(sys.contains("blinks violet"));
        assert!(!sys.contains("Should not trigger"));
    }
}
