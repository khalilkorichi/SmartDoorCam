//! Seekable Chunked AES-256-GCM Video Encryption (`SDCV1`) — byte-for-byte compatible with Android `SecurityCrypto.kt`.
//! Header (32B): "SDCV1"(5) | chunkSize(4B BE) | plainSize(8B BE) | noncePrefix(12B) | reserved(3B)
//! Each chunk k: AES-256-GCM(chunk_k, iv = noncePrefix XOR k, aad = "SDCV1:" || k || plainSize) + 16B tag.
//! Provides O(1) HTTP 206 Range seek with constant ~130 KB RAM and zero Tokio blocking.
use crate::dpapi;
use anyhow::{anyhow, Result};
use ring::aead::{Aad, LessSafeKey, Nonce, UnboundKey, AES_256_GCM};
use ring::rand::{SecureRandom, SystemRandom};
use std::fs::{self, File};
use std::io::{Read, SeekFrom, Write};
use std::path::Path;
use tokio::io::{AsyncReadExt, AsyncSeekExt, AsyncWrite, AsyncWriteExt};

pub const SDCV1_MAGIC: &[u8; 5] = b"SDCV1";
pub const SDCV1_HEADER_SIZE: usize = 32;
pub const SDCV1_CHUNK_SIZE: usize = 65536;
pub const SDCV1_TAG_SIZE: usize = 16;

#[derive(Debug, Clone)]
pub struct Sdcv1Header {
    pub chunk_size: usize,
    pub plain_size: u64,
    pub nonce_prefix: [u8; 12],
}

pub fn load_or_create_video_dek(data_dir: &Path) -> Result<[u8; 32]> {
    let p = data_dir.join(".video_dek.dpapi");
    if p.is_file() {
        if let Ok(raw) = dpapi::read_decrypted_file(&p) {
            if raw.len() == 32 {
                let mut key = [0u8; 32];
                key.copy_from_slice(&raw);
                return Ok(key);
            }
        }
    }
    let mut key = [0u8; 32];
    SystemRandom::new()
        .fill(&mut key)
        .map_err(|_| anyhow!("CSPRNG failed"))?;
    dpapi::write_encrypted_file(&p, &key)?;
    Ok(key)
}

fn derive_chunk_iv(nonce_prefix: &[u8; 12], chunk_idx: u64) -> [u8; 12] {
    let mut iv = *nonce_prefix;
    let idx_be = chunk_idx.to_be_bytes();
    for i in 0..8 {
        iv[4 + i] ^= idx_be[i];
    }
    iv
}

fn build_chunk_aad(chunk_idx: u64, plain_size: u64) -> [u8; 22] {
    let mut aad = [0u8; 22];
    aad[0..5].copy_from_slice(SDCV1_MAGIC);
    aad[5] = b':';
    aad[6..14].copy_from_slice(&chunk_idx.to_be_bytes());
    aad[14..22].copy_from_slice(&plain_size.to_be_bytes());
    aad
}

pub fn parse_header_bytes(hdr: &[u8; SDCV1_HEADER_SIZE]) -> Option<Sdcv1Header> {
    if &hdr[0..5] != SDCV1_MAGIC {
        return None;
    }
    let chunk_size = u32::from_be_bytes([hdr[5], hdr[6], hdr[7], hdr[8]]) as usize;
    let plain_size = u64::from_be_bytes([
        hdr[9], hdr[10], hdr[11], hdr[12], hdr[13], hdr[14], hdr[15], hdr[16],
    ]);
    if !(4096..=1024 * 1024).contains(&chunk_size) {
        return None;
    }
    let mut nonce_prefix = [0u8; 12];
    nonce_prefix.copy_from_slice(&hdr[17..29]);
    Some(Sdcv1Header {
        chunk_size,
        plain_size,
        nonce_prefix,
    })
}

pub fn read_sdcv1_header(path: &Path) -> Option<Sdcv1Header> {
    let mut f = File::open(path).ok()?;
    let mut hdr = [0u8; SDCV1_HEADER_SIZE];
    f.read_exact(&mut hdr).ok()?;
    parse_header_bytes(&hdr)
}

pub fn is_sdcv1_file(path: &Path) -> bool {
    read_sdcv1_header(path).is_some()
}

pub fn read_sdcv1_plain_len(path: &Path) -> u64 {
    if let Some(h) = read_sdcv1_header(path) {
        h.plain_size
    } else {
        fs::metadata(path).map(|m| m.len()).unwrap_or(0)
    }
}

pub fn encrypt_bytes_to_sdcv1_file(dek: &[u8; 32], plain: &[u8], dst: &Path) -> Result<u64> {
    let plain_size = plain.len() as u64;
    let mut nonce_prefix = [0u8; 12];
    SystemRandom::new()
        .fill(&mut nonce_prefix)
        .map_err(|_| anyhow!("CSPRNG failed"))?;
    let unbound = UnboundKey::new(&AES_256_GCM, dek).map_err(|_| anyhow!("AES key init failed"))?;
    let key = LessSafeKey::new(unbound);

    let mut hdr = [0u8; SDCV1_HEADER_SIZE];
    hdr[0..5].copy_from_slice(SDCV1_MAGIC);
    hdr[5..9].copy_from_slice(&(SDCV1_CHUNK_SIZE as u32).to_be_bytes());
    hdr[9..17].copy_from_slice(&plain_size.to_be_bytes());
    hdr[17..29].copy_from_slice(&nonce_prefix);

    let tmp = dst.with_file_name(format!(
        ".tmp_sdcv_{}",
        dst.file_name().and_then(|s| s.to_str()).unwrap_or("vid.mp4")
    ));
    let mut out = File::create(&tmp)?;
    out.write_all(&hdr)?;

    for (idx, chunk) in plain.chunks(SDCV1_CHUNK_SIZE).enumerate() {
        let iv = derive_chunk_iv(&nonce_prefix, idx as u64);
        let aad = build_chunk_aad(idx as u64, plain_size);
        let mut buf = chunk.to_vec();
        key.seal_in_place_append_tag(Nonce::assume_unique_for_key(iv), Aad::from(&aad), &mut buf)
            .map_err(|_| anyhow!("SDCV1 seal failed"))?;
        out.write_all(&buf)?;
    }
    out.flush()?;
    drop(out);

    if fs::rename(&tmp, dst).is_err() {
        fs::copy(&tmp, dst)?;
        let _ = fs::remove_file(&tmp);
    }
    Ok(plain_size)
}

pub fn encrypt_file_in_place(dek: &[u8; 32], path: &Path) -> Result<u64> {
    if !path.is_file() {
        return Ok(0);
    }
    if let Some(h) = read_sdcv1_header(path) {
        return Ok(h.plain_size);
    }
    let plain_size = fs::metadata(path)?.len();
    if plain_size < 1024 {
        return Ok(plain_size);
    }
    let mut nonce_prefix = [0u8; 12];
    SystemRandom::new()
        .fill(&mut nonce_prefix)
        .map_err(|_| anyhow!("CSPRNG failed"))?;
    let unbound = UnboundKey::new(&AES_256_GCM, dek).map_err(|_| anyhow!("AES key init failed"))?;
    let key = LessSafeKey::new(unbound);

    let mut hdr = [0u8; SDCV1_HEADER_SIZE];
    hdr[0..5].copy_from_slice(SDCV1_MAGIC);
    hdr[5..9].copy_from_slice(&(SDCV1_CHUNK_SIZE as u32).to_be_bytes());
    hdr[9..17].copy_from_slice(&plain_size.to_be_bytes());
    hdr[17..29].copy_from_slice(&nonce_prefix);

    let tmp = path.with_file_name(format!(
        ".tmp_sdcv_{}",
        path.file_name().and_then(|s| s.to_str()).unwrap_or("vid.mp4")
    ));
    {
        let mut inp = File::open(path)?;
        let mut out = File::create(&tmp)?;
        out.write_all(&hdr)?;
        let mut in_buf = vec![0u8; SDCV1_CHUNK_SIZE];
        let mut chunk_idx = 0u64;
        loop {
            let mut filled = 0usize;
            while filled < SDCV1_CHUNK_SIZE {
                let n = inp.read(&mut in_buf[filled..])?;
                if n == 0 {
                    break;
                }
                filled += n;
            }
            if filled == 0 {
                break;
            }
            let iv = derive_chunk_iv(&nonce_prefix, chunk_idx);
            let aad = build_chunk_aad(chunk_idx, plain_size);
            let mut buf = in_buf[..filled].to_vec();
            key.seal_in_place_append_tag(
                Nonce::assume_unique_for_key(iv),
                Aad::from(&aad),
                &mut buf,
            )
            .map_err(|_| anyhow!("SDCV1 seal failed"))?;
            out.write_all(&buf)?;
            chunk_idx += 1;
        }
        out.flush()?;
    }

    if fs::rename(&tmp, path).is_err() {
        fs::copy(&tmp, path)?;
        let _ = fs::remove_file(&tmp);
    }
    Ok(plain_size)
}

pub async fn stream_decrypt_sdcv1_range<S: AsyncWrite + Unpin>(
    dek: &[u8; 32],
    file: &mut tokio::fs::File,
    hdr: &Sdcv1Header,
    start: u64,
    end_inclusive: u64,
    out: &mut S,
) -> Result<()> {
    if hdr.plain_size == 0 || start > end_inclusive || start >= hdr.plain_size {
        return Ok(());
    }
    let clamped_end = end_inclusive.min(hdr.plain_size - 1);
    let chunk_size_u64 = hdr.chunk_size as u64;
    let first_chunk = start / chunk_size_u64;
    let last_chunk = clamped_end / chunk_size_u64;
    let stride = chunk_size_u64 + SDCV1_TAG_SIZE as u64;

    let unbound = UnboundKey::new(&AES_256_GCM, dek).map_err(|_| anyhow!("AES key init failed"))?;
    let key = LessSafeKey::new(unbound);

    for chunk_idx in first_chunk..=last_chunk {
        let plain_offset = chunk_idx * chunk_size_u64;
        let expected_plain_len = (hdr.plain_size - plain_offset).min(chunk_size_u64) as usize;
        let enc_len = expected_plain_len + SDCV1_TAG_SIZE;
        let disk_offset = SDCV1_HEADER_SIZE as u64 + chunk_idx * stride;

        file.seek(SeekFrom::Start(disk_offset)).await?;
        let mut buf = vec![0u8; enc_len];
        file.read_exact(&mut buf).await?;

        let iv = derive_chunk_iv(&hdr.nonce_prefix, chunk_idx);
        let aad = build_chunk_aad(chunk_idx, hdr.plain_size);
        let plain = key
            .open_in_place(Nonce::assume_unique_for_key(iv), Aad::from(&aad), &mut buf)
            .map_err(|_| anyhow!("SDCV1 chunk authentication failed"))?;

        let slice_start = if chunk_idx == first_chunk {
            (start - plain_offset) as usize
        } else {
            0
        };
        let slice_end = if chunk_idx == last_chunk {
            (clamped_end - plain_offset + 1) as usize
        } else {
            plain.len()
        };
        if slice_start < slice_end && slice_end <= plain.len() {
            out.write_all(&plain[slice_start..slice_end]).await?;
        }
    }
    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;

    #[tokio::test]
    async fn sdcv1_roundtrip_range_seek_and_tamper_detection() {
        let mut dek = [0u8; 32];
        SystemRandom::new().fill(&mut dek).unwrap();
        let mut plain = vec![0u8; 200_123];
        SystemRandom::new().fill(&mut plain).unwrap();

        let tmp = std::env::temp_dir().join(format!("test_sdcv1_{}.mp4", uuid::Uuid::new_v4()));
        let saved = encrypt_bytes_to_sdcv1_file(&dek, &plain, &tmp).expect("encrypt");
        assert_eq!(saved, plain.len() as u64);
        assert!(is_sdcv1_file(&tmp));
        assert_eq!(read_sdcv1_plain_len(&tmp), plain.len() as u64);

        let hdr = read_sdcv1_header(&tmp).expect("hdr");
        let mut f = tokio::fs::File::open(&tmp).await.unwrap();
        let mut range_out = Vec::new();
        stream_decrypt_sdcv1_range(&dek, &mut f, &hdr, 60_000, 150_000, &mut range_out)
            .await
            .expect("range decrypt");
        assert_eq!(range_out, plain[60_000..=150_000]);

        // Tamper chunk 2 -> must fail GCM tag verification
        let mut raw = fs::read(&tmp).unwrap();
        raw[100_000] ^= 0xFF;
        fs::write(&tmp, &raw).unwrap();
        let mut f2 = tokio::fs::File::open(&tmp).await.unwrap();
        let mut bad_out = Vec::new();
        assert!(
            stream_decrypt_sdcv1_range(&dek, &mut f2, &hdr, 65_536, 131_071, &mut bad_out)
                .await
                .is_err()
        );
        let _ = fs::remove_file(&tmp);
    }
}
