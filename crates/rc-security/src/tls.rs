use std::sync::{Arc, OnceLock};

use rustls::client::danger::{HandshakeSignatureValid, ServerCertVerified, ServerCertVerifier};
use rustls::crypto::{CryptoProvider, verify_tls12_signature, verify_tls13_signature};
use rustls::pki_types::{CertificateDer, ServerName, UnixTime};
use rustls::{
    ClientConfig, DigitallySignedStruct, Error as TlsError, ServerConfig, SignatureScheme,
};
use tokio_rustls::{TlsAcceptor, TlsConnector};

use crate::error::SecurityError;
use crate::identity::{DeviceIdentity, cert_fingerprint_sha256};

static CRYPTO_INIT: OnceLock<()> = OnceLock::new();

#[allow(deprecated)]
fn ring_provider() -> CryptoProvider {
    rustls::crypto::ring::default_provider()
}

/// Ensure the ring CryptoProvider is installed once process-wide.
pub fn ensure_crypto_provider() {
    CRYPTO_INIT.get_or_init(|| {
        let _ = ring_provider().install_default();
    });
}

/// Build a TLS 1.3 `TlsAcceptor` using the device's self-signed ECDSA P-256 identity.
pub fn build_tls_acceptor(identity: &DeviceIdentity) -> Result<TlsAcceptor, SecurityError> {
    ensure_crypto_provider();
    let provider = Arc::new(ring_provider());
    let config = ServerConfig::builder_with_provider(provider)
        .with_protocol_versions(&[&rustls::version::TLS13])
        .map_err(|e| SecurityError::TlsConfig(e.to_string()))?
        .with_no_client_auth()
        .with_single_cert(vec![identity.cert_der()], identity.private_key_der()?)
        .map_err(|e| SecurityError::TlsConfig(e.to_string()))?;

    Ok(TlsAcceptor::from(Arc::new(config)))
}

/// Build a TLS 1.3 `TlsConnector` with TOFU SHA-256 fingerprint verification.
/// If `expected_fingerprint` is `Some(fp)`, any mismatch aborts the TLS handshake immediately.
pub fn build_tls_connector(
    expected_fingerprint: Option<String>,
) -> Result<TlsConnector, SecurityError> {
    ensure_crypto_provider();
    let provider = Arc::new(ring_provider());
    let verifier = Arc::new(TofuCertVerifier {
        expected_fingerprint,
        provider: Arc::clone(&provider),
    });

    let config = ClientConfig::builder_with_provider(provider)
        .with_protocol_versions(&[&rustls::version::TLS13])
        .map_err(|e| SecurityError::TlsConfig(e.to_string()))?
        .dangerous()
        .with_custom_certificate_verifier(verifier)
        .with_no_client_auth();

    Ok(TlsConnector::from(Arc::new(config)))
}

/// Default SNI server name used for LAN IP connections.
pub fn default_server_name() -> Result<ServerName<'static>, SecurityError> {
    ServerName::try_from("lan-remote.local").map_err(|e| SecurityError::TlsConfig(e.to_string()))
}

/// Extract the SHA-256 fingerprint from the first peer certificate on a TLS connection.
pub fn peer_cert_fingerprint(certs: Option<&[CertificateDer<'_>]>) -> Option<String> {
    let first = certs?.first()?;
    Some(cert_fingerprint_sha256(first.as_ref()))
}

#[derive(Debug)]
struct TofuCertVerifier {
    expected_fingerprint: Option<String>,
    provider: Arc<CryptoProvider>,
}

impl ServerCertVerifier for TofuCertVerifier {
    fn verify_server_cert(
        &self,
        end_entity: &CertificateDer<'_>,
        _intermediates: &[CertificateDer<'_>],
        _server_name: &ServerName<'_>,
        _ocsp_response: &[u8],
        _now: UnixTime,
    ) -> Result<ServerCertVerified, TlsError> {
        let actual = cert_fingerprint_sha256(end_entity.as_ref());
        if let Some(expected) = &self.expected_fingerprint
            && !expected.eq_ignore_ascii_case(&actual)
        {
            return Err(TlsError::General(format!(
                "TOFU fingerprint mismatch: expected {expected}, got {actual}"
            )));
        }
        Ok(ServerCertVerified::assertion())
    }

    fn verify_tls12_signature(
        &self,
        message: &[u8],
        cert: &CertificateDer<'_>,
        dss: &DigitallySignedStruct,
    ) -> Result<HandshakeSignatureValid, TlsError> {
        verify_tls12_signature(
            message,
            cert,
            dss,
            &self.provider.signature_verification_algorithms,
        )
    }

    fn verify_tls13_signature(
        &self,
        message: &[u8],
        cert: &CertificateDer<'_>,
        dss: &DigitallySignedStruct,
    ) -> Result<HandshakeSignatureValid, TlsError> {
        verify_tls13_signature(
            message,
            cert,
            dss,
            &self.provider.signature_verification_algorithms,
        )
    }

    fn supported_verify_schemes(&self) -> Vec<SignatureScheme> {
        self.provider
            .signature_verification_algorithms
            .supported_schemes()
    }
}
