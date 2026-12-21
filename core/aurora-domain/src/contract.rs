use serde::{Deserialize, Serialize};
use std::sync::LazyLock;

pub const CONTRACT_RAW: &str = include_str!("../../../plugins/contract.json");

#[derive(Debug, Clone, Deserialize, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct PluginProtocol {
    pub api_version: u64,
    pub types: Vec<String>,
    pub media_kinds: Vec<String>,
    pub categories: Vec<String>,
    pub reverse_search_categories: Vec<String>,
}

#[derive(Debug, Clone, Deserialize, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct RepositoryBases {
    pub github_base: String,
    pub github_branch_prefix: String,
    pub mirror_base: String,
}

#[derive(Debug, Clone, Deserialize, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct ContractInfo {
    pub contract_version: u64,
    pub plugin_protocol: PluginProtocol,
    pub channels: Vec<String>,
    pub repositories: RepositoryBases,
    pub languages: Vec<String>,
}

static PARSED: LazyLock<ContractInfo> = LazyLock::new(|| {
    serde_json::from_str(CONTRACT_RAW).expect("embedded plugins/contract.json must be valid")
});

pub fn contract() -> &'static ContractInfo {
    &PARSED
}

pub fn contract_json() -> &'static str {
    CONTRACT_RAW
}

impl ContractInfo {
    pub fn channel_urls(&self, channel: &str) -> (String, String) {
        let gh = format!(
            "{}/{}{}/index.json",
            self.repositories.github_base.trim_end_matches('/'),
            self.repositories.github_branch_prefix,
            channel
        );
        let mirror = format!(
            "{}/{}/index.json",
            self.repositories.mirror_base.trim_end_matches('/'),
            channel
        );
        (gh, mirror)
    }

    pub fn is_valid_channel(&self, channel: &str) -> bool {
        self.channels.iter().any(|c| c == channel)
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn contract_contains_four_channels_and_dual_urls() {
        let info = contract();
        assert_eq!(info.plugin_protocol.api_version, 1);
        assert_eq!(info.channels.len(), 4);
        assert!(info.plugin_protocol.categories.contains(&"mainstream".into()));
        assert!(info.plugin_protocol.categories.contains(&"forum".into()));
        let (gh, mirror) = info.channel_urls("sources");
        assert!(gh.contains("RandyVae/AuroraShelf/plugins-sources/index.json"));
        assert_eq!(mirror, "https://bananarey.us/plugins/sources/index.json");
    }
}
