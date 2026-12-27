//! Blind, least-privilege TCP relay for encrypted Spool streaming.
//!
//! Speaks the `SPR1` line-based handshake protocol to authenticate hosts,
//! phones, and per-stream data legs using HMAC-SHA256 with a one-way derived
//! phone key, then pipes raw opaque bytes (typically TLS 1.3) bidirectionally
//! with zero ability to decrypt or inspect media.

pub mod server;
pub mod wire;

pub use server::{Limits, Relay, SOCKET_BUFFER};
pub use wire::{Key, DEFAULT_PORT, GREETING, MAX_LINE};
