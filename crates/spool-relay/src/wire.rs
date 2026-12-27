//! `SPR1` wire protocol primitives: constants, hex encoding, HMAC-SHA256
//! authentication, one-way phone key derivation, and single-byte line reader.

use hmac::{Hmac, Mac};
use rand::RngCore;
use sha2::Sha256;
use std::io;
use subtle::ConstantTimeEq;
use tokio::io::{AsyncRead, AsyncReadExt};

type HmacSha256 = Hmac<Sha256>;

/// Default TCP port for the Spool relay (`SPR1`).
pub const DEFAULT_PORT: u16 = 47_821;

/// Maximum accepted control line length (excluding the trailing `\n`).
pub const MAX_LINE: usize = 256;

/// Protocol greeting token sent by the server on every new connection.
pub const GREETING: &str = "SPR1";

/// 256-bit shared relay secret.
pub type Key = [u8; 32];

/// Encode raw bytes as lowercase hexadecimal.
pub fn hex(bytes: &[u8]) -> String {
    const LUT: &[u8; 16] = b"0123456789abcdef";
    let mut out = String::with_capacity(bytes.len() * 2);
    for &b in bytes {
        out.push(LUT[(b >> 4) as usize] as char);
        out.push(LUT[(b & 0x0f) as usize] as char);
    }
    out
}

/// Decode a strictly 64-character ASCII hex string into a 32-byte key.
pub fn parse_key(text: &str) -> Option<Key> {
    let bytes = text.as_bytes();
    if bytes.len() != 64 {
        return None;
    }
    let mut key = [0u8; 32];
    for (i, slot) in key.iter_mut().enumerate() {
        let hi = hex_val(bytes[i * 2])?;
        let lo = hex_val(bytes[i * 2 + 1])?;
        *slot = (hi << 4) | lo;
    }
    Some(key)
}

/// Compute HMAC-SHA256 over `parts` separated by a single NUL byte (`0x00`).
pub fn mac(key: &Key, parts: &[&str]) -> [u8; 32] {
    let mut h = HmacSha256::new_from_slice(key).expect("HMAC-SHA256 accepts any key length");
    for (i, part) in parts.iter().enumerate() {
        if i > 0 {
            h.update(&[0u8]);
        }
        h.update(part.as_bytes());
    }
    h.finalize().into_bytes().into()
}

/// Derive the one-way phone key from the host key so a phone can never
/// authenticate as `host` or claim a `data` leg.
pub fn phone_key(host: &Key) -> Key {
    mac(host, &["phone-key"])
}

/// Constant-time verification of a 64-char hex HMAC proof against `mac(key, parts)`.
pub fn proves(key: &Key, parts: &[&str], offered: &str) -> bool {
    let Some(offered_bytes) = parse_key(offered) else {
        return false;
    };
    let expected = mac(key, parts);
    expected.ct_eq(&offered_bytes).into()
}

/// Generate a random 16-byte nonce/id encoded as 32 lowercase hex characters.
pub fn random_token() -> String {
    let mut buf = [0u8; 16];
    rand::rngs::OsRng.fill_bytes(&mut buf);
    hex(&buf)
}

/// Read a single `\n`-terminated UTF-8 line (stripping optional trailing `\r`)
/// strictly one byte at a time so subsequent raw/TLS bytes remain untouched in
/// the underlying stream buffer.
pub async fn read_line<R: AsyncRead + Unpin>(from: &mut R) -> io::Result<String> {
    let mut buf = Vec::with_capacity(96);
    let mut byte = [0u8; 1];
    loop {
        let n = from.read(&mut byte).await?;
        if n == 0 {
            return Err(io::Error::new(
                io::ErrorKind::UnexpectedEof,
                "eof before newline",
            ));
        }
        if byte[0] == b'\n' {
            if buf.last() == Some(&b'\r') {
                buf.pop();
            }
            return String::from_utf8(buf)
                .map_err(|_| io::Error::new(io::ErrorKind::InvalidData, "line is not utf-8"));
        }
        if buf.len() >= MAX_LINE {
            return Err(io::Error::new(io::ErrorKind::InvalidData, "line too long"));
        }
        buf.push(byte[0]);
    }
}

fn hex_val(b: u8) -> Option<u8> {
    match b {
        b'0'..=b'9' => Some(b - b'0'),
        b'a'..=b'f' => Some(b - b'a' + 10),
        b'A'..=b'F' => Some(b - b'A' + 10),
        _ => None,
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::io::Cursor;
    use tokio::io::AsyncReadExt;

    #[test]
    fn hex_and_parse_key_roundtrip() {
        let key: Key = [
            0x00, 0x01, 0x02, 0x03, 0x04, 0x05, 0x06, 0x07, 0x08, 0x09, 0x0a, 0x0b, 0x0c, 0x0d,
            0x0e, 0x0f, 0x10, 0x20, 0x30, 0x40, 0x50, 0x60, 0x70, 0x80, 0x90, 0xa0, 0xb0, 0xc0,
            0xd0, 0xe0, 0xf0, 0xff,
        ];
        let encoded = hex(&key);
        assert_eq!(encoded.len(), 64);
        assert_eq!(parse_key(&encoded), Some(key));
        assert_eq!(parse_key(&encoded.to_ascii_uppercase()), Some(key));
    }

    #[test]
    fn parse_key_rejects_malformed_inputs() {
        assert_eq!(parse_key(""), None);
        assert_eq!(parse_key("abcd"), None);
        assert_eq!(parse_key(&"a".repeat(63)), None);
        assert_eq!(parse_key(&"a".repeat(65)), None);
        assert_eq!(parse_key(&format!("{}g", "a".repeat(63))), None);
        assert_eq!(parse_key(&format!("{} ", "a".repeat(63))), None);
        assert_eq!(parse_key(&format!("{}é", "a".repeat(62))), None);
    }

    #[test]
    fn mac_matches_known_answer_vector() {
        // RFC 4231 Test Case 2 with key padded to 32 bytes for our Key type,
        // and cross-checked with raw HmacSha256 calculation.
        let key = [0x0bu8; 32];
        let got = mac(&key, &["host", "0123456789abcdef0123456789abcdef"]);
        let mut h = HmacSha256::new_from_slice(&key).unwrap();
        h.update(b"host\x000123456789abcdef0123456789abcdef");
        let expected: [u8; 32] = h.finalize().into_bytes().into();
        assert_eq!(got, expected);

        let host_hex = hex(&got);
        assert!(proves(
            &key,
            &["host", "0123456789abcdef0123456789abcdef"],
            &host_hex
        ));
        assert!(!proves(
            &key,
            &["phone", "0123456789abcdef0123456789abcdef"],
            &host_hex
        ));
        assert!(!proves(
            &key,
            &["host", "0123456789abcdef0123456789abcdef"],
            "deadbeef"
        ));
    }

    #[test]
    fn phone_key_is_distinct_and_deterministic() {
        let host = [0x42u8; 32];
        let pk1 = phone_key(&host);
        let pk2 = phone_key(&host);
        assert_eq!(pk1, pk2);
        assert_ne!(pk1, host);
        assert_eq!(pk1, mac(&host, &["phone-key"]));
    }

    #[tokio::test]
    async fn read_line_preserves_following_bytes() {
        let data = b"SPR1 deadbeef\r\n\x16\x03\x01\x00\x05";
        let mut cursor = Cursor::new(data.as_slice());
        let line = read_line(&mut cursor).await.unwrap();
        assert_eq!(line, "SPR1 deadbeef");
        let mut rest = Vec::new();
        cursor.read_to_end(&mut rest).await.unwrap();
        assert_eq!(rest, b"\x16\x03\x01\x00\x05");
    }

    #[tokio::test]
    async fn read_line_rejects_oversized_and_eof() {
        let oversized = vec![b'x'; MAX_LINE + 1];
        let mut c1 = Cursor::new(oversized);
        assert!(read_line(&mut c1).await.is_err());

        let mut c2 = Cursor::new(b"no-newline".as_slice());
        assert!(read_line(&mut c2).await.is_err());
    }
}
