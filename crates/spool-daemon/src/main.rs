use std::net::IpAddr;

use anyhow::{bail, Context, Result};
use spool_core::{SpoolPaths, DEFAULT_HTTPS_PORT};
use spool_daemon::{
    default_bind_ips, install_systemd_service, start_daemon, uninstall_systemd_service,
    DaemonConfig, LogBuffer, LogBufferLayer,
};
use spool_net::validate_listen_ip;
use tracing::info;
use tracing_subscriber::layer::SubscriberExt;
use tracing_subscriber::util::SubscriberInitExt;
use tracing_subscriber::EnvFilter;

#[derive(Debug)]
enum CliAction {
    Run(DaemonConfig),
    InstallService,
    UninstallService,
    Help,
}

fn print_help() {
    println!(
        "\
spoold — Spool local media streaming daemon

USAGE:
    spoold [OPTIONS]

OPTIONS:
    --https-port <PORT>   HTTPS listen port (env: SPOOL_HTTPS_PORT, default: {DEFAULT_HTTPS_PORT})
    --bind <IP>           Private LAN / loopback IP to bind (repeatable; env: SPOOL_BIND_IP)
    --no-mdns             Disable mDNS/DNS-SD advertisement
    --install-service     Install and enable ~/.config/systemd/user/spool-daemon.service
    --uninstall-service   Disable and remove ~/.config/systemd/user/spool-daemon.service
    -h, --help            Print this help message"
    );
}

fn parse_args() -> Result<CliAction> {
    let mut https_port = match std::env::var("SPOOL_HTTPS_PORT") {
        Ok(raw) if !raw.trim().is_empty() => raw
            .trim()
            .parse::<u16>()
            .with_context(|| format!("invalid SPOOL_HTTPS_PORT value: {raw}"))?,
        _ => DEFAULT_HTTPS_PORT,
    };

    let mut bind_ips: Vec<IpAddr> = Vec::new();
    if let Ok(raw) = std::env::var("SPOOL_BIND_IP") {
        let trimmed = raw.trim();
        if !trimmed.is_empty() {
            let ip: IpAddr = trimmed
                .parse()
                .with_context(|| format!("invalid SPOOL_BIND_IP value: {trimmed}"))?;
            validate_listen_ip(ip)
                .with_context(|| format!("refusing non-LAN bind address: {ip}"))?;
            bind_ips.push(ip);
        }
    }

    let mut enable_mdns = true;
    let mut args = std::env::args().skip(1);
    while let Some(arg) = args.next() {
        match arg.as_str() {
            "-h" | "--help" => return Ok(CliAction::Help),
            "--install-service" => return Ok(CliAction::InstallService),
            "--uninstall-service" => return Ok(CliAction::UninstallService),
            "--no-mdns" => enable_mdns = false,
            "--https-port" => {
                let raw = args
                    .next()
                    .context("missing port value after --https-port")?;
                https_port = raw
                    .parse::<u16>()
                    .with_context(|| format!("invalid --https-port value: {raw}"))?;
            }
            "--bind" => {
                let raw = args.next().context("missing IP value after --bind")?;
                let ip: IpAddr = raw
                    .parse()
                    .with_context(|| format!("invalid --bind IP value: {raw}"))?;
                validate_listen_ip(ip)
                    .with_context(|| format!("refusing non-LAN bind address: {ip}"))?;
                if !bind_ips.contains(&ip) {
                    bind_ips.push(ip);
                }
            }
            other => bail!("unknown argument: {other} (try --help)"),
        }
    }

    if bind_ips.is_empty() {
        bind_ips = default_bind_ips();
    }

    Ok(CliAction::Run(DaemonConfig {
        paths: SpoolPaths::from_env(),
        https_port,
        bind_ips,
        enable_mdns,
    }))
}

async fn wait_for_shutdown_signal() {
    let ctrl_c = async {
        let _ = tokio::signal::ctrl_c().await;
    };

    #[cfg(unix)]
    let terminate = async {
        match tokio::signal::unix::signal(tokio::signal::unix::SignalKind::terminate()) {
            Ok(mut sig) => {
                sig.recv().await;
            }
            Err(_) => {
                std::future::pending::<()>().await;
            }
        }
    };

    #[cfg(not(unix))]
    let terminate = std::future::pending::<()>();

    tokio::select! {
        _ = ctrl_c => info!("received SIGINT, shutting down"),
        _ = terminate => info!("received SIGTERM, shutting down"),
    }
}

#[tokio::main]
async fn main() -> Result<()> {
    let logs = LogBuffer::new();
    let filter = EnvFilter::try_from_default_env().unwrap_or_else(|_| EnvFilter::new("info"));

    tracing_subscriber::registry()
        .with(filter)
        .with(tracing_subscriber::fmt::layer().with_target(true))
        .with(LogBufferLayer::new(logs.clone()))
        .init();

    match parse_args()? {
        CliAction::Help => {
            print_help();
            return Ok(());
        }
        CliAction::InstallService => {
            let path = install_systemd_service(None)?;
            println!("Installed and enabled {}", path.display());
            return Ok(());
        }
        CliAction::UninstallService => {
            uninstall_systemd_service()?;
            println!("Disabled and removed spool-daemon.service");
            return Ok(());
        }
        CliAction::Run(config) => {
            #[cfg(target_os = "linux")]
            if let Err(err) = spool_daemon::ensure_autostart_service_healthy() {
                tracing::warn!(error = %err, "could not auto-install spool-daemon systemd service");
            }
            let handle = start_daemon(config, logs).await?;
            wait_for_shutdown_signal().await;
            handle.shutdown().await;
        }
    }

    Ok(())
}
