//! Pure-Rust Self-Signed ECDSA P-256 X.509 v3 Certificate Generator & DPAPI-protected Key Store.
//! Enables real TLS 1.2/1.3 HTTPS on port 8787 (alongside loopback HTTP on the same port!)
//! so Android `pc_server` / `shared_pc` / `FaceSyncManager` work cleanly under `cleartextTrafficPermitted="false"`.
use crate::dpapi;
use anyhow::{anyhow, Result};
use ring::rand::{SecureRandom, SystemRandom};
use ring::signature::{EcdsaKeyPair, KeyPair, ECDSA_P256_SHA256_ASN1_SIGNING};
use rustls::ServerConfig;
use rustls_pki_types::{CertificateDer, PrivateKeyDer, PrivatePkcs8KeyDer};
use sha2::{Digest, Sha256};
use std::fs;
use std::net::Ipv4Addr;
use std::path::Path;
use std::sync::Arc;
use tokio_rustls::TlsAcceptor;

pub struct LanTlsIdentity {
    pub acceptor: TlsAcceptor,
    pub cert_sha256_hex: String,
}

fn der_len(len: usize) -> Vec<u8> {
    if len < 0x80 {
        vec![len as u8]
    } else if len <= 0xFF {
        vec![0x81, len as u8]
    } else if len <= 0xFFFF {
        vec![0x82, (len >> 8) as u8, (len & 0xFF) as u8]
    } else {
        vec![
            0x83,
            ((len >> 16) & 0xFF) as u8,
            ((len >> 8) & 0xFF) as u8,
            (len & 0xFF) as u8,
        ]
    }
}

fn der_tlv(tag: u8, content: &[u8]) -> Vec<u8> {
    let mut out = Vec::with_capacity(1 + 4 + content.len());
    out.push(tag);
    out.extend_from_slice(&der_len(content.len()));
    out.extend_from_slice(content);
    out
}

fn der_seq(items: &[Vec<u8>]) -> Vec<u8> {
    let mut body = Vec::new();
    for it in items {
        body.extend_from_slice(it);
    }
    der_tlv(0x30, &body)
}

fn der_set(items: &[Vec<u8>]) -> Vec<u8> {
    let mut body = Vec::new();
    for it in items {
        body.extend_from_slice(it);
    }
    der_tlv(0x31, &body)
}

fn der_int(bytes: &[u8]) -> Vec<u8> {
    let mut v = bytes.to_vec();
    while v.len() > 1 && v[0] == 0x00 && (v[1] & 0x80) == 0 {
        v.remove(0);
    }
    if v.is_empty() || (v[0] & 0x80) != 0 {
        v.insert(0, 0x00);
    }
    der_tlv(0x02, &v)
}

fn der_bit_string(bytes: &[u8]) -> Vec<u8> {
    let mut body = Vec::with_capacity(1 + bytes.len());
    body.push(0x00); // 0 unused bits
    body.extend_from_slice(bytes);
    der_tlv(0x03, &body)
}

fn der_oid(arcs: &[u32]) -> Vec<u8> {
    let mut body = Vec::new();
    if arcs.len() >= 2 {
        body.push((arcs[0] * 40 + arcs[1]) as u8);
        for &arc in &arcs[2..] {
            let mut buf = Vec::new();
            let mut n = arc;
            buf.push((n & 0x7F) as u8);
            n >>= 7;
            while n > 0 {
                buf.push(((n & 0x7F) as u8) | 0x80);
                n >>= 7;
            }
            buf.reverse();
            body.extend_from_slice(&buf);
        }
    }
    der_tlv(0x06, &body)
}

fn generate_self_signed_ecdsa_p256(lan_ip: &str) -> Result<(Vec<u8>, Vec<u8>)> {
    let rng = SystemRandom::new();
    let pkcs8 = EcdsaKeyPair::generate_pkcs8(&ECDSA_P256_SHA256_ASN1_SIGNING, &rng)
        .map_err(|_| anyhow!("ECDSA P-256 key generation failed"))?;
    let pkcs8_der = pkcs8.as_ref().to_vec();
    let kp = EcdsaKeyPair::from_pkcs8(&ECDSA_P256_SHA256_ASN1_SIGNING, &pkcs8_der, &rng)
        .map_err(|_| anyhow!("ECDSA P-256 key parse failed"))?;

    // Version v3 = [0] EXPLICIT INTEGER 2
    let version = der_tlv(0xA0, &der_int(&[0x02]));

    // Positive 16-byte random serial number
    let mut serial_raw = [0u8; 16];
    rng.fill(&mut serial_raw)
        .map_err(|_| anyhow!("CSPRNG failed"))?;
    serial_raw[0] = (serial_raw[0] & 0x7F) | 0x01;
    let serial = der_int(&serial_raw);

    // AlgorithmIdentifier: ecdsa-with-SHA256 (1.2.840.10045.4.3.2)
    let sig_alg = der_seq(&[der_oid(&[1, 2, 840, 10045, 4, 3, 2])]);

    // Issuer & Subject: CN=SmartDoorCam LAN
    let cn_attr = der_seq(&[
        der_oid(&[2, 5, 4, 3]),
        der_tlv(0x0C, b"SmartDoorCam LAN"),
    ]);
    let name = der_seq(&[der_set(&[cn_attr])]);

    // Validity: 2025-01-01 to 2036-01-01
    let validity = der_seq(&[
        der_tlv(0x17, b"250101000000Z"),   // UTCTime
        der_tlv(0x17, b"360101000000Z"),   // UTCTime
    ]);

    // SubjectPublicKeyInfo: id-ecPublicKey (1.2.840.10045.2.1) + prime256v1 (1.2.840.10045.3.1.7)
    let spki = der_seq(&[
        der_seq(&[
            der_oid(&[1, 2, 840, 10045, 2, 1]),
            der_oid(&[1, 2, 840, 10045, 3, 1, 7]),
        ]),
        der_bit_string(kp.public_key().as_ref()),
    ]);

    // Extensions: BasicConstraints, KeyUsage, ExtendedKeyUsage (serverAuth), SubjectAltName
    let ext_basic = der_seq(&[
        der_oid(&[2, 5, 29, 19]),
        der_tlv(0x01, &[0xFF]), // critical = TRUE
        der_tlv(0x04, &der_seq(&[])),
    ]);
    // KeyUsage: digitalSignature (bit 0) -> 0x80 with 7 unused bits
    let ku_bits = der_tlv(0x03, &[0x07, 0x80]);
    let ext_ku = der_seq(&[
        der_oid(&[2, 5, 29, 15]),
        der_tlv(0x01, &[0xFF]),
        der_tlv(0x04, &ku_bits),
    ]);
    // ExtendedKeyUsage: id-kp-serverAuth (1.3.6.1.5.5.7.3.1)
    let ext_eku = der_seq(&[
        der_oid(&[2, 5, 29, 37]),
        der_tlv(0x04, &der_seq(&[der_oid(&[1, 3, 6, 1, 5, 5, 7, 3, 1])])),
    ]);

    // SubjectAltName: DNS:localhost, IP:127.0.0.1, IP:10.0.2.2, primary lan_ip, AND all local NIC IPv4s!
    let mut ips: Vec<Ipv4Addr> = vec![Ipv4Addr::new(127, 0, 0, 1), Ipv4Addr::new(10, 0, 2, 2)];
    if let Ok(ip) = lan_ip.parse::<Ipv4Addr>() {
        if !ips.contains(&ip) {
            ips.push(ip);
        }
    }
    if let Ok(host) = std::env::var("COMPUTERNAME").or_else(|_| std::env::var("HOSTNAME")) {
        if let Ok(addrs) = std::net::ToSocketAddrs::to_socket_addrs(&(host.as_str(), 0u16)) {
            for sa in addrs {
                if let std::net::IpAddr::V4(v4) = sa.ip() {
                    if !ips.contains(&v4) {
                        ips.push(v4);
                    }
                }
            }
        }
    }
    let mut san_entries = vec![der_tlv(0x82, b"localhost")];
    for ip in &ips {
        san_entries.push(der_tlv(0x87, &ip.octets()));
    }
    let ext_san = der_seq(&[
        der_oid(&[2, 5, 29, 17]),
        der_tlv(0x04, &der_seq(&san_entries)),
    ]);

    let extensions = der_tlv(0xA3, &der_seq(&[ext_basic, ext_ku, ext_eku, ext_san]));

    let tbs = der_seq(&[
        version, serial, sig_alg.clone(), name.clone(), validity, name, spki, extensions,
    ]);
    let sig = kp
        .sign(&rng, &tbs)
        .map_err(|_| anyhow!("ECDSA cert signing failed"))?;

    let cert_der = der_seq(&[tbs, sig_alg, der_bit_string(sig.as_ref())]);
    Ok((cert_der, pkcs8_der))
}

fn sha256_hex(bytes: &[u8]) -> String {
    let mut h = Sha256::new();
    h.update(bytes);
    hex::encode(h.finalize())
}

pub fn load_or_create_lan_tls(data_dir: &Path, lan_ip: &str) -> Result<LanTlsIdentity> {
    let cert_path = data_dir.join("server_cert.der");
    let key_path = data_dir.join("server_key.dpapi");
    let ip_path = data_dir.join("server_cert_ip.txt");

    let saved_ip = fs::read_to_string(&ip_path).unwrap_or_default();
    let (cert_der, key_der) = if saved_ip.trim() == lan_ip
        && cert_path.is_file()
        && key_path.is_file()
    {
        match (fs::read(&cert_path), dpapi::read_decrypted_file(&key_path)) {
            (Ok(c), Ok(k)) if !c.is_empty() && !k.is_empty() => (c, k),
            _ => {
                let (c, k) = generate_self_signed_ecdsa_p256(lan_ip)?;
                let _ = fs::write(&cert_path, &c);
                let _ = dpapi::write_encrypted_file(&key_path, &k);
                let _ = fs::write(&ip_path, lan_ip);
                (c, k)
            }
        }
    } else {
        let (c, k) = generate_self_signed_ecdsa_p256(lan_ip)?;
        let _ = fs::create_dir_all(data_dir);
        let _ = fs::write(&cert_path, &c);
        let _ = dpapi::write_encrypted_file(&key_path, &k);
        let _ = fs::write(&ip_path, lan_ip);
        (c, k)
    };

    let cert_sha256_hex = sha256_hex(&cert_der);
    let cert_chain = vec![CertificateDer::from(cert_der)];
    let priv_key = PrivateKeyDer::Pkcs8(PrivatePkcs8KeyDer::from(key_der));

    let mut cfg = ServerConfig::builder()
        .with_no_client_auth()
        .with_single_cert(cert_chain, priv_key)
        .map_err(|e| anyhow!("rustls ServerConfig error: {}", e))?;
    cfg.alpn_protocols = vec![b"http/1.1".to_vec()];

    Ok(LanTlsIdentity {
        acceptor: TlsAcceptor::from(Arc::new(cfg)),
        cert_sha256_hex,
    })
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn self_signed_p256_cert_loads_cleanly_in_rustls() {
        let _ = rustls::crypto::ring::default_provider().install_default();
        let (cert_der, key_der) = generate_self_signed_ecdsa_p256("192.168.100.2").expect("gen cert");
        assert!(cert_der.len() > 200);
        assert!(!key_der.is_empty());

        let cfg = ServerConfig::builder()
            .with_no_client_auth()
            .with_single_cert(
                vec![CertificateDer::from(cert_der.clone())],
                PrivateKeyDer::Pkcs8(PrivatePkcs8KeyDer::from(key_der)),
            );
        assert!(cfg.is_ok(), "rustls must accept generated DER cert: {:?}", cfg.err());
        assert_eq!(sha256_hex(&cert_der).len(), 64);
    }
}
