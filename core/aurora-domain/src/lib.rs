pub mod contract;
pub mod filter;
pub mod hls_rec;
pub mod lyrics;
pub mod tag_dict;
pub mod tavern;
pub mod version;
pub mod work_ref;

pub use contract::{contract, contract_json, ContractInfo, CONTRACT_RAW};
pub use filter::{default_block_presets, BlockConfig, BlockPreset, ContentFilter, FilterOutcome, WorkMetadata};
pub use hls_rec::{parse_hls_media_playlist, HlsSegment, ParsedHlsPlaylist};
pub use lyrics::{parse_timed_lyrics, LyricCue};
pub use tag_dict::{normalize_cjk_for_match, TagDictionary, TagEntry, TagSuggestion};
pub use tavern::{build_tavern_messages, parse_tavern_card_bytes, TavernCard, WorldbookEntry};
pub use version::{is_compatible, is_valid_plugin_key, SemVer};
pub use work_ref::{match_work_references, WorkReference};
