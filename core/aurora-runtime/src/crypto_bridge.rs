use aes::Aes128;
use aes::Aes256;
use base64::{engine::general_purpose::STANDARD as B64, Engine};
use cbc::cipher::{block_padding::Pkcs7, BlockDecryptMut, KeyInit, KeyIvInit};
use hmac::{Hmac, Mac};
use md5::Md5;
use serde_json::{json, Value};
use sha1::Sha1;
use sha2::{Digest, Sha256};

type Aes128CbcDec = cbc::Decryptor<Aes128>;
type Aes256CbcDec = cbc::Decryptor<Aes256>;
type HmacSha256 = Hmac<Sha256>;

pub fn dispatch_crypto(op: &str, args: &Value) -> Result<Value, &'static str> {
    match op {
        "crypto.md5Hex" => {
            if let Some(arr) = args["input"].as_array() {
                let out: Vec<String> = arr
                    .iter()
                    .map(|v| {
                        let s = v.as_str().unwrap_or("");
                        hex::encode(Md5::digest(s.as_bytes()))
                    })
                    .collect();
                Ok(json!(out))
            } else {
                let s = args["input"].as_str().unwrap_or("");
                Ok(json!(hex::encode(Md5::digest(s.as_bytes()))))
            }
        }
        "crypto.sha1Hex" => {
            let s = args["input"].as_str().unwrap_or("");
            Ok(json!(hex::encode(Sha1::digest(s.as_bytes()))))
        }
        "crypto.sha256Hex" => {
            let s = args["input"].as_str().unwrap_or("");
            Ok(json!(hex::encode(Sha256::digest(s.as_bytes()))))
        }
        "crypto.hmacSha256Hex" => {
            let key = args["key"].as_str().unwrap_or("");
            let input = args["input"].as_str().unwrap_or("");
            let mut mac = <HmacSha256 as Mac>::new_from_slice(key.as_bytes()).map_err(|_| "CONFIG")?;
            mac.update(input.as_bytes());
            Ok(json!(hex::encode(mac.finalize().into_bytes())))
        }
        "crypto.aesEcbDecrypt" => {
            let raw = B64.decode(args["data"].as_str().unwrap_or("")).map_err(|_| "CONFIG")?;
            let key = args["key"].as_str().unwrap_or("").as_bytes();
            let decrypted = aes_ecb_decrypt_pkcs7(&raw, key).ok_or("CONFIG")?;
            Ok(json!(B64.encode(decrypted)))
        }
        "crypto.aesCbcDecrypt" => {
            let raw = B64.decode(args["data"].as_str().unwrap_or("")).map_err(|_| "CONFIG")?;
            let key = args["key"].as_str().unwrap_or("").as_bytes();
            let iv = args["iv"].as_str().unwrap_or("").as_bytes();
            if iv.len() != 16 {
                return Err("CONFIG");
            }
            let mut buf = raw;
            let pt = match key.len() {
                16 => Aes128CbcDec::new_from_slices(key, iv)
                    .map_err(|_| "CONFIG")?
                    .decrypt_padded_mut::<Pkcs7>(&mut buf)
                    .map_err(|_| "CONFIG")?,
                32 => Aes256CbcDec::new_from_slices(key, iv)
                    .map_err(|_| "CONFIG")?
                    .decrypt_padded_mut::<Pkcs7>(&mut buf)
                    .map_err(|_| "CONFIG")?,
                _ => return Err("CONFIG"),
            };
            Ok(json!(B64.encode(pt)))
        }
        "crypto.randomBytes" => {
            let len = args["length"].as_u64().unwrap_or(0) as usize;
            if len == 0 || len > 65_536 {
                return Err("CONFIG");
            }
            let mut out = vec![0u8; len];
            getrandom::getrandom(&mut out).map_err(|_| "CONFIG")?;
            Ok(json!(B64.encode(out)))
        }
        "crypto.uuid" => {
            let mut b = [0u8; 16];
            getrandom::getrandom(&mut b).map_err(|_| "CONFIG")?;
            b[6] = (b[6] & 0x0f) | 0x40;
            b[8] = (b[8] & 0x3f) | 0x80;
            Ok(json!(format!(
                "{:02x}{:02x}{:02x}{:02x}-{:02x}{:02x}-{:02x}{:02x}-{:02x}{:02x}-{:02x}{:02x}{:02x}{:02x}{:02x}{:02x}",
                b[0], b[1], b[2], b[3], b[4], b[5], b[6], b[7],
                b[8], b[9], b[10], b[11], b[12], b[13], b[14], b[15]
            )))
        }
        _ => Err("UNSUPPORTED"),
    }
}

fn aes_ecb_decrypt_pkcs7(data: &[u8], key: &[u8]) -> Option<Vec<u8>> {
    use aes::cipher::BlockDecrypt;
    if data.is_empty() || data.len() % 16 != 0 {
        return None;
    }
    let mut out = data.to_vec();
    match key.len() {
        16 => {
            let cipher = Aes128::new_from_slice(key).ok()?;
            for chunk in out.chunks_exact_mut(16) {
                cipher.decrypt_block(chunk.into());
            }
        }
        32 => {
            let cipher = Aes256::new_from_slice(key).ok()?;
            for chunk in out.chunks_exact_mut(16) {
                cipher.decrypt_block(chunk.into());
            }
        }
        _ => return None,
    }
    let pad = *out.last()? as usize;
    if pad == 0 || pad > 16 || pad > out.len() {
        return None;
    }
    if !out[out.len() - pad..].iter().all(|&b| b as usize == pad) {
        return None;
    }
    out.truncate(out.len() - pad);
    Some(out)
}
