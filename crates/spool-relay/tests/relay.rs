use spool_relay::{wire, Limits, Relay, GREETING};
use std::net::SocketAddr;
use std::time::Duration;
use tokio::io::{AsyncReadExt, AsyncWriteExt};
use tokio::net::TcpStream;

fn test_key() -> wire::Key {
    [0x5au8; 32]
}

async fn start_relay(key: wire::Key, limits: Limits) -> SocketAddr {
    let addr: SocketAddr = "127.0.0.1:0".parse().unwrap();
    let relay = Relay::bind_with_limits(addr, key, limits).await.unwrap();
    let local = relay.local_addr().unwrap();
    tokio::spawn(async move {
        let _ = relay.serve().await;
    });
    local
}

async fn read_greeting(stream: &mut TcpStream) -> String {
    let line = wire::read_line(stream).await.unwrap();
    let parts: Vec<&str> = line.split_ascii_whitespace().collect();
    assert_eq!(parts.len(), 2, "unexpected greeting: {line}");
    assert_eq!(parts[0], GREETING);
    parts[1].to_string()
}

async fn connect_host(addr: SocketAddr, key: &wire::Key) -> TcpStream {
    let mut s = TcpStream::connect(addr).await.unwrap();
    let nonce = read_greeting(&mut s).await;
    let proof = wire::hex(&wire::mac(key, &["host", &nonce]));
    s.write_all(format!("host {proof}\n").as_bytes())
        .await
        .unwrap();
    let reply = wire::read_line(&mut s).await.unwrap();
    assert_eq!(reply, "ok");
    s
}

async fn connect_data(addr: SocketAddr, key: &wire::Key, id: &str) -> TcpStream {
    let mut s = TcpStream::connect(addr).await.unwrap();
    let nonce = read_greeting(&mut s).await;
    let proof = wire::hex(&wire::mac(key, &["data", id, &nonce]));
    s.write_all(format!("data {id} {proof}\n").as_bytes())
        .await
        .unwrap();
    let reply = wire::read_line(&mut s).await.unwrap();
    assert_eq!(reply, "ok");
    s
}

async fn connect_phone_raw(addr: SocketAddr, phone_key: &wire::Key) -> (TcpStream, String) {
    let mut s = TcpStream::connect(addr).await.unwrap();
    let nonce = read_greeting(&mut s).await;
    let proof = wire::hex(&wire::mac(phone_key, &["phone", &nonce]));
    s.write_all(format!("phone {proof}\n").as_bytes())
        .await
        .unwrap();
    let reply = wire::read_line(&mut s).await.unwrap();
    (s, reply)
}

#[tokio::test]
async fn happy_path_blind_binary_pipe() {
    let key = test_key();
    let pk = wire::phone_key(&key);
    let addr = start_relay(key, Limits::default()).await;
    let mut host = connect_host(addr, &key).await;

    let phone_task = tokio::spawn(async move {
        let (mut phone, reply) = connect_phone_raw(addr, &pk).await;
        assert_eq!(reply, "ok");
        // Send arbitrary binary payload containing NUL, CR, LF, non-UTF-8 bytes, and >128 KB.
        let mut outbound = vec![0x16, 0x03, 0x01, 0x00, 0x0d, 0x0a, 0xff, 0xfe];
        outbound.extend((0..160_000usize).map(|i| (i % 251) as u8));
        phone.write_all(&outbound).await.unwrap();
        phone.shutdown().await.unwrap();

        let mut inbound = Vec::new();
        phone.read_to_end(&mut inbound).await.unwrap();
        (outbound, inbound)
    });

    let open_line = wire::read_line(&mut host).await.unwrap();
    let open_parts: Vec<&str> = open_line.split_ascii_whitespace().collect();
    assert_eq!(open_parts[0], "open");
    assert_eq!(open_parts[1].len(), 32);
    let id = open_parts[1].to_string();

    let mut data = connect_data(addr, &key, &id).await;
    let mut from_phone = Vec::new();
    data.read_to_end(&mut from_phone).await.unwrap();

    let reply_payload: Vec<u8> = (0..96_000usize).map(|i| ((i * 7) % 256) as u8).collect();
    data.write_all(&reply_payload).await.unwrap();
    data.shutdown().await.unwrap();

    let (sent_by_phone, recv_by_phone) = phone_task.await.unwrap();
    assert_eq!(from_phone, sent_by_phone);
    assert_eq!(recv_by_phone, reply_payload);
}

#[tokio::test]
async fn pc_offline_sends_away() {
    let key = test_key();
    let pk = wire::phone_key(&key);
    let addr = start_relay(key, Limits::default()).await;

    let (mut phone, reply) = connect_phone_raw(addr, &pk).await;
    assert_eq!(reply, "away");
    let mut tail = Vec::new();
    phone.read_to_end(&mut tail).await.unwrap();
    assert!(tail.is_empty());
}

#[tokio::test]
async fn wrong_key_rejected_silently() {
    let key = test_key();
    let wrong = [0x99u8; 32];
    let addr = start_relay(key, Limits::default()).await;

    for role in ["host", "phone", "data"] {
        let mut s = TcpStream::connect(addr).await.unwrap();
        let nonce = read_greeting(&mut s).await;
        let msg = match role {
            "host" => {
                let proof = wire::hex(&wire::mac(&wrong, &["host", &nonce]));
                format!("host {proof}\n")
            }
            "phone" => {
                let proof = wire::hex(&wire::mac(&wire::phone_key(&wrong), &["phone", &nonce]));
                format!("phone {proof}\n")
            }
            _ => {
                let id = wire::random_token();
                let proof = wire::hex(&wire::mac(&wrong, &["data", &id, &nonce]));
                format!("data {id} {proof}\n")
            }
        };
        s.write_all(msg.as_bytes()).await.unwrap();
        let mut buf = Vec::new();
        s.read_to_end(&mut buf).await.unwrap();
        assert!(buf.is_empty(), "wrong key for {role} should close silently");
    }
}

#[tokio::test]
async fn phone_key_cannot_impersonate_host_or_data() {
    let key = test_key();
    let pk = wire::phone_key(&key);
    let addr = start_relay(key, Limits::default()).await;

    // Attempt host registration using phone_key.
    {
        let mut s = TcpStream::connect(addr).await.unwrap();
        let nonce = read_greeting(&mut s).await;
        let proof = wire::hex(&wire::mac(&pk, &["host", &nonce]));
        s.write_all(format!("host {proof}\n").as_bytes())
            .await
            .unwrap();
        let mut buf = Vec::new();
        s.read_to_end(&mut buf).await.unwrap();
        assert!(buf.is_empty(), "phone_key must never register as host");
    }

    // Attempt data leg claim using phone_key while a real host is online and waiting.
    let mut host = connect_host(addr, &key).await;
    let limits_check = tokio::spawn(async move {
        let (_phone, reply) = connect_phone_raw(addr, &pk).await;
        reply
    });
    let open_line = wire::read_line(&mut host).await.unwrap();
    let id = open_line
        .split_ascii_whitespace()
        .nth(1)
        .unwrap()
        .to_string();

    let mut imposter = TcpStream::connect(addr).await.unwrap();
    let nonce = read_greeting(&mut imposter).await;
    let proof = wire::hex(&wire::mac(&pk, &["data", &id, &nonce]));
    imposter
        .write_all(format!("data {id} {proof}\n").as_bytes())
        .await
        .unwrap();
    let mut buf = Vec::new();
    imposter.read_to_end(&mut buf).await.unwrap();
    assert!(buf.is_empty(), "phone_key must never claim a data leg");

    // Legitimate host can still complete the pending pipe after the impersonation attempt.
    let mut real_data = connect_data(addr, &key, &id).await;
    real_data.shutdown().await.unwrap();
    assert_eq!(limits_check.await.unwrap(), "ok");
}

#[tokio::test]
async fn concurrent_pipes_work_simultaneously() {
    let key = test_key();
    let pk = wire::phone_key(&key);
    let addr = start_relay(key, Limits::default()).await;
    let mut host = connect_host(addr, &key).await;

    let count = 4usize;
    let mut phone_handles = Vec::new();
    for i in 0..count {
        phone_handles.push(tokio::spawn(async move {
            let (mut phone, reply) = connect_phone_raw(addr, &pk).await;
            assert_eq!(reply, "ok");
            let tag = format!("pipe-{i}-payload");
            phone.write_all(tag.as_bytes()).await.unwrap();
            phone.shutdown().await.unwrap();
            let mut echoed = Vec::new();
            phone.read_to_end(&mut echoed).await.unwrap();
            assert_eq!(echoed, format!("reply-{tag}").as_bytes());
        }));
    }

    let mut data_handles = Vec::new();
    for _ in 0..count {
        let open_line = wire::read_line(&mut host).await.unwrap();
        let id = open_line
            .split_ascii_whitespace()
            .nth(1)
            .unwrap()
            .to_string();
        data_handles.push(tokio::spawn(async move {
            let mut data = connect_data(addr, &key, &id).await;
            let mut req = Vec::new();
            data.read_to_end(&mut req).await.unwrap();
            let mut resp = b"reply-".to_vec();
            resp.extend_from_slice(&req);
            data.write_all(&resp).await.unwrap();
            data.shutdown().await.unwrap();
        }));
    }

    for h in data_handles {
        h.await.unwrap();
    }
    for h in phone_handles {
        h.await.unwrap();
    }
}

#[tokio::test]
async fn data_timeout_sends_away() {
    let key = test_key();
    let pk = wire::phone_key(&key);
    let limits = Limits {
        data: Duration::from_millis(200),
        ..Limits::default()
    };
    let addr = start_relay(key, limits).await;
    let mut host = connect_host(addr, &key).await;

    let phone_task = tokio::spawn(async move {
        let (_phone, reply) = connect_phone_raw(addr, &pk).await;
        reply
    });

    let open_line = wire::read_line(&mut host).await.unwrap();
    assert!(open_line.starts_with("open "));
    // Intentionally ignore open request so phone hits limits.data.
    assert_eq!(phone_task.await.unwrap(), "away");
}
