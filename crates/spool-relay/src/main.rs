//! Standalone CLI entrypoint for the `spool-relay` (`SPR1`) TCP relay server.

use anyhow::{bail, Context, Result};
use spool_relay::{wire, Relay, DEFAULT_PORT, GREETING};
use std::path::PathBuf;

struct Config {
    port: u16,
    key_file: PathBuf,
}

fn parse_args() -> Result<Config> {
    let mut args = std::env::args().skip(1);
    let mut port = DEFAULT_PORT;
    let mut key_file: Option<PathBuf> = None;

    while let Some(arg) = args.next() {
        match arg.as_str() {
            "--port" => {
                let val = args
                    .next()
                    .context("--port requires a numeric port value")?;
                port = val.parse::<u16>().context("invalid --port value")?;
            }
            "--listen" => {
                let val = args.next().context("--listen requires a host:port value")?;
                let port_str = val.rsplit(':').next().unwrap_or(&val);
                port = port_str
                    .parse::<u16>()
                    .context("invalid port in --listen value")?;
            }
            "--key-file" => {
                let val = args.next().context("--key-file requires a file path")?;
                key_file = Some(PathBuf::from(val));
            }
            "-h" | "--help" => {
                eprintln!(
                    "spool-relay — blind SPR1 TCP relay for encrypted Spool streaming\n\
                     Usage: spool-relay --key-file <PATH> [--port <N>]\n\
                     Defaults: --port {DEFAULT_PORT}"
                );
                std::process::exit(0);
            }
            other => bail!("unknown argument: {other}"),
        }
    }

    let key_file = key_file.context("--key-file <PATH> is required")?;
    Ok(Config { port, key_file })
}

async fn wait_for_shutdown() {
    #[cfg(unix)]
    {
        use tokio::signal::unix::{signal, SignalKind};
        let mut term = match signal(SignalKind::terminate()) {
            Ok(s) => s,
            Err(_) => {
                let _ = tokio::signal::ctrl_c().await;
                return;
            }
        };
        tokio::select! {
            _ = tokio::signal::ctrl_c() => {}
            _ = term.recv() => {}
        }
    }
    #[cfg(not(unix))]
    {
        let _ = tokio::signal::ctrl_c().await;
    }
}

#[tokio::main]
async fn main() -> Result<()> {
    let config = parse_args()?;
    let raw_key = std::fs::read_to_string(&config.key_file)
        .with_context(|| format!("failed to read key file: {}", config.key_file.display()))?;
    let key = wire::parse_key(raw_key.trim())
        .context("key file must contain exactly 64 ASCII hex characters")?;

    let relay = Relay::bind_port_with_limits(config.port, key, spool_relay::Limits::default())
        .with_context(|| format!("failed to bind relay on port {}", config.port))?;
    let addr = relay.local_addr().context("failed to read local address")?;
    eprintln!("spool-relay ({GREETING}) listening on {addr}");

    tokio::select! {
        res = relay.serve() => res.context("relay server failed")?,
        _ = wait_for_shutdown() => {
            eprintln!("spool-relay shutting down");
        }
    }

    Ok(())
}
