use std::path::Path;

use rcgen::{CertificateParams, DistinguishedName, DnType, KeyPair, PKCS_ECDSA_P256_SHA256};
use rustls_pki_types::{CertificateDer, PrivateKeyDer, pem::PemObject};
use sha2::{Digest, Sha256};

use crate::error::SecurityError;

/// Device cryptographic identity (ECDSA P-256 self-signed X.509 certificate + key).
#[derive(Debug, Clone)]
pub struct DeviceIdentity {
    pub device_id: String,
    pub cert_pem: String,
    pub key_pem: String,
    pub cert_der: Vec<u8>,
    pub fingerprint: String,
}

impl DeviceIdentity {
    /// Generate a fresh ephemeral ECDSA P-256 self-signed identity.
    pub fn generate(device_id: impl Into<String>) -> Result<Self, SecurityError> {
        let device_id = device_id.into();
        let mut params = CertificateParams::new(vec![
            device_id.clone(),
            "localhost".to_string(),
            "lan-remote.local".to_string(),
        ])
        .map_err(|e| SecurityError::CertGen(e.to_string()))?;

        let mut dn = DistinguishedName::new();
        dn.push(DnType::CommonName, device_id.clone());
        dn.push(DnType::OrganizationName, "LAN Remote Control");
        params.distinguished_name = dn;

        let key_pair = KeyPair::generate_for(&PKCS_ECDSA_P256_SHA256)
            .map_err(|e| SecurityError::CertGen(e.to_string()))?;
        let cert = params
            .self_signed(&key_pair)
            .map_err(|e| SecurityError::CertGen(e.to_string()))?;

        let cert_pem = cert.pem();
        let key_pem = key_pair.serialize_pem();
        let cert_der = cert.der().to_vec();
        let fingerprint = cert_fingerprint_sha256(&cert_der);

        Ok(Self {
            device_id,
            cert_pem,
            key_pem,
            cert_der,
            fingerprint,
        })
    }

    /// Load an existing identity from `dir/{cert.pem, key.pem}` or generate & persist a new one.
    pub fn load_or_generate(dir: &Path, device_id: &str) -> Result<Self, SecurityError> {
        let cert_path = dir.join("cert.pem");
        let key_path = dir.join("key.pem");

        if cert_path.exists() && key_path.exists() {
            let cert_pem = std::fs::read_to_string(&cert_path)?;
            let key_pem = std::fs::read_to_string(&key_path)?;
            let cert_der = CertificateDer::from_pem_slice(cert_pem.as_bytes())
                .map_err(|e| SecurityError::InvalidPem(e.to_string()))?
                .to_vec();
            let _ = PrivateKeyDer::from_pem_slice(key_pem.as_bytes())
                .map_err(|e| SecurityError::InvalidPem(e.to_string()))?;
            let fingerprint = cert_fingerprint_sha256(&cert_der);
            return Ok(Self {
                device_id: device_id.to_string(),
                cert_pem,
                key_pem,
                cert_der,
                fingerprint,
            });
        }

        std::fs::create_dir_all(dir)?;
        let identity = Self::generate(device_id)?;
        std::fs::write(&cert_path, &identity.cert_pem)?;
        std::fs::write(&key_path, &identity.key_pem)?;
        Ok(identity)
    }

    pub fn cert_der(&self) -> CertificateDer<'static> {
        CertificateDer::from(self.cert_der.clone())
    }

    pub fn private_key_der(&self) -> Result<PrivateKeyDer<'static>, SecurityError> {
        PrivateKeyDer::from_pem_slice(self.key_pem.as_bytes())
            .map_err(|e| SecurityError::InvalidPem(e.to_string()))
    }
}

/// Compute uppercase colon-separated SHA-256 fingerprint (e.g. `AA:BB:CC:...`).
pub fn cert_fingerprint_sha256(cert_der: &[u8]) -> String {
    let digest = Sha256::digest(cert_der);
    let mut out = String::with_capacity(digest.len() * 3 - 1);
    for (i, b) in digest.iter().enumerate() {
        if i > 0 {
            out.push(':');
        }
        use std::fmt::Write;
        let _ = write!(out, "{b:02X}");
    }
    out
}
