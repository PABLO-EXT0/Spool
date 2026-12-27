use std::collections::HashSet;
use std::env;
use std::fs::File;
use std::io::Read;
use std::path::{Path, PathBuf};

use serde::{Deserialize, Serialize};

const MAX_FILE_BYTES: u64 = 256 * 1024;
const MAX_SERVERS: usize = 8;
const MAX_HOST_LEN: usize = 253;

#[derive(Debug, Clone, PartialEq, Eq, Serialize, Deserialize)]
pub struct UnderpassServer {
    pub name: String,
    pub host: String,
}

#[derive(Debug, Deserialize)]
struct RawServerEntry {
    #[serde(default)]
    name: String,
    #[serde(default)]
    host: String,
}

#[derive(Debug, Deserialize)]
#[serde(untagged)]
enum RawServerFile {
    List(Vec<RawServerEntry>),
    Wrapped { servers: Vec<RawServerEntry> },
}

pub fn default_underpass_path() -> Option<PathBuf> {
    if let Some(xdg) = env::var_os("XDG_DATA_HOME").filter(|v| !v.is_empty()) {
        return Some(PathBuf::from(xdg).join("vortexmc-apps/underpass-servers.json"));
    }
    let home = env::var_os("HOME").filter(|v| !v.is_empty())?;
    Some(PathBuf::from(home).join(".local/share/vortexmc-apps/underpass-servers.json"))
}

pub fn discover_underpass_servers() -> Vec<UnderpassServer> {
    match default_underpass_path() {
        Some(path) => read_underpass_servers(&path),
        None => Vec::new(),
    }
}

pub fn read_underpass_servers(path: &Path) -> Vec<UnderpassServer> {
    let file = match File::open(path) {
        Ok(f) => f,
        Err(_) => return Vec::new(),
    };

    if let Ok(meta) = file.metadata() {
        if !meta.is_file() || meta.len() > MAX_FILE_BYTES {
            return Vec::new();
        }
    }

    let mut buf = Vec::new();
    if file.take(MAX_FILE_BYTES + 1).read_to_end(&mut buf).is_err() {
        return Vec::new();
    }
    if (buf.len() as u64) > MAX_FILE_BYTES {
        return Vec::new();
    }

    parse_underpass_servers(&buf)
}

pub fn parse_underpass_servers(bytes: &[u8]) -> Vec<UnderpassServer> {
    if bytes.is_empty() || (bytes.len() as u64) > MAX_FILE_BYTES {
        return Vec::new();
    }

    let raw: RawServerFile = match serde_json::from_slice(bytes) {
        Ok(v) => v,
        Err(_) => return Vec::new(),
    };

    let entries = match raw {
        RawServerFile::List(list) => list,
        RawServerFile::Wrapped { servers } => servers,
    };

    let mut seen = HashSet::new();
    let mut out = Vec::new();

    for entry in entries {
        let host = entry.host.trim();
        if host.is_empty() || host.len() > MAX_HOST_LEN {
            continue;
        }
        let key = host.to_ascii_lowercase();
        if !seen.insert(key) {
            continue;
        }
        let name = entry.name.trim();
        out.push(UnderpassServer {
            name: if name.is_empty() {
                host.to_string()
            } else {
                name.to_string()
            },
            host: host.to_string(),
        });
        if out.len() >= MAX_SERVERS {
            break;
        }
    }

    out
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::fs;
    use std::time::{SystemTime, UNIX_EPOCH};

    fn unique_temp_path(label: &str) -> PathBuf {
        let nanos = SystemTime::now()
            .duration_since(UNIX_EPOCH)
            .unwrap()
            .as_nanos();
        std::env::temp_dir().join(format!("spool-underpass-test-{label}-{nanos}.json"))
    }

    #[test]
    fn missing_empty_and_invalid_json_return_empty() {
        let missing = unique_temp_path("missing");
        assert!(read_underpass_servers(&missing).is_empty());

        assert!(parse_underpass_servers(b"").is_empty());
        assert!(parse_underpass_servers(b"not json").is_empty());
        assert!(parse_underpass_servers(b"{\"unrelated\": 1}").is_empty());
    }

    #[test]
    fn deduplicates_case_insensitively_filters_and_caps_at_eight() {
        let long_host = "a".repeat(254);
        let json = serde_json::json!([
            { "name": "Primary", "host": "relay.example.com" },
            { "name": "Duplicate", "host": "RELAY.EXAMPLE.COM" },
            { "name": "Empty", "host": "   " },
            { "name": "TooLong", "host": long_host },
            { "name": "", "host": "s2.example.com" },
            { "name": "S3", "host": "s3.example.com" },
            { "name": "S4", "host": "s4.example.com" },
            { "name": "S5", "host": "s5.example.com" },
            { "name": "S6", "host": "s6.example.com" },
            { "name": "S7", "host": "s7.example.com" },
            { "name": "S8", "host": "s8.example.com" },
            { "name": "S9", "host": "s9.example.com" }
        ]);
        let path = unique_temp_path("dedup");
        fs::write(&path, serde_json::to_vec(&json).unwrap()).unwrap();

        let servers = read_underpass_servers(&path);
        let _ = fs::remove_file(&path);

        assert_eq!(servers.len(), 8);
        assert_eq!(servers[0].name, "Primary");
        assert_eq!(servers[0].host, "relay.example.com");
        assert_eq!(servers[1].name, "s2.example.com");
        assert_eq!(servers[1].host, "s2.example.com");
        assert_eq!(servers[7].host, "s8.example.com");
    }

    #[test]
    fn supports_wrapped_servers_object() {
        let data = br#"{"servers":[{"name":"Home VPS","host":"vps.local"}]}"#;
        let servers = parse_underpass_servers(data);
        assert_eq!(
            servers,
            vec![UnderpassServer {
                name: "Home VPS".to_string(),
                host: "vps.local".to_string(),
            }]
        );
    }

    #[test]
    fn rejects_oversized_file() {
        let path = unique_temp_path("oversized");
        let big = vec![b' '; (MAX_FILE_BYTES as usize) + 1];
        fs::write(&path, big).unwrap();

        let servers = read_underpass_servers(&path);
        let _ = fs::remove_file(&path);
        assert!(servers.is_empty());
    }
}
