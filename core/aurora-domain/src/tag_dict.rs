use serde::{Deserialize, Serialize};
use std::collections::HashSet;

#[derive(Debug, Clone, Deserialize, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct TagEntry {
    pub namespace: String,
    pub name: String,
    pub translation: String,
    #[serde(default)]
    pub aliases: Vec<String>,
}

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct TagSuggestion {
    pub namespace: String,
    pub name: String,
    pub translation: String,
}

#[derive(Debug, Default)]
pub struct TagDictionary {
    entries: Vec<TagEntry>,
    normalized_keys: Vec<(String, String, Vec<String>)>,
}

impl TagDictionary {
    pub fn from_json(raw: &str) -> Result<Self, serde_json::Error> {
        let entries: Vec<TagEntry> = serde_json::from_str(raw)?;
        Ok(Self::from_entries(entries))
    }

    pub fn from_entries(entries: Vec<TagEntry>) -> Self {
        let normalized_keys = entries
            .iter()
            .map(|e| {
                (
                    normalize_cjk_for_match(&e.name),
                    normalize_cjk_for_match(&e.translation),
                    e.aliases.iter().map(|a| normalize_cjk_for_match(a)).collect(),
                )
            })
            .collect();
        Self { entries, normalized_keys }
    }

    pub fn len(&self) -> usize {
        self.entries.len()
    }

    pub fn is_empty(&self) -> bool {
        self.entries.is_empty()
    }

    pub fn suggest(&self, query: &str, limit: usize) -> Vec<TagSuggestion> {
        let needle = normalize_cjk_for_match(query.trim());
        if needle.is_empty() || limit == 0 {
            return Vec::new();
        }
        let mut ranked: Vec<(u8, usize, &TagEntry)> = Vec::new();
        for (idx, entry) in self.entries.iter().enumerate() {
            let (ref name_n, ref tr_n, ref aliases_n) = self.normalized_keys[idx];
            let rank = if name_n == &needle || tr_n == &needle || aliases_n.iter().any(|a| a == &needle) {
                0
            } else if name_n.starts_with(&needle) || tr_n.starts_with(&needle) || aliases_n.iter().any(|a| a.starts_with(&needle)) {
                1
            } else if name_n.contains(&needle) || tr_n.contains(&needle) || aliases_n.iter().any(|a| a.contains(&needle)) {
                2
            } else {
                continue;
            };
            ranked.push((rank, idx, entry));
        }
        ranked.sort_by_key(|(rank, idx, _)| (*rank, *idx));
        let mut seen = HashSet::new();
        let mut out = Vec::with_capacity(limit.min(ranked.len()));
        for (_, _, entry) in ranked {
            let key = format!("{}:{}", entry.namespace, entry.name);
            if seen.insert(key) {
                out.push(TagSuggestion {
                    namespace: entry.namespace.clone(),
                    name: entry.name.clone(),
                    translation: entry.translation.clone(),
                });
                if out.len() >= limit {
                    break;
                }
            }
        }
        out
    }
}

/// Compact Traditional-to-Simplified CJK folding table for local tag search matching.
/// Displayed tag names and upstream queries are never rewritten.
pub fn normalize_cjk_for_match(input: &str) -> String {
    input
        .chars()
        .map(|ch| match ch {
            '愛' => '爱', '學' => '学', '業' => '业', '東' => '东', '絲' => '丝',
            '兩' => '两', '嚴' => '严', '喪' => '丧', '個' => '个', '為' => '为',
            '麗' => '丽', '舉' => '举', '義' => '义', '樂' => '乐', '習' => '习',
            '書' => '书', '亂' => '乱', '爭' => '争', '產' => '产', '親' => '亲',
            '億' => '亿', '僅' => '仅', '從' => '从', '倉' => '仓', '優' => '优',
            '體' => '体', '俠' => '侠', '側' => '侧', '價' => '价', '兒' => '儿',
            '內' => '内', '軍' => '军', '寫' => '写', '決' => '决', '準' => '准',
            '處' => '处', '剛' => '刚', '創' => '创', '劇' => '剧', '動' => '动',
            '務' => '务', '勝' => '胜', '雙' => '双', '發' => '发', '變' => '变',
            '後' => '后', '國' => '国', '圖' => '图', '團' => '团', '聲' => '声',
            '壓' => '压', '頭' => '头', '奪' => '夺', '夾' => '夹', '婦' => '妇',
            '媽' => '妈', '實' => '实', '寬' => '宽', '導' => '导', '層' => '层',
            '歲' => '岁', '島' => '岛', '師' => '师', '帶' => '带', '廣' => '广',
            '強' => '强', '歸' => '归', '戀' => '恋', '惡' => '恶', '戰' => '战',
            '戲' => '戏', '擴' => '扩', '掃' => '扫', '擔' => '担', '擬' => '拟',
            '攝' => '摄', '敵' => '敌', '數' => '数', '無' => '无', '時' => '时',
            '會' => '会', '殺' => '杀', '極' => '极', '標' => '标', '檢' => '检',
            '樣' => '样', '權' => '权', '歡' => '欢', '漢' => '汉', '潔' => '洁',
            '濕' => '湿', '澤' => '泽', '滿' => '满', '熱' => '热', '獨' => '独',
            '獵' => '猎', '獸' => '兽', '環' => '环', '電' => '电', '畫' => '画',
            '癡' => '痴', '監' => '监', '碼' => '码', '種' => '种', '筆' => '笔',
            '簡' => '简', '類' => '类', '純' => '纯', '紙' => '纸', '級' => '级',
            '線' => '线', '組' => '组', '經' => '经', '結' => '结', '絕' => '绝',
            '綠' => '绿', '網' => '网', '總' => '总', '繪' => '绘', '繼' => '继',
            '聯' => '联', '臉' => '脸', '腳' => '脚', '萬' => '万', '著' => '着',
            '補' => '补', '裝' => '装', '製' => '制', '裏' => '里', '視' => '视',
            '覺' => '觉', '觀' => '观', '譯' => '译', '記' => '记', '語' => '语',
            '說' => '说', '誰' => '谁', '課' => '课', '調' => '调', '論' => '论',
            '讀' => '读', '讓' => '让', '讚' => '赞', '豐' => '丰', '貝' => '贝',
            '賣' => '卖', '貨' => '货', '質' => '质', '資' => '资', '車' => '车',
            '轉' => '转', '輕' => '轻', '較' => '较', '邊' => '边', '過' => '过',
            '運' => '运', '還' => '还', '這' => '这', '進' => '进', '連' => '连',
            '選' => '选', '長' => '长', '門' => '门', '閉' => '闭', '開' => '开',
            '間' => '间', '關' => '关', '陰' => '阴', '隨' => '随', '雜' => '杂',
            '靜' => '静', '響' => '响', '頁' => '页', '頂' => '顶', '項' => '项',
            '順' => '顺', '須' => '须', '預' => '预', '題' => '题', '額' => '额',
            '風' => '风', '飛' => '飞', '飾' => '饰', '館' => '馆', '驅' => '驱',
            '驗' => '验', '齒' => '齿', '齊' => '齐', '龍' => '龙', '華' => '华',
            '園' => '园', '對' => '对', '襪' => '袜', '專' => '专', '輯' => '辑',
            '宮' => '宫', '縛' => '缚', '觸' => '触', '異' => '异', '單' => '单',
            '姊' => '姐', '妺' => '妹', '蘿' => '萝', '莉' => '莉', '禦' => '御',
            '熟' => '熟',
            other => other,
        })
        .flat_map(|c| c.to_lowercase())
        .collect()
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn suggests_with_simplified_traditional_folding() {
        let dict = TagDictionary::from_entries(vec![
            TagEntry { namespace: "female".into(), name: "stockings".into(), translation: "丝袜".into(), aliases: vec!["黑丝".into()] },
            TagEntry { namespace: "other".into(), name: "full color".into(), translation: "全彩".into(), aliases: vec![] },
            TagEntry { namespace: "other".into(), name: "chinese".into(), translation: "汉化".into(), aliases: vec![] },
        ]);
        let hits = dict.suggest("絲襪", 10);
        assert_eq!(hits.len(), 1);
        assert_eq!(hits[0].name, "stockings");
        assert_eq!(hits[0].translation, "丝袜");
        let hits2 = dict.suggest("漢化", 10);
        assert_eq!(hits2.len(), 1);
        assert_eq!(hits2[0].name, "chinese");
    }
}
