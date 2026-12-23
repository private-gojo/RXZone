use std::borrow::Cow;
use std::collections::HashMap;
use std::io;
use std::io::Write;
use std::fs::OpenOptions;
use std::path::Path;
use std::sync::atomic::{AtomicBool, AtomicUsize, Ordering};
use std::sync::{Arc, OnceLock};
use std::pin::Pin;
use std::task::{Context, Poll};
use std::time::{Duration, Instant};

use russh::client::{self, Handle, Msg};
use russh::keys::PublicKeyOrCertificate;
use russh::{cipher, compression, Channel, Preferred};
use tokio::io::{AsyncRead, AsyncReadExt, AsyncWrite, AsyncWriteExt, ReadBuf};
use tokio::sync::Mutex;
use tokio::time::timeout;

use crate::config::SshBridgeConfig;
use crate::logging::{emit, LogLevel};

fn friendly_transport_error(error: io::Error) -> io::Error {
    let detail = error.to_string();
    let friendly = if detail.starts_with("Payload rejected:") {
        detail.clone()
    } else if detail.contains("DNS lookup failed") || error.kind() == io::ErrorKind::AddrNotAvailable {
        "DNS lookup failed".to_string()
    } else if detail.contains("TLS handshake failed") {
        "TLS handshake failed".to_string()
    } else if error.kind() == io::ErrorKind::TimedOut {
        "Cannot connect to server (timeout)".to_string()
    } else if error.kind() == io::ErrorKind::ConnectionRefused {
        "Cannot connect to server (refused)".to_string()
    } else {
        "SSH transport connection failed".to_string()
    };
    emit(LogLevel::Debug, format!("Transport failure detail: {detail}"));
    io::Error::new(error.kind(), friendly)
}
use crate::transport::{begin_transport_diagnostics, diagnostic_eager_probe, diagnostic_pipe_probe, open_transport, transport_diagnostics, BoxedStream, DeferredFirstWrite, SocketProtector, LAST_HTTP_STATUS};

const SSH_HANDSHAKE_TIMEOUT: Duration = Duration::from_secs(20);
const SSH_AUTH_TIMEOUT: Duration = Duration::from_secs(20);
const SSH_CHANNEL_OPEN_TIMEOUT: Duration = Duration::from_secs(15);

const LADDER_BUDGET: Duration = Duration::from_secs(30);
const DEFERRED_FIRST_WRITE_HOLD: Duration = Duration::from_millis(1500);

// Compatibility identities are used by the non-direct SSH ladder.
const OPENSSH_COMPAT_CLIENT_ID: &str = "SSH-2.0-OpenSSH_9.9";
const DROPBEAR_COMPAT_CLIENT_ID: &str = "SSH-2.0-dropbear_2022.83";

#[derive(Clone, Copy)]
struct ConnectAttempt {
    name: &'static str,
    client_id: Option<&'static str>,
    hold_first_write: bool,
}

const CONNECT_ATTEMPTS: [ConnectAttempt; 4] = [
    ConnectAttempt { name: "B1", client_id: Some(OPENSSH_COMPAT_CLIENT_ID), hold_first_write: false },
    ConnectAttempt { name: "B2", client_id: Some(OPENSSH_COMPAT_CLIENT_ID), hold_first_write: true },
    ConnectAttempt { name: "B3", client_id: Some(DROPBEAR_COMPAT_CLIENT_ID), hold_first_write: false },
    ConnectAttempt { name: "B4", client_id: None, hold_first_write: false },
];

static WINNING_ATTEMPTS: OnceLock<std::sync::Mutex<HashMap<String, usize>>> = OnceLock::new();

static LAST_CONNECT_INFO: OnceLock<std::sync::Mutex<Option<String>>> = OnceLock::new();

pub fn clear_last_connect_info() {
    if let Ok(mut info) = LAST_CONNECT_INFO.get_or_init(|| std::sync::Mutex::new(None)).lock() {
        *info = None;
    }
}

pub fn last_connect_info() -> String {
    LAST_CONNECT_INFO.get_or_init(|| std::sync::Mutex::new(None))
        .lock().ok().and_then(|info| info.clone()).unwrap_or_default()
}

fn set_last_connect_info(info: String) {
    if let Ok(mut last) = LAST_CONNECT_INFO.get_or_init(|| std::sync::Mutex::new(None)).lock() {
        *last = Some(info);
    }
}

fn remembered_attempt(key: &str) -> usize {
    WINNING_ATTEMPTS.get_or_init(|| std::sync::Mutex::new(HashMap::new()))
        .lock().ok().and_then(|entries| entries.get(key).copied())
        .unwrap_or(0) % CONNECT_ATTEMPTS.len()
}

fn remember_attempt(key: String, index: usize) {
    if let Ok(mut entries) = WINNING_ATTEMPTS.get_or_init(|| std::sync::Mutex::new(HashMap::new())).lock() {
        entries.insert(key, index % CONNECT_ATTEMPTS.len());
    }
}

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub enum ChannelFailureClass {
    ConnectFailed,
    AdministrativelyProhibited,
    ResourceShortage,
    UnknownChannelType,
    Timeout,
    SessionDead,
    Other,
}

impl ChannelFailureClass {
    pub fn label(self) -> &'static str {
        match self {
            Self::ConnectFailed => "cf",
            Self::AdministrativelyProhibited => "ap",
            Self::ResourceShortage => "rs",
            Self::UnknownChannelType => "uc",
            Self::Timeout => "to",
            Self::SessionDead => "dead",
            Self::Other => "other",
        }
    }

    pub fn socks_reply(self) -> u8 {
        match self {
            Self::ConnectFailed => 0x05,
            Self::AdministrativelyProhibited => 0x02,
            Self::Timeout => 0x06,
            Self::ResourceShortage | Self::UnknownChannelType | Self::SessionDead | Self::Other => 0x01,
        }
    }
}

#[derive(Debug)]
struct ChannelOpenError {
    class: ChannelFailureClass,
    message: String,
}

impl std::fmt::Display for ChannelOpenError {
    fn fmt(&self, f: &mut std::fmt::Formatter<'_>) -> std::fmt::Result {
        write!(f, "{}", self.message)
    }
}

impl std::error::Error for ChannelOpenError {}

fn channel_open_io_error(class: ChannelFailureClass, message: String) -> io::Error {
    let kind = match class {
        ChannelFailureClass::Timeout => io::ErrorKind::TimedOut,
        ChannelFailureClass::SessionDead => io::ErrorKind::BrokenPipe,
        _ => io::ErrorKind::Other,
    };
    io::Error::new(kind, ChannelOpenError { class, message })
}

pub fn classify_channel_io_error(error: &io::Error) -> ChannelFailureClass {
    error.get_ref()
        .and_then(|source| source.downcast_ref::<ChannelOpenError>())
        .map(|source| source.class)
        .unwrap_or_else(|| {
            if error.kind() == io::ErrorKind::TimedOut {
                ChannelFailureClass::Timeout
            } else {
                ChannelFailureClass::Other
            }
        })
}

fn classify_russh_channel_error(error: &russh::Error, handle_closed: bool) -> ChannelFailureClass {
    if handle_closed || matches!(
        error,
        russh::Error::Disconnect
            | russh::Error::HUP
            | russh::Error::SendError
            | russh::Error::RecvError
    ) {
        return ChannelFailureClass::SessionDead;
    }
    match error {
        russh::Error::ChannelOpenFailure(russh::ChannelOpenFailure::ConnectFailed) => ChannelFailureClass::ConnectFailed,
        russh::Error::ChannelOpenFailure(russh::ChannelOpenFailure::AdministrativelyProhibited) => ChannelFailureClass::AdministrativelyProhibited,
        russh::Error::ChannelOpenFailure(russh::ChannelOpenFailure::ResourceShortage) => ChannelFailureClass::ResourceShortage,
        russh::Error::ChannelOpenFailure(russh::ChannelOpenFailure::UnknownChannelType) => ChannelFailureClass::UnknownChannelType,
        russh::Error::ChannelOpenFailure(_) => ChannelFailureClass::Other,
        russh::Error::IO(error) if matches!(
            error.kind(),
            io::ErrorKind::UnexpectedEof
                | io::ErrorKind::BrokenPipe
                | io::ErrorKind::ConnectionReset
                | io::ErrorKind::ConnectionAborted
                | io::ErrorKind::NotConnected
            ) => ChannelFailureClass::SessionDead,
        _ => ChannelFailureClass::Other,
    }
}

fn should_evict_channel_session(class: ChannelFailureClass) -> bool {
    matches!(class, ChannelFailureClass::SessionDead | ChannelFailureClass::Timeout)
}

enum AttemptFailure {
    Transport(io::Error),
    Handshake(russh::Error),
    Timeout,
    Authentication(io::Error),
}

fn uses_compatibility_ladder(transport_mode: &str) -> bool {
    !transport_mode.trim().eq_ignore_ascii_case("direct")
}

fn should_retry_attempt(failure: &AttemptFailure, server_banner_seen: bool) -> bool {
    if server_banner_seen {
        return false;
    }
    match failure {
        AttemptFailure::Handshake(error) => match error {
            russh::Error::Disconnect | russh::Error::HUP => true,
            russh::Error::IO(error) => matches!(
                error.kind(),
                io::ErrorKind::UnexpectedEof
                    | io::ErrorKind::ConnectionReset
                    | io::ErrorKind::BrokenPipe
                    | io::ErrorKind::ConnectionAborted
                    | io::ErrorKind::NotConnected
            ),
            _ => false,
        },
        AttemptFailure::Transport(_) | AttemptFailure::Timeout | AttemptFailure::Authentication(_) => false,
    }
}

fn attempt_failure_name(failure: &AttemptFailure) -> &'static str {
    match failure {
        AttemptFailure::Transport(_) => "transport",
        AttemptFailure::Handshake(russh::Error::Disconnect) => "Disconnect",
        AttemptFailure::Handshake(russh::Error::HUP) => "HUP",
        AttemptFailure::Handshake(russh::Error::IO(error)) if error.kind() == io::ErrorKind::UnexpectedEof => "UnexpectedEof",
        AttemptFailure::Handshake(russh::Error::IO(error)) if error.kind() == io::ErrorKind::ConnectionReset => "ConnectionReset",
        AttemptFailure::Handshake(russh::Error::IO(error)) if error.kind() == io::ErrorKind::BrokenPipe => "BrokenPipe",
        AttemptFailure::Handshake(russh::Error::IO(error)) if error.kind() == io::ErrorKind::ConnectionAborted => "ConnectionAborted",
        AttemptFailure::Handshake(russh::Error::IO(error)) if error.kind() == io::ErrorKind::NotConnected => "NotConnected",
        AttemptFailure::Handshake(russh::Error::NoCommonAlgo { .. }) => "NoCommonAlgo",
        AttemptFailure::Handshake(russh::Error::ConnectionTimeout) => "timeout",
        AttemptFailure::Handshake(russh::Error::IO(error)) if error.kind() == io::ErrorKind::TimedOut => "timeout",
        AttemptFailure::Handshake(_) => "handshake-error",
        AttemptFailure::Timeout => "timeout",
        AttemptFailure::Authentication(_) => "authentication",
    }
}

fn build_client_config(cfg: &SshBridgeConfig, client_id: Option<&'static str>) -> Arc<client::Config> {
    let mut preferred = Preferred::default();
    preferred.cipher = Cow::Borrowed(&[
        cipher::AES_128_GCM,
        cipher::AES_256_GCM,
        cipher::CHACHA20_POLY1305,
        cipher::AES_128_CTR,
        cipher::AES_256_CTR,
    ]);
    preferred.compression = Cow::Borrowed(&[compression::NONE]);

    let window_size = if cfg.enhanced { 4 * 1024 * 1024 } else { 2 * 1024 * 1024 };
    let keepalive_secs = if cfg.enhanced { 8 } else { 15 };
    let mut config = client::Config {
        window_size,
        maximum_packet_size: 32 * 1024,
        keepalive_interval: Some(Duration::from_secs(keepalive_secs)),
        keepalive_max: 2,
        nodelay: true,
        preferred,
        ..Default::default()
    };
    if let Some(client_id) = client_id {
        config.client_id = russh::SshId::Standard(Cow::Borrowed(client_id));
    }
    Arc::new(config)
}



const WIRE_CAPTURE_LIMIT: usize = 600;

#[derive(Clone, Default)]
struct WireCapture {
    rx: Vec<u8>,
    tx: Vec<u8>,
    first_rx_ms: Option<u128>,
    first_tx_ms: Option<u128>,
    close: String,
}

struct TeeStream {
    inner: crate::transport::BoxedStream,
    capture: Arc<std::sync::Mutex<WireCapture>>,
    active: Arc<AtomicBool>,
    started: Instant,
}

impl TeeStream {
    fn new(inner: crate::transport::BoxedStream, capture: Arc<std::sync::Mutex<WireCapture>>, active: Arc<AtomicBool>, started: Instant) -> Self {
        Self { inner, capture, active, started }
    }
    fn record(&self, rx: bool, bytes: &[u8]) {
        if !self.active.load(Ordering::Relaxed) { return; }
        if let Ok(mut c) = self.capture.lock() {
            let target = if rx { &mut c.rx } else { &mut c.tx };
            if target.len() < WIRE_CAPTURE_LIMIT {
                let n = (WIRE_CAPTURE_LIMIT - target.len()).min(bytes.len());
                target.extend_from_slice(&bytes[..n]);
                let stamp = if rx { &mut c.first_rx_ms } else { &mut c.first_tx_ms };
                if stamp.is_none() && n > 0 { *stamp = Some(self.started.elapsed().as_millis()); }
            }
        }
    }
    fn close(&self, reason: String) {
        if !self.active.load(Ordering::Relaxed) { return; }
        if let Ok(mut c) = self.capture.lock() { c.close = reason; }
    }
}

impl AsyncRead for TeeStream {
    fn poll_read(mut self: Pin<&mut Self>, cx: &mut Context<'_>, buf: &mut ReadBuf<'_>) -> Poll<io::Result<()>> {
        if buf.remaining() == 0 { return Poll::Ready(Ok(())); }
        let before = buf.filled().len();
        match Pin::new(&mut *self.inner).poll_read(cx, buf) {
            Poll::Ready(Ok(())) => {
                let after = buf.filled().len();
                if after > before {
                    self.record(true, &buf.filled()[before..after]);
                } else { self.close("eof".to_string()); }
                Poll::Ready(Ok(()))
            }
            Poll::Ready(Err(e)) => {
                self.close(format!("io-error({:?})", e.kind()));
                Poll::Ready(Err(e))
            }
            Poll::Pending => Poll::Pending,
        }
    }
}

impl AsyncWrite for TeeStream {
    fn poll_write(mut self: Pin<&mut Self>, cx: &mut Context<'_>, data: &[u8]) -> Poll<io::Result<usize>> {
        match Pin::new(&mut *self.inner).poll_write(cx, data) {
            Poll::Ready(Ok(n)) => {
                if n > 0 { self.record(false, &data[..n]); }
                Poll::Ready(Ok(n))
            }
            Poll::Ready(Err(e)) => {
                self.close(format!("io-error({:?})", e.kind()));
                Poll::Ready(Err(e))
            }
            Poll::Pending => Poll::Pending,
        }
    }
    fn poll_flush(mut self: Pin<&mut Self>, cx: &mut Context<'_>) -> Poll<io::Result<()>> {
        Pin::new(&mut *self.inner).poll_flush(cx)
    }
    fn poll_shutdown(mut self: Pin<&mut Self>, cx: &mut Context<'_>) -> Poll<io::Result<()>> {
        Pin::new(&mut *self.inner).poll_shutdown(cx)
    }
}

pub struct ClientHandler {
    host: String,
    port: u16,
    known_hosts_path: String,
}

impl ClientHandler {
    fn new(cfg: &SshBridgeConfig) -> Self {
        Self {
            host: cfg.host.clone(),
            port: cfg.port,
            known_hosts_path: cfg.known_hosts_path.clone(),
        }
    }
}

fn verify_or_store_host_key(
    host: &str,
    port: u16,
    fingerprint: &str,
    known_hosts_path: &str,
) -> io::Result<bool> {
    static HOST_KEY_LOCK: OnceLock<std::sync::Mutex<()>> = OnceLock::new();
    let _guard = HOST_KEY_LOCK
        .get_or_init(|| std::sync::Mutex::new(()))
        .lock()
        .map_err(|_| io::Error::other("SSH known-hosts lock poisoned"))?;

    if known_hosts_path.is_empty() {
        return Err(io::Error::new(io::ErrorKind::InvalidInput, "SSH known-hosts path is missing"));
    }

    let identity = format!("{host}:{port}");
    let existing = match std::fs::read_to_string(known_hosts_path) {
        Ok(value) => value,
        Err(error) if error.kind() == io::ErrorKind::NotFound => String::new(),
        Err(error) => return Err(error),
    };

    for line in existing.lines() {
        let mut fields = line.split_whitespace();
        if fields.next() == Some(identity.as_str()) {
            return Ok(fields.next() == Some(fingerprint));
        }
    }

    if let Some(parent) = Path::new(known_hosts_path).parent() {
        std::fs::create_dir_all(parent)?;
    }
    let mut file = OpenOptions::new()
        .create(true)
        .append(true)
        .open(known_hosts_path)?;
    writeln!(file, "{identity} {fingerprint}")?;
    Ok(true)
}

impl client::Handler for ClientHandler {
    type Error = russh::Error;

    async fn check_server_key(
        &mut self,
        server_public_key: &PublicKeyOrCertificate,
    ) -> Result<bool, Self::Error> {
        let fingerprint = server_public_key
            .public_key()
            .fingerprint(russh::keys::HashAlg::Sha256);
        emit(LogLevel::Info, format!("SSH host key fingerprint: {fingerprint}"));
        match verify_or_store_host_key(
            &self.host,
            self.port,
            &fingerprint.to_string(),
            &self.known_hosts_path,
        ) {
            Ok(true) => Ok(true),
            Ok(false) => {
                emit(LogLevel::Error, "SSH host key changed; refusing connection");
                Ok(false)
            }
            Err(error) => {
                emit(LogLevel::Error, format!("SSH host key verification failed: {error}"));
                Ok(false)
            }
        }
    }
}

pub struct SshPool {
    cfg: Arc<SshBridgeConfig>,
    protector: SocketProtector,
    tcp_slots: Vec<Mutex<Option<Arc<Handle<ClientHandler>>>>>,
    udpgw_slot: Mutex<Option<Arc<Handle<ClientHandler>>>>,
    rr: AtomicUsize,
}

impl SshPool {
    pub fn new(cfg: Arc<SshBridgeConfig>, protector: SocketProtector) -> Self {
        let count = cfg.effective_pool_size();
        let mut tcp_slots = Vec::with_capacity(count);
        for _ in 0..count {
            tcp_slots.push(Mutex::new(None));
        }
        Self {
            cfg,
            protector,
            tcp_slots,
            udpgw_slot: Mutex::new(None),
            rr: AtomicUsize::new(0),
        }
    }

    pub fn is_enhanced(&self) -> bool {
        self.cfg.enhanced
    }

    pub fn udpgw_port(&self) -> u16 {
        self.cfg.udpgw_port
    }

    /// Connects the primary SSH slot eagerly so handshake/auth errors surface immediately on start.
    pub async fn warmup(&self) -> io::Result<()> {
        let _ = self.get_or_connect_slot(&self.tcp_slots[0]).await?;
        Ok(())
    }

    pub async fn open_tcp_channel(&self, dst_host: &str, dst_port: u16) -> io::Result<Channel<Msg>> {
        let idx = self.rr.fetch_add(1, Ordering::Relaxed) % self.tcp_slots.len();
        let requested_slot = &self.tcp_slots[idx];
        let mut reconnect_started: Option<Instant> = None;

        for attempt in 0..2 {
            let (handle, used_slot) = match self.get_or_connect_slot(requested_slot).await {
                Ok(handle) => (handle, requested_slot),
                Err(err) if idx != 0 => {
                    log::warn!(target: "RustRaySSH", "secondary SSH slot {idx} unavailable ({err}); using primary slot");
                    let primary = &self.tcp_slots[0];
                    (self.get_or_connect_slot(primary).await?, primary)
                }
                Err(err) => return Err(err),
            };
            if let Some(started) = reconnect_started.take() {
                emit(LogLevel::Info, format!("SSH session re-established ({} ms)", started.elapsed().as_millis()));
            }

            let error = match timeout(
                SSH_CHANNEL_OPEN_TIMEOUT,
                handle.channel_open_direct_tcpip(dst_host, dst_port as u32, "127.0.0.1", 0),
            ).await {
                Ok(Ok(channel)) => return Ok(channel),
                Ok(Err(error)) => {
                    let class = classify_russh_channel_error(&error, handle.is_closed());
                    channel_open_io_error(class, error.to_string())
                }
                Err(_) => channel_open_io_error(
                    ChannelFailureClass::Timeout,
                    "SSH TCP channel open timed out".to_string(),
                ),
            };

            
            let class = classify_channel_io_error(&error);
            if !should_evict_channel_session(class) {
                return Err(error);
            }
            emit(LogLevel::Warn, format!("SSH session lost ({})", class.label()));
            if attempt == 0 {
                emit(LogLevel::Info, "Reconnecting SSH session...");
                reconnect_started = Some(Instant::now());
            }

            let mut guard = used_slot.lock().await;
            if guard.as_ref().is_some_and(|current| Arc::ptr_eq(current, &handle)) {
                *guard = None;
            }
            drop(guard);

            if attempt == 1 {
                return Err(error);
            }
        }
        unreachable!()
    }

    pub async fn open_udpgw_channel(&self) -> io::Result<Channel<Msg>> {
        let port = self.cfg.udpgw_port;
        let use_dedicated = self.tcp_slots.len() >= 2;
        let requested_slot = if use_dedicated { &self.udpgw_slot } else { &self.tcp_slots[0] };
        let mut reconnect_started: Option<Instant> = None;

        for attempt in 0..2 {
            let (handle, used_slot) = match self.get_or_connect_slot(requested_slot).await {
                Ok(handle) => (handle, requested_slot),
                Err(err) if use_dedicated => {
                    log::warn!(target: "RustRaySSH", "dedicated UDPGW SSH slot unavailable ({err}); using primary slot");
                    let primary = &self.tcp_slots[0];
                    (self.get_or_connect_slot(primary).await?, primary)
                }
                Err(err) => return Err(err),
            };
            if let Some(started) = reconnect_started.take() {
                emit(LogLevel::Info, format!("SSH session re-established ({} ms)", started.elapsed().as_millis()));
            }

            let error = match timeout(
                SSH_CHANNEL_OPEN_TIMEOUT,
                handle.channel_open_direct_tcpip("127.0.0.1", port as u32, "127.0.0.1", 0),
            ).await {
                Ok(Ok(channel)) => {
                    log::info!(target: "RustRaySSH", "UDPGW channel opened to 127.0.0.1:{port}");
                    return Ok(channel);
                }
                Ok(Err(error)) => {
                    let class = classify_russh_channel_error(&error, handle.is_closed());
                    channel_open_io_error(class, error.to_string())
                }
                Err(_) => channel_open_io_error(
                    ChannelFailureClass::Timeout,
                    "SSH UDPGW channel open timed out".to_string(),
                ),
            };

            
            let class = classify_channel_io_error(&error);
            if !should_evict_channel_session(class) {
                return Err(error);
            }
            emit(LogLevel::Warn, format!("SSH session lost ({})", class.label()));
            if attempt == 0 {
                emit(LogLevel::Info, "Reconnecting SSH session...");
                reconnect_started = Some(Instant::now());
            }

            let mut guard = used_slot.lock().await;
            if guard.as_ref().is_some_and(|current| Arc::ptr_eq(current, &handle)) {
                *guard = None;
            }
            drop(guard);

            if attempt == 1 {
                return Err(error);
            }
        }
        unreachable!()
    }

    pub async fn reset_all(&self) {
        for slot in &self.tcp_slots {
            *slot.lock().await = None;
        }
        *self.udpgw_slot.lock().await = None;
    }

    async fn get_or_connect_slot(
        &self,
        slot: &Mutex<Option<Arc<Handle<ClientHandler>>>>,
    ) -> io::Result<Arc<Handle<ClientHandler>>> {
        let mut guard = slot.lock().await;
        if let Some(existing) = guard.as_ref() {
            if !existing.is_closed() {
                return Ok(Arc::clone(existing));
            }
        }
        let fresh = Arc::new(self.connect_session().await?);
        *guard = Some(Arc::clone(&fresh));
        Ok(fresh)
    }

    async fn connect_session(&self) -> io::Result<Handle<ClientHandler>> {
        let connect_started = Instant::now();
        let direct_mode = !uses_compatibility_ladder(&self.cfg.transport_mode);

        let mut session = if direct_mode {
            // Direct mode stays a single raw attempt with russh's default client identity.
            begin_transport_diagnostics(connect_started);
            let stream = open_transport(&self.cfg, &self.protector).await.map_err(friendly_transport_error)?;
            let wire_capture = Arc::new(std::sync::Mutex::new(WireCapture::default()));
            let wire_active = Arc::new(AtomicBool::new(true));
            let tee_stream = TeeStream::new(stream, wire_capture.clone(), wire_active.clone(), connect_started);
            let config = build_client_config(&self.cfg, None);
            emit(LogLevel::Info, "Client identity: russh_0.65.4 (attempt direct)");
            let offered = OfferedAlgorithms::from_preferred(&config.preferred);
            let russh_started_at = Instant::now();

            match timeout(
                SSH_HANDSHAKE_TIMEOUT,
                client::connect_stream(config, Box::new(tee_stream), ClientHandler::new(&self.cfg)),
            )
            .await
            {
                Err(_) => {
                    wire_active.store(false, Ordering::Relaxed);
                    return Err(io::Error::new(io::ErrorKind::TimedOut, "SSH handshake timed out"));
                }
                Ok(Ok(session)) => {
                    wire_active.store(false, Ordering::Relaxed);
                    if let Ok(capture) = wire_capture.lock() {
                        let server_ident = parse_wire(&capture.rx, false).ident;
                        if !server_ident.is_empty() {
                            emit(LogLevel::Info, format!("Server version: {server_ident}"));
                        }
                    }
                    if let Ok(mut capture) = wire_capture.lock() {
                        capture.rx.clear();
                        capture.tx.clear();
                    }
                    set_last_connect_info("ok=direct".to_string());
                    session
                }
                Ok(Err(err)) => {
                    let russh_error_at = Instant::now();
                    let class = classify_handshake_error(&err);
                    let main_diag = transport_diagnostics();
                    let wire = wire_capture.lock().map(|c| c.clone()).unwrap_or_default();
                    wire_active.store(false, Ordering::Relaxed);
                    let main_http_status = LAST_HTTP_STATUS.lock().map(|s| s.clone()).unwrap_or_default();
                    let _probe = probe_handshake(&self.cfg, &self.protector, &offered).await;
                    let eager = diagnostic_eager_probe(&self.cfg, &self.protector).await;
                    let pipe = diagnostic_pipe_probe(&self.cfg, &self.protector).await;
                    let cfg_summary = diagnostic_config_summary(&self.cfg);
                    let path = if main_diag.path.is_empty() { "error" } else { main_diag.path.as_str() };
                    let summary = make_wire_summary(
                        &err, &class, path, &wire, &offered, &main_diag,
                        &main_http_status, &eager, &pipe, &cfg_summary,
                        russh_started_at.duration_since(connect_started).as_millis(),
                        russh_error_at.duration_since(connect_started).as_millis(),
                        None,
                    );
                    emit(LogLevel::Debug, format!("SSH handshake diagnostics: {summary}"));
                    let banner_seen = !parse_wire(&wire.rx, false).ident.is_empty();
                    let friendly = if banner_seen {
                        "SSH handshake failed"
                    } else {
                        "Server closed the connection before the SSH banner (tried 1 client identity)"
                    };
                    return Err(io::Error::new(io::ErrorKind::ConnectionRefused, friendly));
                }
            }
        } else {
            self.connect_session_ladder(connect_started).await?
        };

        emit(LogLevel::Info, "Authenticating...");
        let auth = timeout(
            SSH_AUTH_TIMEOUT,
            session.authenticate_password(&self.cfg.username, &self.cfg.password),
        )
        .await
        .map_err(|_| {
            io::Error::new(io::ErrorKind::TimedOut, "Authentication failed - check username/password or account expiry")
        })?
        .map_err(|e| {
            emit(LogLevel::Debug, format!("Authentication detail: {e}"));
            io::Error::new(io::ErrorKind::PermissionDenied, "Authentication failed - check username/password or account expiry")
        })?;

        if !auth.success() {
            if let russh::client::AuthResult::Failure { remaining_methods, .. } = &auth {
                emit(LogLevel::Debug, format!("Authentication rejected; server accepts: {remaining_methods:?}"));
            } else {
                emit(LogLevel::Debug, "Authentication rejected by server");
            }
            let message = match &auth {
                russh::client::AuthResult::Failure { remaining_methods, .. } =>
                    format!("Authentication failed - server accepts: {remaining_methods:?}"),
                _ => "Authentication failed - check username/password or account expiry".to_string(),
            };
            return Err(io::Error::new(io::ErrorKind::PermissionDenied, message));
        }
        emit(LogLevel::Info, "Authentication successful");
        emit(LogLevel::Info, format!("SSH session ready ({} ms)", connect_started.elapsed().as_millis()));
        Ok(session)
    }

    async fn connect_session_ladder(&self, connect_started: Instant) -> io::Result<Handle<ClientHandler>> {
        let cache_key = format!("{}:{}:{}", self.cfg.host, self.cfg.port, self.cfg.transport_mode);
        let first_index = remembered_attempt(&cache_key);
        let deadline = connect_started + LADDER_BUDGET;
        let mut attempts = Vec::new();
        let mut final_handshake: Option<(
            russh::Error,
            WireCapture,
            crate::transport::TransportDiagnostics,
            String,
            u128,
            u128,
        )> = None;

        for offset in 0..CONNECT_ATTEMPTS.len() {
            let index = (first_index + offset) % CONNECT_ATTEMPTS.len();
            let attempt = CONNECT_ATTEMPTS[index];
            let attempt_started = Instant::now();
            let remaining = deadline.saturating_duration_since(attempt_started);
            if remaining.is_zero() {
                break;
            }

            begin_transport_diagnostics(attempt_started);
            if let Ok(mut status) = LAST_HTTP_STATUS.lock() {
                status.clear();
            }

            let wire_capture = Arc::new(std::sync::Mutex::new(WireCapture::default()));
            let wire_active = Arc::new(AtomicBool::new(true));
            let mut russh_start_ms = 0u128;

            let attempt_future = async {
                let stream = open_transport(&self.cfg, &self.protector)
                    .await
                    .map_err(friendly_transport_error)
                    .map_err(AttemptFailure::Transport)?;
                let tee_stream: BoxedStream = Box::new(TeeStream::new(
                    stream,
                    wire_capture.clone(),
                    wire_active.clone(),
                    attempt_started,
                ));
                let stream: BoxedStream = if attempt.hold_first_write {
                    Box::new(DeferredFirstWrite::new(tee_stream, DEFERRED_FIRST_WRITE_HOLD))
                } else {
                    tee_stream
                };
                let config = build_client_config(&self.cfg, attempt.client_id);
                let client_ident = attempt.client_id.unwrap_or("SSH-2.0-russh_0.65.4");
                emit(LogLevel::Info, format!(
                    "Client identity: {} (attempt {})",
                    client_ident.strip_prefix("SSH-2.0-").unwrap_or(client_ident),
                    attempt.name
                ));
                russh_start_ms = attempt_started.elapsed().as_millis();
                match timeout(
                    SSH_HANDSHAKE_TIMEOUT,
                    client::connect_stream(config, stream, ClientHandler::new(&self.cfg)),
                )
                .await
                {
                    Err(_) => Err(AttemptFailure::Timeout),
                    Ok(Err(error)) => Err(AttemptFailure::Handshake(error)),
                    Ok(Ok(session)) => Ok(session),
                }
            };

            let result = timeout(remaining, attempt_future).await;
            match result {
                Err(_) => {
                    wire_active.store(false, Ordering::Relaxed);
                    attempts.push(format!(
                        "{}:fail(total-budget,rx none,{}ms)",
                        attempt.name,
                        attempt_started.elapsed().as_millis()
                    ));
                    log::warn!(target: "RustRaySSH", "SSH compatibility ladder exhausted its 30s budget; attempts=[{}]",
                        attempts.join("|"));
                    emit(LogLevel::Debug, format!("SSH handshake timed out; attempts=[{}]", attempts.join("|")));
                    return Err(io::Error::new(io::ErrorKind::TimedOut, "SSH handshake timed out"));
                }
                Ok(Err(failure)) => {
                    let elapsed = attempt_started.elapsed().as_millis();
                    let wire = wire_capture.lock().map(|c| c.clone()).unwrap_or_default();
                    wire_active.store(false, Ordering::Relaxed);
                    let server_ident = parse_wire(&wire.rx, false).ident;
                    if !server_ident.is_empty() {
                        emit(LogLevel::Info, format!("Server version: {server_ident}"));
                    }
                    let banner_seen = !server_ident.is_empty();
                    let failure_name = attempt_failure_name(&failure);
                    attempts.push(format!(
                        "{}:fail({},rx {},{}ms)",
                        attempt.name,
                        failure_name,
                        if banner_seen { "seen" } else { "none" },
                        elapsed
                    ));

                    let retry = should_retry_attempt(&failure, banner_seen);
                    match failure {
                        AttemptFailure::Handshake(error) => {
                            let diagnostics = transport_diagnostics();
                            let http_status = LAST_HTTP_STATUS.lock().map(|s| s.clone()).unwrap_or_default();
                            final_handshake = Some((
                                error,
                                wire,
                                diagnostics,
                                http_status,
                                russh_start_ms,
                                elapsed,
                            ));
                            if retry {
                                continue;
                            }
                            break;
                        }
                        AttemptFailure::Transport(error) => {
                            let detail = error.to_string();
                            emit(LogLevel::Debug, format!("SSH transport failed; attempts=[{}]", attempts.join("|")));
                            return Err(io::Error::new(error.kind(), detail));
                        }
                        AttemptFailure::Timeout => {
                            emit(LogLevel::Debug, format!("SSH handshake timed out; attempts=[{}]", attempts.join("|")));
                            return Err(io::Error::new(io::ErrorKind::TimedOut, "SSH handshake timed out"));
                        }
                        AttemptFailure::Authentication(error) => {
                            return Err(io::Error::new(error.kind(), error));
                        }
                    }
                }
                Ok(Ok(session)) => {
                    wire_active.store(false, Ordering::Relaxed);
                    if let Ok(capture) = wire_capture.lock() {
                        let server_ident = parse_wire(&capture.rx, false).ident;
                        if !server_ident.is_empty() {
                            emit(LogLevel::Info, format!("Server version: {server_ident}"));
                        }
                    }
                    if let Ok(mut capture) = wire_capture.lock() {
                        capture.rx.clear();
                        capture.tx.clear();
                    }
                    attempts.push(format!("{}:ok({}ms)", attempt.name, attempt_started.elapsed().as_millis()));
                    remember_attempt(cache_key.clone(), index);
                    let connect_info = format!("attempts=[{}]; ok={}; total={}ms", attempts.join("|"), attempt.name, connect_started.elapsed().as_millis());
                    set_last_connect_info(connect_info.clone());
                    log::info!(target: "RustRaySSH", "SSH handshake succeeded; {}", connect_info);
                    return Ok(session);
                }
            }
        }

        if let Some((error, wire, diagnostics, http_status, russh_start_ms, error_ms)) = final_handshake {
            let class = classify_handshake_error(&error);
            let cfg_summary = diagnostic_config_summary(&self.cfg);
            let path = if diagnostics.path.is_empty() { "error" } else { diagnostics.path.as_str() };
            let attempts_summary = format!("[{}]", attempts.join("|"));
            let offered_config = build_client_config(&self.cfg, None);
            let offered = OfferedAlgorithms::from_preferred(&offered_config.preferred);
            let summary = make_wire_summary(
                &error, &class, path, &wire, &offered, &diagnostics,
                &http_status, "not-run", "not-run", &cfg_summary,
                russh_start_ms, error_ms, Some(&attempts_summary),
            );
            emit(LogLevel::Debug, format!("SSH handshake diagnostics: {summary}"));
            let banner_seen = !parse_wire(&wire.rx, false).ident.is_empty();
            let friendly_message = if banner_seen {
                "SSH handshake failed".to_string()
            } else {
                format!("Server closed the connection before the SSH banner (tried {} client identities)", attempts.len())
            };
            return Err(io::Error::new(io::ErrorKind::ConnectionRefused, friendly_message));
        }

        emit(LogLevel::Debug, format!("SSH compatibility ladder exhausted; attempts=[{}]", attempts.join("|")));
        Err(io::Error::new(io::ErrorKind::TimedOut, "SSH handshake timed out"))
    }
}

#[derive(Default)]
struct OfferedAlgorithms {
    kex: Vec<String>,
    hostkey: Vec<String>,
    cipher: Vec<String>,
    mac: Vec<String>,
}

impl OfferedAlgorithms {
    fn from_preferred(preferred: &Preferred) -> Self {
        Self {
            kex: preferred.kex.iter().map(|name| name.as_ref().to_owned()).collect(),
            hostkey: preferred.key.iter().map(|algorithm| algorithm.as_str().to_string()).collect(),
            cipher: preferred.cipher.iter().map(|name| name.as_ref().to_owned()).collect(),
            mac: preferred.mac.iter().map(|name| name.as_ref().to_owned()).collect(),
        }
    }
}

#[derive(Default)]
struct ServerAlgorithms {
    lists: [Vec<String>; 10],
}

enum ProbePacket {
    KexInit(ServerAlgorithms),
    Disconnect { reason: u32, description: String },
}

#[derive(Default)]
struct ProbeDetails {
    http_status: String,
    server_ident: String,
    algorithms: Option<ServerAlgorithms>,
    disconnect: Option<String>,
    error: Option<String>,
}

fn classify_handshake_error(error: &russh::Error) -> String {
    match error {
        russh::Error::Disconnect => "Disconnect".to_string(),
        russh::Error::HUP => "HUP".to_string(),
        russh::Error::NoCommonAlgo { kind, .. } => format!("NoCommonAlgo:{kind:?}"),
        russh::Error::ConnectionTimeout => "ConnectionTimeout".to_string(),
        other => format!("Other:{other:?}"),
    }
}

async fn probe_handshake(
    cfg: &SshBridgeConfig,
    protector: &SocketProtector,
    offered: &OfferedAlgorithms,
) -> String {
    let probe = timeout(Duration::from_secs(5), async {
        let transport = open_transport(cfg, protector).await;
        let http_status = LAST_HTTP_STATUS
            .lock()
            .map(|status| status.clone())
            .unwrap_or_default();
        let mut details = ProbeDetails {
            http_status,
            ..ProbeDetails::default()
        };

        let mut stream = match transport {
            Ok(stream) => stream,
            Err(error) => {
                details.error = Some(format!("transport:{error}"));
                return details;
            }
        };

        match read_server_identification(&mut stream).await {
            Ok(ident) => details.server_ident = ident,
            Err(error) => {
                details.error = Some(format!("ident:{error}"));
                return details;
            }
        }

        if let Err(error) = stream.write_all(b"SSH-2.0-RustRayProbe\r\n").await {
            details.error = Some(format!("client-ident:{error}"));
            return details;
        }
        if let Err(error) = stream.flush().await {
            details.error = Some(format!("client-ident-flush:{error}"));
            return details;
        }

        match read_probe_packet(&mut stream).await {
            Ok(ProbePacket::KexInit(algorithms)) => {
                details.algorithms = Some(algorithms);
            }
            Ok(ProbePacket::Disconnect { reason, description }) => {
                details.disconnect = Some(format!("{reason}:{}", sanitize_diagnostic(&description)));
            }
            Err(error) => details.error = Some(format!("packet:{error}")),
        }
        details
    })
    .await;

    match probe {
        Err(_) => {
            if cfg.transport_mode.trim().eq_ignore_ascii_case("direct") {
                "direct=no-banner-5s".to_string()
            } else {
                let status = LAST_HTTP_STATUS.lock().map(|s| s.clone()).unwrap_or_default();
                if status.is_empty() { "probe=no-http-response-5s".to_string() } else { format!("http={}", escape_summary(&status)) }
            }
        },
        Ok(details) => format_probe_summary(details, offered),
    }
}

async fn read_server_identification(stream: &mut crate::transport::BoxedStream) -> io::Result<String> {
    let mut total = 0usize;
    loop {
        let mut line = Vec::with_capacity(128);
        loop {
            let mut byte = [0u8; 1];
            stream.read_exact(&mut byte).await?;
            total += 1;
            if total > 4096 {
                return Err(io::Error::new(io::ErrorKind::InvalidData, "identification preamble exceeded 4KB"));
            }
            if byte[0] == b'\n' {
                break;
            }
            if line.len() >= 255 {
                return Err(io::Error::new(io::ErrorKind::InvalidData, "SSH identification line exceeded 255 bytes"));
            }
            line.push(byte[0]);
        }
        if line.last() == Some(&b'\r') {
            line.pop();
        }
        let text = String::from_utf8_lossy(&line).trim().to_string();
        if text.starts_with("SSH-") {
            return Ok(text);
        }
    }
}

async fn read_probe_packet(stream: &mut crate::transport::BoxedStream) -> io::Result<ProbePacket> {
    let mut length_bytes = [0u8; 4];
    stream.read_exact(&mut length_bytes).await?;
    let packet_length = u32::from_be_bytes(length_bytes) as usize;
    if !(6..=35_000).contains(&packet_length) {
        return Err(io::Error::new(io::ErrorKind::InvalidData, format!("SSH packet length out of range: {packet_length}")));
    }
    let mut packet = vec![0u8; packet_length];
    stream.read_exact(&mut packet).await?;
    parse_probe_packet(&length_bytes, &packet)
}

fn parse_probe_packet(length_bytes: &[u8; 4], packet: &[u8]) -> io::Result<ProbePacket> {
    let packet_length = u32::from_be_bytes(*length_bytes) as usize;
    if packet_length != packet.len() || !(6..=35_000).contains(&packet_length) {
        return Err(io::Error::new(io::ErrorKind::InvalidData, "invalid SSH packet length"));
    }
    let padding_length = packet[0] as usize;
    if padding_length < 4 || padding_length + 1 >= packet.len() {
        return Err(io::Error::new(io::ErrorKind::InvalidData, "invalid SSH packet padding"));
    }
    let payload_end = packet.len() - padding_length;
    let message = packet[1];
    match message {
        20 => {
            if payload_end < 18 {
                return Err(io::Error::new(io::ErrorKind::InvalidData, "truncated SSH_MSG_KEXINIT"));
            }
            let mut offset = 18usize;
            let mut lists: [Vec<String>; 10] = std::array::from_fn(|_| Vec::new());
            for list in &mut lists {
                let value = read_probe_string(packet, &mut offset, payload_end)?;
                let text = std::str::from_utf8(value)
                    .map_err(|_| io::Error::new(io::ErrorKind::InvalidData, "non-UTF8 SSH name-list"))?;
                if !text.is_empty() {
                    *list = text.split(',').map(str::to_string).collect();
                }
            }
            if offset + 5 > payload_end {
                return Err(io::Error::new(io::ErrorKind::InvalidData, "truncated SSH_MSG_KEXINIT trailer"));
            }
            Ok(ProbePacket::KexInit(ServerAlgorithms { lists }))
        }
        1 => {
            let mut offset = 2usize;
            if offset + 4 > payload_end {
                return Err(io::Error::new(io::ErrorKind::InvalidData, "truncated SSH_MSG_DISCONNECT reason"));
            }
            let reason = u32::from_be_bytes(packet[offset..offset + 4].try_into().unwrap());
            offset += 4;
            let description = String::from_utf8_lossy(read_probe_string(packet, &mut offset, payload_end)?).to_string();
            let _language = read_probe_string(packet, &mut offset, payload_end)?;
            Ok(ProbePacket::Disconnect { reason, description })
        }
        other => Err(io::Error::new(io::ErrorKind::InvalidData, format!("unexpected SSH message type {other}"))),
    }
}

fn read_probe_string<'a>(packet: &'a [u8], offset: &mut usize, end: usize) -> io::Result<&'a [u8]> {
    if *offset + 4 > end {
        return Err(io::Error::new(io::ErrorKind::InvalidData, "truncated SSH string length"));
    }
    let length = u32::from_be_bytes(packet[*offset..*offset + 4].try_into().unwrap()) as usize;
    *offset += 4;
    let string_end = (*offset).checked_add(length)
        .filter(|value| *value <= end)
        .ok_or_else(|| io::Error::new(io::ErrorKind::InvalidData, "SSH string exceeds packet boundary"))?;
    let value = &packet[*offset..string_end];
    *offset = string_end;
    Ok(value)
}



#[derive(Default)]
struct ParsedWire {
    ident: String,
    messages: Vec<u8>,
    disconnect: Option<String>,
    kex_lists: Option<[Vec<String>; 10]>,
    tx_kexinit_len: Option<usize>,
}

fn parse_wire(bytes: &[u8], outbound: bool) -> ParsedWire {
    let mut parsed = ParsedWire::default();
    let Some(ident_at) = bytes.windows(4).position(|w| w == b"SSH-") else { return parsed; };
    let Some(line_rel) = bytes[ident_at..].windows(2).position(|w| w == b"\r\n") else {
        parsed.ident = escaped_wire(&bytes[ident_at..], 80);
        return parsed;
    };
    let line_end = ident_at + line_rel;
    parsed.ident = escaped_wire(&bytes[ident_at..line_end], 80);
    let mut pos = line_end + 2;
    while pos + 5 <= bytes.len() {
        let packet_len = u32::from_be_bytes(bytes[pos..pos + 4].try_into().unwrap()) as usize;
        if !(6..=35000).contains(&packet_len) { break; }
        let end = match pos.checked_add(4 + packet_len) {
            Some(v) if v <= bytes.len() => v,
            _ => break,
        };
        let padding = bytes[pos + 4] as usize;
        if padding < 4 || padding + 1 >= packet_len { break; }
        let payload_end = end - padding;
        let msg = bytes[pos + 5];
        parsed.messages.push(msg);
        if msg == 20 {
            if outbound { parsed.tx_kexinit_len = Some(4 + packet_len); }
            let mut cursor = pos + 22;
            let mut lists: [Vec<String>; 10] = std::array::from_fn(|_| Vec::new());
            let mut valid = true;
            for list in &mut lists {
                if cursor + 4 > payload_end { valid = false; break; }
                let len = u32::from_be_bytes(bytes[cursor..cursor + 4].try_into().unwrap()) as usize;
                cursor += 4;
                let Some(next) = cursor.checked_add(len).filter(|v| *v <= payload_end) else {
                    valid = false;
                    break;
                };
                if len > 0 {
                    let value = String::from_utf8_lossy(&bytes[cursor..next]);
                    *list = value.split(',').map(str::to_string).collect();
                }
                cursor = next;
            }
            if valid && !outbound { parsed.kex_lists = Some(lists); }
        } else if msg == 1 && !outbound {
            let mut cursor = pos + 6;
            if cursor + 4 <= payload_end {
                let reason = u32::from_be_bytes(bytes[cursor..cursor + 4].try_into().unwrap());
                cursor += 4;
                if cursor + 4 <= payload_end {
                    let len = u32::from_be_bytes(bytes[cursor..cursor + 4].try_into().unwrap()) as usize;
                    cursor += 4;
                    if let Some(next) = cursor.checked_add(len).filter(|v| *v <= payload_end) {
                        let desc = String::from_utf8_lossy(&bytes[cursor..next]);
                        parsed.disconnect = Some(format!("{}:{}", reason, truncate_diagnostic(&sanitize_diagnostic(&desc), 120)));
                    }
                }
            }
        }
        pos = end;
        if msg == 21 { break; }
    }
    parsed
}

fn escaped_wire(bytes: &[u8], max: usize) -> String {
    let mut out = String::new();
    for &b in bytes {
        let part = match b {
            b'\r' => "\\r".to_string(),
            b'\n' => "\\n".to_string(),
            0x20..=0x7e => (b as char).to_string(),
            _ => format!("\\x{b:02x}"),
        };
        if out.len() + part.len() > max { break; }
        out.push_str(&part);
    }
    out
}

fn first_common(server: &[String], offered: &[String]) -> String {
    server.iter().find(|name| offered.iter().any(|candidate| candidate == *name))
        .cloned().unwrap_or_else(|| "none".to_string())
}

fn filtered_resp(headers: &[String]) -> String {
    let mut output = Vec::new();
    for block in headers {
        let normalized = block.replace("\\r\\n", "\n");
        for line in normalized.lines().skip(1) {
            if let Some((name, value)) = line.split_once(':') {
                let key = name.trim();
                if ["server", "via", "upgrade", "connection", "cf-ray"]
                    .iter().any(|allowed| key.eq_ignore_ascii_case(allowed)) {
                    output.push(format!("{}: {}", key, value.trim()));
                }
            }
        }
    }
    truncate_diagnostic(&output.join("|"), 250)
}

fn truncate_summary_fields(mut fields: Vec<String>, max_len: usize) -> Vec<String> {
    while fields.join("; ").len() > max_len && fields.len() > 3 { fields.pop(); }
    fields
}

fn make_wire_summary(
    err: &russh::Error,
    class: &str,
    path: &str,
    capture: &WireCapture,
    offered: &OfferedAlgorithms,
    diag: &crate::transport::TransportDiagnostics,
    http: &str,
    eager: &str,
    pipe: &str,
    cfg: &str,
    russh_start_ms: u128,
    russh_error_ms: u128,
    attempts: Option<&str>,
) -> String {
    let tx = parse_wire(&capture.tx, true);
    let rx = parse_wire(&capture.rx, false);
    let mut fields = vec![
        format!("class={class}"),
        format!("path={path}"),
        format!("t={}/{}/{}/{}/{}ms",
            diag.t_tcp.map(|v| v.to_string()).unwrap_or_else(|| "none".to_string()),
            diag.t_payload_to_first_byte.map(|v| v.to_string()).unwrap_or_else(|| "none".to_string()),
            russh_start_ms,
            capture.first_rx_ms.map(|v| v.to_string()).unwrap_or_else(|| "none".to_string()),
            russh_error_ms),
        format!("rx_ident={}", if rx.ident.is_empty() { "none" } else { &rx.ident }),
        format!("tx_ident={}", if tx.ident.is_empty() { "none" } else { &tx.ident }),
        format!("tx_at={}ms", capture.first_tx_ms.map(|v| v.to_string()).unwrap_or_else(|| "none".to_string())),
        format!("tx:{:?}", tx.messages),
        format!("rx:{:?}", rx.messages),
    ];
    if let Some(attempts) = attempts {
        fields.push(format!("attempts={attempts}"));
    }
    if let Some(disconnect) = rx.disconnect { fields.push(format!("disc={disconnect}")); }
    fields.push(format!("close={}", if capture.close.is_empty() { "none" } else { &capture.close }));
    if let Some(lists) = rx.kex_lists {
        let enc = merge_names(&lists[2], &lists[3]);
        let mac = merge_names(&lists[4], &lists[5]);
        fields.push(format!("common=kex:{}|hk:{}|enc:{}|mac:{}",
            first_common(&lists[0], &offered.kex),
            first_common(&lists[1], &offered.hostkey),
            first_common(&enc, &offered.cipher),
            first_common(&mac, &offered.mac)));
        fields.push(format!("srv_kex={}", truncate_diagnostic(&lists[0].join(","), 200)));
        fields.push(format!("srv_hk={}", truncate_diagnostic(&lists[1].join(","), 200)));
        fields.push(format!("srv_enc={}", truncate_diagnostic(&enc.join(","), 200)));
        fields.push(format!("srv_mac={}", truncate_diagnostic(&mac.join(","), 200)));
    }
    if let Some(len) = tx.tx_kexinit_len { fields.push(format!("tx_kexinit_len={len}")); }
    fields.push(format!("eager={}", truncate_diagnostic(eager, 180)));
    fields.push(format!("pipe={}", truncate_diagnostic(pipe, 180)));
    fields.push(format!("http={}", if http.is_empty() { "none".to_string() } else { escape_summary(http) }));
    let resp = filtered_resp(&diag.response_headers);
    fields.push(format!("resp={}", if resp.is_empty() { "none" } else { &resp }));
    fields.push(format!("sent={}", if diag.sent.is_empty() { "none".to_string() } else { truncate_diagnostic(&diag.sent, 150) }));
    fields.push(format!("cfg={}", truncate_diagnostic(cfg, 200)));

    let full = format!("SSH handshake failed: {err} [{}]", fields.join("; "));
    log::info!(target: "RustRaySSH", "{}", full);
    truncate_summary_fields(fields, 2500).join("; ")
}

fn escape_summary(value: &str) -> String {
    value.chars().map(|c| if c.is_control() || c == ';' { ' ' } else { c }).collect()
}

fn diagnostic_config_summary(cfg: &SshBridgeConfig) -> String {
    let payload = mask_payload(&cfg.payload);
    let proxy = cfg.parsed_proxy().map(|p| {
        if p.auth.is_some() { format!("{}:{}@***", p.host, p.port) } else { format!("{}:{}", p.host, p.port) }
    }).unwrap_or_else(|| "none".to_string());
    format!(
        "transportMode={},payload={},proxy={},sni={},wsHost={},wsPath={},port={},poolSize={},enhanced={}",
        escape_summary(&cfg.transport_mode),
        truncate_diagnostic(&payload.replace("\r", "\\r").replace("\n", "\\n"), 220),
        proxy,
        escape_summary(&cfg.sni),
        escape_summary(&cfg.ws_host),
        escape_summary(&cfg.ws_path),
        cfg.port,
        cfg.pool_size,
        cfg.enhanced
    )
}

fn mask_payload(payload: &str) -> String {
    let mut out = payload.replace("[auth]", "***");
    let mut start = 0usize;
    loop {
        let lower = out.to_ascii_lowercase();
        let Some(pos) = lower[start..].find("authorization:") else { break; };
        let value_start = start + pos + "authorization:".len();
        let end = out[value_start..].find('\n').map(|n| value_start+n).unwrap_or(out.len());
        out.replace_range(value_start..end, " ***");
        start = value_start + 4;
        if start >= out.len() { break; }
    }
    out
}

fn format_probe_summary(details: ProbeDetails, offered: &OfferedAlgorithms) -> String {
    let http_status = if details.http_status.is_empty() {
        "none"
    } else {
        details.http_status.as_str()
    };
    let server_ident = if details.server_ident.is_empty() {
        "none"
    } else {
        details.server_ident.as_str()
    };
    let mut fields = vec![
        format!("http={http_status}"),
        format!("server={server_ident}"),
    ];
    if let Some(disconnect) = details.disconnect {
        fields.push(format!("disconnect={disconnect}"));
    }
    if let Some(error) = details.error {
        fields.push(format!("probe_error={}", sanitize_diagnostic(&error)));
    }
    if let Some(server) = details.algorithms {
        let kex = &server.lists[0];
        let hostkey = &server.lists[1];
        let ciphers = merge_names(&server.lists[2], &server.lists[3]);
        let macs = merge_names(&server.lists[4], &server.lists[5]);
        fields.push(format!("kex_common={}", intersection(kex, &offered.kex)));
        fields.push(format!("hostkey_common={}", intersection(hostkey, &offered.hostkey)));
        fields.push(format!("cipher_common={}", intersection(&ciphers, &offered.cipher)));
        fields.push(format!("mac_common={}", intersection(&macs, &offered.mac)));
        fields.push(format!("server_kex={}", compact_names(kex)));
        fields.push(format!("server_mac={}", compact_names(&macs)));
    }
    truncate_diagnostic(&fields.join("; "), 680)
}

fn merge_names(first: &[String], second: &[String]) -> Vec<String> {
    let mut merged = first.to_vec();
    for name in second {
        if !merged.contains(name) {
            merged.push(name.clone());
        }
    }
    merged
}

fn intersection(server: &[String], offered: &[String]) -> String {
    let common: Vec<&str> = server.iter()
        .filter(|name| offered.iter().any(|candidate| candidate == *name))
        .map(String::as_str)
        .collect();
    if common.is_empty() { "none".to_string() } else { common.join(",") }
}

fn compact_names(names: &[String]) -> String {
    let joined = names.iter().take(8).cloned().collect::<Vec<_>>().join(",");
    if names.len() > 8 { format!("{joined},...") } else { joined }
}

fn sanitize_diagnostic(value: &str) -> String {
    value.chars()
        .map(|ch| if ch.is_control() || ch == ';' { ' ' } else { ch })
        .collect::<String>()
}

fn truncate_diagnostic(value: &str, max_chars: usize) -> String {
    let mut output = value.to_string();
    if output.chars().count() > max_chars {
        let mut end = 0usize;
        for (index, ch) in output.char_indices().take_while(|(_, _)| true).take(max_chars - 3) {
            end = index + ch.len_utf8();
        }
        output.truncate(end);
        output.push_str("...");
    }
    output
}

#[cfg(test)]
mod probe_parser_tests {
    use super::*;

    fn push_string(output: &mut Vec<u8>, value: &[u8]) {
        output.extend_from_slice(&(value.len() as u32).to_be_bytes());
        output.extend_from_slice(value);
    }

    #[test]
    fn parses_synthetic_kexinit_packet() {
        let names = [
            b"curve25519-sha256,diffie-hellman-group14-sha1".as_slice(),
            b"ssh-ed25519,ssh-rsa".as_slice(),
            b"aes128-ctr".as_slice(),
            b"aes256-ctr".as_slice(),
            b"hmac-sha2-256".as_slice(),
            b"hmac-sha1".as_slice(),
            b"none".as_slice(),
            b"none".as_slice(),
            b"".as_slice(),
            b"".as_slice(),
        ];
        let mut packet = vec![4u8, 20u8];
        packet.extend_from_slice(&[0xA5; 16]);
        for name_list in names {
            push_string(&mut packet, name_list);
        }
        packet.push(0); // first_kex_packet_follows
        packet.extend_from_slice(&[0, 0, 0, 0]); // reserved
        packet.extend_from_slice(&[0xEE; 4]); // padding
        let length = (packet.len() as u32).to_be_bytes();
        let parsed = parse_probe_packet(&length, &packet).expect("synthetic KEXINIT should parse");
        match parsed {
            ProbePacket::KexInit(parsed) => {
                assert_eq!(parsed.lists[0].join(","), "curve25519-sha256,diffie-hellman-group14-sha1");
                assert_eq!(parsed.lists[1].join(","), "ssh-ed25519,ssh-rsa");
                assert_eq!(parsed.lists[4].join(","), "hmac-sha2-256");
                assert_eq!(parsed.lists[5].join(","), "hmac-sha1");
            }
            ProbePacket::Disconnect { .. } => panic!("expected KEXINIT"),
        }
    }
}


#[cfg(test)]
mod patch_1c_wire_tests {
    use super::*;

    fn push_string(out: &mut Vec<u8>, value: &[u8]) {
        out.extend_from_slice(&(value.len() as u32).to_be_bytes());
        out.extend_from_slice(value);
    }

    fn packet(payload: &[u8]) -> Vec<u8> {
        let padding_len = 4usize;
        let packet_len = 1 + payload.len() + padding_len;
        let mut out = Vec::new();
        out.extend_from_slice(&(packet_len as u32).to_be_bytes());
        out.push(padding_len as u8);
        out.extend_from_slice(payload);
        out.extend_from_slice(&[0; 4]);
        out
    }

    #[test]
    fn parses_ident_and_kexinit() {
        let mut payload = vec![20];
        payload.extend_from_slice(&[7; 16]);
        for value in [
            b"curve25519-sha256".as_slice(), b"ssh-ed25519".as_slice(),
            b"aes128-ctr".as_slice(), b"aes128-ctr".as_slice(),
            b"hmac-sha2-256".as_slice(), b"hmac-sha2-256".as_slice(),
            b"none".as_slice(), b"none".as_slice(), b"".as_slice(), b"".as_slice()
        ] { push_string(&mut payload, value); }
        payload.push(0);
        payload.extend_from_slice(&[0, 0, 0, 0]);
        let mut wire = b"SSH-2.0-server\r\n".to_vec();
        wire.extend_from_slice(&packet(&payload));
        let parsed = parse_wire(&wire, false);
        assert_eq!(parsed.ident, "SSH-2.0-server");
        assert_eq!(parsed.messages, vec![20]);
        assert_eq!(parsed.kex_lists.unwrap()[0], vec!["curve25519-sha256"]);
    }

    #[test]
    fn parses_disconnect_reason_three() {
        let mut payload = vec![1];
        payload.extend_from_slice(&3u32.to_be_bytes());
        push_string(&mut payload, b"service unavailable");
        push_string(&mut payload, b"en");
        let mut wire = b"SSH-2.0-server\r\n".to_vec();
        wire.extend_from_slice(&packet(&payload));
        let parsed = parse_wire(&wire, false);
        assert_eq!(parsed.messages, vec![1]);
        assert_eq!(parsed.disconnect.as_deref(), Some("3:service unavailable"));
    }

    #[test]
    fn ignores_truncated_packet() {
        let mut wire = b"SSH-2.0-server\r\n".to_vec();
        wire.extend_from_slice(&100u32.to_be_bytes());
        wire.extend_from_slice(&[4, 20, 1, 2]);
        let parsed = parse_wire(&wire, false);
        assert!(parsed.messages.is_empty());
    }

    #[test]
    fn summary_drops_low_priority_fields_first() {
        let fields = vec!["class=Disconnect".to_string(), "path=101".to_string(), "t=1/2/3/4/5ms".to_string(),
            "rx_ident=server".to_string(), "tx_ident=client".to_string(),
            "sent=".to_string() + &"x".repeat(160), "cfg=".to_string() + &"y".repeat(300)];
        let selected = truncate_summary_fields(fields, 55);
        assert_eq!(selected, vec!["class=Disconnect", "path=101", "t=1/2/3/4/5ms"]);
    }
}


#[cfg(test)]
mod patch_2_ladder_tests {
    use super::*;

    #[test]
    fn channel_failure_classifier_maps_russh_variants() {
        use russh::ChannelOpenFailure as F;
        assert_eq!(classify_russh_channel_error(&russh::Error::ChannelOpenFailure(F::ConnectFailed), false), ChannelFailureClass::ConnectFailed);
        assert_eq!(classify_russh_channel_error(&russh::Error::ChannelOpenFailure(F::AdministrativelyProhibited), false), ChannelFailureClass::AdministrativelyProhibited);
        assert_eq!(classify_russh_channel_error(&russh::Error::ChannelOpenFailure(F::ResourceShortage), false), ChannelFailureClass::ResourceShortage);
        assert_eq!(classify_russh_channel_error(&russh::Error::ChannelOpenFailure(F::UnknownChannelType), false), ChannelFailureClass::UnknownChannelType);
        assert_eq!(classify_russh_channel_error(&russh::Error::Disconnect, false), ChannelFailureClass::SessionDead);
        assert_eq!(classify_russh_channel_error(&russh::Error::HUP, false), ChannelFailureClass::SessionDead);
        assert_eq!(classify_russh_channel_error(&russh::Error::SendError, false), ChannelFailureClass::SessionDead);
        assert_eq!(classify_russh_channel_error(&russh::Error::RecvError, false), ChannelFailureClass::SessionDead);
        assert_eq!(classify_russh_channel_error(&russh::Error::KexInit, false), ChannelFailureClass::Other);
        assert_eq!(classify_russh_channel_error(&russh::Error::KexInit, true), ChannelFailureClass::SessionDead);
    }

    #[test]
    fn only_dead_sessions_and_timeouts_are_evicted() {
        for class in [ChannelFailureClass::SessionDead, ChannelFailureClass::Timeout] {
            assert!(should_evict_channel_session(class));
        }
        for class in [ChannelFailureClass::ConnectFailed, ChannelFailureClass::AdministrativelyProhibited, ChannelFailureClass::ResourceShortage, ChannelFailureClass::UnknownChannelType, ChannelFailureClass::Other] {
            assert!(!should_evict_channel_session(class));
        }
    }

    #[test]
    fn ladder_order_is_proven_identity_first() {
        assert_eq!(CONNECT_ATTEMPTS[0].name, "B1");
        assert_eq!(CONNECT_ATTEMPTS[0].client_id, Some(OPENSSH_COMPAT_CLIENT_ID));
        assert!(!CONNECT_ATTEMPTS[0].hold_first_write);
        assert_eq!(CONNECT_ATTEMPTS[1].name, "B2");
        assert_eq!(CONNECT_ATTEMPTS[1].client_id, Some(OPENSSH_COMPAT_CLIENT_ID));
        assert!(CONNECT_ATTEMPTS[1].hold_first_write);
        assert_eq!(CONNECT_ATTEMPTS[2].name, "B3");
        assert_eq!(CONNECT_ATTEMPTS[2].client_id, Some(DROPBEAR_COMPAT_CLIENT_ID));
        assert!(!CONNECT_ATTEMPTS[2].hold_first_write);
        assert_eq!(CONNECT_ATTEMPTS[3].name, "B4");
        assert_eq!(CONNECT_ATTEMPTS[3].client_id, None);
        assert!(!CONNECT_ATTEMPTS[3].hold_first_write);
        assert_eq!(DEFERRED_FIRST_WRITE_HOLD, Duration::from_millis(1500));
    }

    #[test]
    fn payload_ws_ssl_modes_use_ladder_but_direct_does_not() {
        for mode in ["payload", "ws", "ssl_payload"] {
            assert!(uses_compatibility_ladder(mode), "{mode}");
        }
        assert!(!uses_compatibility_ladder("direct"));
        assert!(!uses_compatibility_ladder(" DIRECT "));
    }

    #[test]
    fn retries_only_early_handshake_close_without_server_banner() {
        assert!(should_retry_attempt(
            &AttemptFailure::Handshake(russh::Error::Disconnect),
            false,
        ));
        assert!(should_retry_attempt(
            &AttemptFailure::Handshake(russh::Error::HUP),
            false,
        ));
        assert!(should_retry_attempt(
            &AttemptFailure::Handshake(russh::Error::IO(io::Error::new(
                io::ErrorKind::UnexpectedEof,
                "early EOF",
            ))),
            false,
        ));
        for kind in [
            io::ErrorKind::ConnectionReset,
            io::ErrorKind::BrokenPipe,
            io::ErrorKind::ConnectionAborted,
            io::ErrorKind::NotConnected,
        ] {
            assert!(should_retry_attempt(
                &AttemptFailure::Handshake(russh::Error::IO(io::Error::new(kind, "early close"))),
                false,
            ));
        }
    }

    #[test]
    fn does_not_retry_when_server_banner_was_received() {
        assert!(!should_retry_attempt(
            &AttemptFailure::Handshake(russh::Error::Disconnect),
            true,
        ));
    }

    #[test]
    fn does_not_retry_auth_transport_timeout_or_algorithm_failures() {
        assert!(!should_retry_attempt(
            &AttemptFailure::Authentication(io::Error::new(io::ErrorKind::PermissionDenied, "auth")),
            false,
        ));
        assert!(!should_retry_attempt(
            &AttemptFailure::Transport(io::Error::new(io::ErrorKind::ConnectionReset, "proxy")),
            false,
        ));
        assert!(!should_retry_attempt(&AttemptFailure::Timeout, false));
        assert!(!should_retry_attempt(
            &AttemptFailure::Handshake(russh::Error::NoCommonAlgo {
                kind: russh::AlgorithmKind::Kex,
                ours: vec!["curve25519-sha256".to_string()],
                theirs: vec!["diffie-hellman-group14-sha1".to_string()],
            }),
            false,
        ));
    }
}


#[cfg(test)]
mod friendly_transport_error_tests {
    use super::*;

    #[test]
    fn transport_errors_map_to_friendly_messages() {
        assert_eq!(
            friendly_transport_error(io::Error::new(io::ErrorKind::AddrNotAvailable, "DNS lookup failed")).to_string(),
            "DNS lookup failed"
        );
        assert_eq!(
            friendly_transport_error(io::Error::new(io::ErrorKind::TimedOut, "socket timeout")).to_string(),
            "Cannot connect to server (timeout)"
        );
        assert_eq!(
            friendly_transport_error(io::Error::new(io::ErrorKind::ConnectionRefused, "refused")).to_string(),
            "Cannot connect to server (refused)"
        );
        assert_eq!(
            friendly_transport_error(io::Error::new(io::ErrorKind::Other, "TLS handshake failed")).to_string(),
            "TLS handshake failed"
        );
        assert_eq!(
            friendly_transport_error(io::Error::new(io::ErrorKind::ConnectionRefused, "Payload rejected: HTTP/1.1 403 Forbidden")).to_string(),
            "Payload rejected: HTTP/1.1 403 Forbidden"
        );
    }
}
