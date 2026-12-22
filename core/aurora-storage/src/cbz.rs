use crate::db::StorageError;
use flate2::read::DeflateDecoder;
use serde::{Deserialize, Serialize};
use std::fs::File;
use std::io::{Read, Write};
use std::path::{Component, Path, PathBuf};

const MAX_CBZ_ENTRIES: usize = 500;
const MAX_CBZ_TOTAL_BYTES: u64 = 512 * 1024 * 1024;
const LOCAL_SIG: u32 = 0x0403_4b50;
const CENTRAL_SIG: u32 = 0x0201_4b50;
const END_SIG: u32 = 0x0605_4b50;

#[derive(Debug, Clone, Serialize, Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct CbzImportSummary {
    pub title: String,
    pub series: String,
    pub writer: String,
    pub page_paths: Vec<String>,
    pub total_bytes: u64,
}

fn sanitize_zip_name(name: &str) -> String {
    let cleaned = name.replace('\\', "/");
    let parts: Vec<&str> = cleaned
        .split('/')
        .filter(|s| !s.is_empty() && *s != "." && *s != "..")
        .collect();
    if parts.is_empty() {
        "page.bin".to_owned()
    } else {
        parts.join("_")
    }
}

fn is_safe_relative_path(raw: &str) -> Option<PathBuf> {
    if raw.contains('\0') || raw.starts_with('/') || raw.starts_with('\\') {
        return None;
    }
    let normalized = raw.replace('\\', "/");
    let p = Path::new(&normalized);
    let mut out = PathBuf::new();
    for comp in p.components() {
        match comp {
            Component::Normal(seg) => out.push(seg),
            _ => return None,
        }
    }
    if out.as_os_str().is_empty() {
        None
    } else {
        Some(out)
    }
}

fn is_image_name(name: &str) -> bool {
    let lower = name.to_ascii_lowercase();
    lower.ends_with(".jpg")
        || lower.ends_with(".jpeg")
        || lower.ends_with(".png")
        || lower.ends_with(".webp")
        || lower.ends_with(".gif")
        || lower.ends_with(".avif")
}

/// Writes a standards-compliant CBZ (uncompressed STORE ZIP with CRC-32) containing
/// `ComicInfo.xml` and image pages with zero recompression loss.
pub fn export_cbz(
    pages: &[(String, Vec<u8>)],
    comic_info_xml: &str,
    out_path: &Path,
) -> Result<u64, StorageError> {
    if let Some(parent) = out_path.parent() {
        std::fs::create_dir_all(parent)?;
    }
    let mut file = File::create(out_path)?;
    let mut entries: Vec<(String, Vec<u8>)> = Vec::with_capacity(pages.len() + 1);
    if !comic_info_xml.trim().is_empty() {
        entries.push(("ComicInfo.xml".to_owned(), comic_info_xml.as_bytes().to_vec()));
    }
    for (name, data) in pages {
        entries.push((sanitize_zip_name(name), data.clone()));
    }

    struct CentralEntry {
        name: Vec<u8>,
        crc: u32,
        size: u32,
        offset: u32,
    }
    let mut central = Vec::with_capacity(entries.len());
    let mut offset: u64 = 0;

    for (name, data) in &entries {
        let name_bytes = name.as_bytes();
        let crc = crc32fast::hash(data);
        let size = u32::try_from(data.len()).map_err(|_| {
            StorageError::Io(std::io::Error::new(
                std::io::ErrorKind::InvalidInput,
                "CBZ entry exceeds 4 GiB",
            ))
        })?;
        let local_offset = u32::try_from(offset).map_err(|_| {
            StorageError::Io(std::io::Error::new(
                std::io::ErrorKind::InvalidInput,
                "CBZ archive exceeds 4 GiB",
            ))
        })?;

        // Local file header (method 0 = STORE, UTF-8 flag bit 11 = 0x0800)
        file.write_all(&LOCAL_SIG.to_le_bytes())?;
        file.write_all(&20u16.to_le_bytes())?; // version needed
        file.write_all(&0x0800u16.to_le_bytes())?; // general purpose flags
        file.write_all(&0u16.to_le_bytes())?; // STORE
        file.write_all(&0u16.to_le_bytes())?; // mod time
        file.write_all(&0u16.to_le_bytes())?; // mod date
        file.write_all(&crc.to_le_bytes())?;
        file.write_all(&size.to_le_bytes())?;
        file.write_all(&size.to_le_bytes())?;
        file.write_all(&(name_bytes.len() as u16).to_le_bytes())?;
        file.write_all(&0u16.to_le_bytes())?; // extra len
        file.write_all(name_bytes)?;
        file.write_all(data)?;
        offset += 30 + name_bytes.len() as u64 + data.len() as u64;

        central.push(CentralEntry {
            name: name_bytes.to_vec(),
            crc,
            size,
            offset: local_offset,
        });
    }

    let cd_start = offset;
    for ce in &central {
        file.write_all(&CENTRAL_SIG.to_le_bytes())?;
        file.write_all(&20u16.to_le_bytes())?; // version made by
        file.write_all(&20u16.to_le_bytes())?; // version needed
        file.write_all(&0x0800u16.to_le_bytes())?; // UTF-8
        file.write_all(&0u16.to_le_bytes())?; // STORE
        file.write_all(&0u16.to_le_bytes())?;
        file.write_all(&0u16.to_le_bytes())?;
        file.write_all(&ce.crc.to_le_bytes())?;
        file.write_all(&ce.size.to_le_bytes())?;
        file.write_all(&ce.size.to_le_bytes())?;
        file.write_all(&(ce.name.len() as u16).to_le_bytes())?;
        file.write_all(&0u16.to_le_bytes())?; // extra len
        file.write_all(&0u16.to_le_bytes())?; // comment len
        file.write_all(&0u16.to_le_bytes())?; // disk start
        file.write_all(&0u16.to_le_bytes())?; // internal attr
        file.write_all(&0u32.to_le_bytes())?; // external attr
        file.write_all(&ce.offset.to_le_bytes())?;
        file.write_all(&ce.name)?;
        offset += 46 + ce.name.len() as u64;
    }
    let cd_size = offset - cd_start;
    file.write_all(&END_SIG.to_le_bytes())?;
    file.write_all(&0u16.to_le_bytes())?;
    file.write_all(&0u16.to_le_bytes())?;
    file.write_all(&(central.len() as u16).to_le_bytes())?;
    file.write_all(&(central.len() as u16).to_le_bytes())?;
    file.write_all(&(cd_size as u32).to_le_bytes())?;
    file.write_all(&(cd_start as u32).to_le_bytes())?;
    file.write_all(&0u16.to_le_bytes())?;
    file.flush()?;
    Ok(offset + 22)
}

fn read_u16_le(bytes: &[u8], off: usize) -> Option<u16> {
    Some(u16::from_le_bytes([*bytes.get(off)?, *bytes.get(off + 1)?]))
}

fn read_u32_le(bytes: &[u8], off: usize) -> Option<u32> {
    Some(u32::from_le_bytes([
        *bytes.get(off)?,
        *bytes.get(off + 1)?,
        *bytes.get(off + 2)?,
        *bytes.get(off + 3)?,
    ]))
}

fn extract_xml_tag(xml: &str, tag: &str) -> String {
    let open = format!("<{tag}>");
    let close = format!("</{tag}>");
    let Some(s) = xml.find(&open) else { return String::new(); };
    let rest = &xml[s + open.len()..];
    let Some(e) = rest.find(&close) else { return String::new(); };
    rest[..e]
        .replace("&amp;", "&")
        .replace("&lt;", "<")
        .replace("&gt;", ">")
        .trim()
        .to_owned()
}

/// Safely imports a CBZ (ZIP STORE/DEFLATE) archive into `dest_dir`, guarding against
/// path traversal, entry-count abuse, and zip bombs.
pub fn import_cbz(cbz_path: &Path, dest_dir: &Path) -> Result<CbzImportSummary, StorageError> {
    let bytes = std::fs::read(cbz_path)?;
    if bytes.len() < 22 {
        return Err(StorageError::Io(std::io::Error::new(
            std::io::ErrorKind::InvalidData,
            "CBZ archive too small",
        )));
    }
    std::fs::create_dir_all(dest_dir)?;

    let eocd_search_start = bytes.len().saturating_sub(65_557);
    let mut eocd_pos = None;
    let mut i = bytes.len() - 22;
    loop {
        if read_u32_le(&bytes, i) == Some(END_SIG) {
            eocd_pos = Some(i);
            break;
        }
        if i == eocd_search_start {
            break;
        }
        i -= 1;
    }
    let eocd = eocd_pos.ok_or_else(|| {
        StorageError::Io(std::io::Error::new(
            std::io::ErrorKind::InvalidData,
            "Missing ZIP end-of-central-directory",
        ))
    })?;
    let entry_count = read_u16_le(&bytes, eocd + 10).unwrap_or(0) as usize;
    if entry_count > MAX_CBZ_ENTRIES {
        return Err(StorageError::Io(std::io::Error::new(
            std::io::ErrorKind::InvalidData,
            "CBZ exceeds maximum page count (500)",
        )));
    }
    let mut cd_off = read_u32_le(&bytes, eocd + 16).unwrap_or(0) as usize;

    let mut page_paths = Vec::new();
    let mut total_bytes: u64 = 0;
    let mut title = String::new();
    let mut series = String::new();
    let mut writer = String::new();

    for _ in 0..entry_count {
        if read_u32_le(&bytes, cd_off) != Some(CENTRAL_SIG) {
            break;
        }
        let method = read_u16_le(&bytes, cd_off + 10).unwrap_or(99);
        let comp_size = read_u32_le(&bytes, cd_off + 20).unwrap_or(0) as usize;
        let uncomp_size = read_u32_le(&bytes, cd_off + 24).unwrap_or(0) as u64;
        let name_len = read_u16_le(&bytes, cd_off + 28).unwrap_or(0) as usize;
        let extra_len = read_u16_le(&bytes, cd_off + 30).unwrap_or(0) as usize;
        let comment_len = read_u16_le(&bytes, cd_off + 32).unwrap_or(0) as usize;
        let local_off = read_u32_le(&bytes, cd_off + 42).unwrap_or(0) as usize;
        let name_start = cd_off + 46;
        let name_end = name_start + name_len;
        if name_end > bytes.len() {
            break;
        }
        let name = String::from_utf8_lossy(&bytes[name_start..name_end]).into_owned();
        cd_off = name_end + extra_len + comment_len;

        if name.ends_with('/') {
            continue;
        }
        let Some(safe_rel) = is_safe_relative_path(&name) else {
            return Err(StorageError::Io(std::io::Error::new(
                std::io::ErrorKind::InvalidData,
                "Unsafe path inside CBZ",
            )));
        };
        if total_bytes.saturating_add(uncomp_size) > MAX_CBZ_TOTAL_BYTES {
            return Err(StorageError::Io(std::io::Error::new(
                std::io::ErrorKind::InvalidData,
                "CBZ exceeds uncompressed size limit",
            )));
        }

        if read_u32_le(&bytes, local_off) != Some(LOCAL_SIG) {
            continue;
        }
        let l_name_len = read_u16_le(&bytes, local_off + 26).unwrap_or(0) as usize;
        let l_extra_len = read_u16_le(&bytes, local_off + 28).unwrap_or(0) as usize;
        let data_start = local_off + 30 + l_name_len + l_extra_len;
        let data_end = data_start + comp_size;
        if data_end > bytes.len() {
            continue;
        }
        let compressed = &bytes[data_start..data_end];
        let payload = match method {
            0 => compressed.to_vec(),
            8 => {
                let remaining = MAX_CBZ_TOTAL_BYTES - total_bytes;
                let mut dec = DeflateDecoder::new(compressed).take(remaining + 1);
                let mut out = Vec::new();
                dec.read_to_end(&mut out)?;
                if out.len() as u64 > remaining {
                    return Err(StorageError::Io(std::io::Error::new(
                        std::io::ErrorKind::InvalidData,
                        "CBZ zip bomb rejected",
                    )));
                }
                out
            }
            _ => continue,
        };

        total_bytes += payload.len() as u64;
        if name.eq_ignore_ascii_case("ComicInfo.xml") || name.to_ascii_lowercase().ends_with("/comicinfo.xml") {
            let xml = String::from_utf8_lossy(&payload);
            title = extract_xml_tag(&xml, "Title");
            series = extract_xml_tag(&xml, "Series");
            writer = extract_xml_tag(&xml, "Writer");
            continue;
        }
        if !is_image_name(&name) {
            continue;
        }
        let flat_name = safe_rel.to_string_lossy().replace('/', "_");
        let dest_file = dest_dir.join(&flat_name);
        std::fs::write(&dest_file, &payload)?;
        page_paths.push(dest_file.to_string_lossy().into_owned());
    }

    page_paths.sort();
    Ok(CbzImportSummary {
        title,
        series,
        writer,
        page_paths,
        total_bytes,
    })
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn cbz_export_and_import_roundtrip() {
        let dir = tempfile::tempdir().unwrap();
        let cbz_path = dir.path().join("demo.cbz");
        let out_dir = dir.path().join("unpacked");
        let pages = vec![
            ("001.png".to_owned(), b"PNGDATA1".to_vec()),
            ("002.jpg".to_owned(), b"JPGDATA2".to_vec()),
        ];
        let xml = "<ComicInfo><Title>Test Vol 1</Title><Series>Aurora</Series><Writer>Randy</Writer></ComicInfo>";
        let written = export_cbz(&pages, xml, &cbz_path).unwrap();
        assert!(written > 100);
        let summary = import_cbz(&cbz_path, &out_dir).unwrap();
        assert_eq!(summary.title, "Test Vol 1");
        assert_eq!(summary.series, "Aurora");
        assert_eq!(summary.writer, "Randy");
        assert_eq!(summary.page_paths.len(), 2);
        assert_eq!(std::fs::read(&summary.page_paths[0]).unwrap(), b"PNGDATA1");
    }
}
