use aes_gcm::{
    aead::{Aead, KeyInit},
    Aes256Gcm, Nonce,
};
use base64::{engine::general_purpose::STANDARD as B64, Engine};
use thiserror::Error;

const MAGIC: &[u8; 5] = b"AGCM1";

#[derive(Debug, Error)]
pub enum CryptoBoxError {
    #[error("encryption key must be 32 bytes")]
    InvalidKeyLength,
    #[error("random generation failed")]
    RngFailed,
    #[error("encryption failed")]
    EncryptFailed,
    #[error("decryption failed")]
    DecryptFailed,
}

/// Authenticated AES-256-GCM envelope using the platform-protected 32-byte device key.
#[derive(Clone)]
pub struct SecretBox {
    cipher: Aes256Gcm,
}

impl SecretBox {
    pub fn new(key: &[u8]) -> Result<Self, CryptoBoxError> {
        if key.len() != 32 {
            return Err(CryptoBoxError::InvalidKeyLength);
        }
        let cipher = Aes256Gcm::new_from_slice(key).map_err(|_| CryptoBoxError::InvalidKeyLength)?;
        Ok(Self { cipher })
    }

    pub fn encrypt(&self, plaintext: &[u8]) -> Result<Vec<u8>, CryptoBoxError> {
        let mut nonce_bytes = [0u8; 12];
        getrandom::getrandom(&mut nonce_bytes).map_err(|_| CryptoBoxError::RngFailed)?;
        let nonce = Nonce::from_slice(&nonce_bytes);
        let ct = self
            .cipher
            .encrypt(nonce, plaintext)
            .map_err(|_| CryptoBoxError::EncryptFailed)?;
        let mut out = Vec::with_capacity(MAGIC.len() + 12 + ct.len());
        out.extend_from_slice(MAGIC);
        out.extend_from_slice(&nonce_bytes);
        out.extend_from_slice(&ct);
        Ok(out)
    }

    pub fn decrypt(&self, blob: &[u8]) -> Result<Vec<u8>, CryptoBoxError> {
        if blob.len() < MAGIC.len() + 12 + 16 || &blob[..MAGIC.len()] != MAGIC {
            return Err(CryptoBoxError::DecryptFailed);
        }
        let nonce = Nonce::from_slice(&blob[MAGIC.len()..MAGIC.len() + 12]);
        let ct = &blob[MAGIC.len() + 12..];
        self.cipher
            .decrypt(nonce, ct)
            .map_err(|_| CryptoBoxError::DecryptFailed)
    }

    pub fn encrypt_b64(&self, plaintext: &str) -> Result<String, CryptoBoxError> {
        Ok(B64.encode(self.encrypt(plaintext.as_bytes())?))
    }

    pub fn decrypt_b64(&self, encoded: &str) -> Result<String, CryptoBoxError> {
        let raw = B64.decode(encoded).map_err(|_| CryptoBoxError::DecryptFailed)?;
        let pt = self.decrypt(&raw)?;
        String::from_utf8(pt).map_err(|_| CryptoBoxError::DecryptFailed)
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn roundtrip_and_tamper_detection() {
        let key = [7u8; 32];
        let sb = SecretBox::new(&key).unwrap();
        let mut blob = sb.encrypt(b"session=secret-token").unwrap();
        assert_eq!(sb.decrypt(&blob).unwrap(), b"session=secret-token");
        let last = blob.len() - 1;
        blob[last] ^= 0xFF;
        assert!(sb.decrypt(&blob).is_err());
    }
}
