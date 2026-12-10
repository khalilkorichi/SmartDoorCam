//! Windows DPAPI (`CryptProtectData` / `CryptUnprotectData`) authenticated at-rest encryption.
//! Envelope format: magic `b"SDCD1"` (5 bytes) + raw DPAPI blob (user-scoped, TPM/DPAPI-protected).
//! Shared byte-for-byte with `ai-worker/vision_worker.py` (`ctypes.windll.crypt32`).
use anyhow::{anyhow, Result};
use std::fs;
use std::path::Path;

pub const DPAPI_MAGIC: &[u8; 5] = b"SDCD1";

pub fn is_dpapi_envelope(data: &[u8]) -> bool {
    data.len() > DPAPI_MAGIC.len() && &data[..DPAPI_MAGIC.len()] == DPAPI_MAGIC
}

#[cfg(windows)]
pub fn protect_bytes(plain: &[u8]) -> Result<Vec<u8>> {
    use std::ptr::{null, null_mut};
    use windows_sys::Win32::Foundation::LocalFree;
    use windows_sys::Win32::Security::Cryptography::{
        CryptProtectData, CRYPTPROTECT_UI_FORBIDDEN, CRYPT_INTEGER_BLOB,
    };

    let mut in_blob = CRYPT_INTEGER_BLOB {
        cbData: plain.len() as u32,
        pbData: plain.as_ptr() as *mut u8,
    };
    let mut out_blob = CRYPT_INTEGER_BLOB {
        cbData: 0,
        pbData: null_mut(),
    };

    let ok = unsafe {
        CryptProtectData(
            &mut in_blob,
            null(),
            null(),
            null_mut(),
            null(),
            CRYPTPROTECT_UI_FORBIDDEN,
            &mut out_blob,
        )
    };
    if ok == 0 || out_blob.pbData.is_null() {
        return Err(anyhow!("Windows DPAPI CryptProtectData failed"));
    }

    let mut result = Vec::with_capacity(DPAPI_MAGIC.len() + out_blob.cbData as usize);
    result.extend_from_slice(DPAPI_MAGIC);
    unsafe {
        let slice = std::slice::from_raw_parts(out_blob.pbData, out_blob.cbData as usize);
        result.extend_from_slice(slice);
        LocalFree(out_blob.pbData as _);
    }
    Ok(result)
}

#[cfg(windows)]
pub fn unprotect_bytes(raw: &[u8]) -> Result<Vec<u8>> {
    if !is_dpapi_envelope(raw) {
        // Transparent migration support for legacy plaintext files prior to DPAPI hardening
        return Ok(raw.to_vec());
    }
    use std::ptr::{null, null_mut};
    use windows_sys::Win32::Foundation::LocalFree;
    use windows_sys::Win32::Security::Cryptography::{
        CryptUnprotectData, CRYPTPROTECT_UI_FORBIDDEN, CRYPT_INTEGER_BLOB,
    };

    let cipher = &raw[DPAPI_MAGIC.len()..];
    let mut in_blob = CRYPT_INTEGER_BLOB {
        cbData: cipher.len() as u32,
        pbData: cipher.as_ptr() as *mut u8,
    };
    let mut out_blob = CRYPT_INTEGER_BLOB {
        cbData: 0,
        pbData: null_mut(),
    };

    let ok = unsafe {
        CryptUnprotectData(
            &mut in_blob,
            null_mut(),
            null(),
            null_mut(),
            null(),
            CRYPTPROTECT_UI_FORBIDDEN,
            &mut out_blob,
        )
    };
    if ok == 0 || out_blob.pbData.is_null() {
        return Err(anyhow!("Windows DPAPI CryptUnprotectData failed"));
    }

    let plain = unsafe {
        let slice = std::slice::from_raw_parts(out_blob.pbData, out_blob.cbData as usize);
        let v = slice.to_vec();
        LocalFree(out_blob.pbData as _);
        v
    };
    Ok(plain)
}

#[cfg(not(windows))]
pub fn protect_bytes(plain: &[u8]) -> Result<Vec<u8>> {
    Ok(plain.to_vec())
}

#[cfg(not(windows))]
pub fn unprotect_bytes(raw: &[u8]) -> Result<Vec<u8>> {
    Ok(raw.to_vec())
}

pub fn write_encrypted_file(path: &Path, plain: &[u8]) -> Result<()> {
    if let Some(parent) = path.parent() {
        fs::create_dir_all(parent)?;
    }
    let sealed = protect_bytes(plain)?;
    let tmp = path.with_file_name(format!(
        ".tmp_{}_{}",
        path.file_name().and_then(|s| s.to_str()).unwrap_or("file"),
        uuid::Uuid::new_v4().simple()
    ));
    #[cfg(unix)]
    {
        use std::io::Write;
        use std::os::unix::fs::OpenOptionsExt;
        let mut f = fs::OpenOptions::new()
            .create(true)
            .truncate(true)
            .write(true)
            .mode(0o600)
            .open(&tmp)?;
        f.write_all(&sealed)?;
        f.sync_all()?;
    }
    #[cfg(not(unix))]
    {
        fs::write(&tmp, &sealed)?;
    }
    if fs::rename(&tmp, path).is_err() {
        #[cfg(unix)]
        {
            let _ = fs::remove_file(&tmp);
            return Err(anyhow!("atomic rename failed for {}", path.display()));
        }
        #[cfg(not(unix))]
        {
            fs::write(path, &sealed)?;
            let _ = fs::remove_file(&tmp);
        }
    }
    Ok(())
}

pub fn read_decrypted_file(path: &Path) -> Result<Vec<u8>> {
    let raw = fs::read(path)?;
    unprotect_bytes(&raw)
}

pub fn read_decrypted_string(path: &Path) -> Result<String> {
    let bytes = read_decrypted_file(path)?;
    Ok(String::from_utf8(bytes)?)
}

/// One-time migration sealing any pre-existing plaintext file with DPAPI `SDCD1` in place.
#[cfg(windows)]
pub fn migrate_file_if_plaintext(path: &Path) {
    if !path.is_file() {
        return;
    }
    if let Ok(raw) = fs::read(path) {
        if !raw.is_empty() && !is_dpapi_envelope(&raw) {
            let _ = write_encrypted_file(path, &raw);
        }
    }
}

#[cfg(not(windows))]
pub fn migrate_file_if_plaintext(_path: &Path) {
    // On Unix/Linux, files are protected by strict 0600 permissions instead of Windows DPAPI.
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    #[cfg(windows)]
    fn dpapi_roundtrip_and_tamper_detection() {
        let secret = b"SmartDoorCam-Biometric-128D-Secret-Payload";
        let sealed = protect_bytes(secret).expect("DPAPI protect");
        assert!(is_dpapi_envelope(&sealed));
        assert_ne!(&sealed[DPAPI_MAGIC.len()..], secret);

        let dec = unprotect_bytes(&sealed).expect("DPAPI unprotect");
        assert_eq!(dec, secret);

        // Tampered DPAPI blob must fail integrity check
        let mut bad = sealed.clone();
        let last = bad.len() - 1;
        bad[last] ^= 0xFF;
        assert!(unprotect_bytes(&bad).is_err());

        // Legacy plaintext passthrough works cleanly
        let legacy = b"{\"plain\":true}";
        assert!(!is_dpapi_envelope(legacy));
        assert_eq!(unprotect_bytes(legacy).unwrap(), legacy);
    }

    #[test]
    #[cfg(not(windows))]
    fn unix_storage_roundtrip() {
        let secret = b"SmartDoorCam-Unix-Payload";
        let sealed = protect_bytes(secret).expect("protect");
        assert_eq!(unprotect_bytes(&sealed).unwrap(), secret);
    }
}
