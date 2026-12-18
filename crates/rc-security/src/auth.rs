use hmac::{Hmac, Mac};
use rand::RngCore;
use rand::rngs::OsRng;
use sha2::Sha256;

type HmacSha256 = Hmac<Sha256>;

/// Generate a cryptographically random 6-digit numeric pairing PIN (`"000000".."999999"`).
pub fn generate_pin() -> String {
    let mut bytes = [0u8; 4];
    OsRng.fill_bytes(&mut bytes);
    let n = u32::from_be_bytes(bytes) % 1_000_000;
    format!("{n:06}")
}

/// Generate a cryptographically random 32-byte nonce or session token.
pub fn generate_random_32() -> [u8; 32] {
    let mut out = [0u8; 32];
    OsRng.fill_bytes(&mut out);
    out
}

/// Compute `HMAC-SHA256(key = secret, message = nonce)`.
pub fn compute_auth_hmac(secret: &[u8], nonce: &[u8; 32]) -> [u8; 32] {
    // HMAC accepts keys of any length; new_from_slice only fails for unsupported algorithms.
    let mut mac = match HmacSha256::new_from_slice(secret) {
        Ok(m) => m,
        Err(_) => unreachable!("HMAC-SHA256 accepts any key length"),
    };
    mac.update(nonce);
    let result = mac.finalize().into_bytes();
    let mut out = [0u8; 32];
    out.copy_from_slice(&result);
    out
}

/// Constant-time verification of `HMAC-SHA256(key = secret, message = nonce)`.
pub fn verify_auth_hmac(secret: &[u8], nonce: &[u8; 32], candidate: &[u8; 32]) -> bool {
    let mut mac = match HmacSha256::new_from_slice(secret) {
        Ok(m) => m,
        Err(_) => return false,
    };
    mac.update(nonce);
    mac.verify_slice(candidate).is_ok()
}
