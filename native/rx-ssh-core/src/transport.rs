use std::future::Future;
use std::io;
use std::net::SocketAddr;
use std::os::fd::AsRawFd;
use std::pin::Pin;
use std::sync::Arc;
use std::task::{Context, Poll};
use std::time::{Duration, Instant};

use base64::Engine;
use futures_util::{SinkExt, StreamExt};
use ring::rand::SecureRandom;
use rustls::pki_types::ServerName;
use rustls::{ClientConfig, RootCertStore};
use socket2::{Domain, Protocol, Socket, Type};
use tokio::io::{AsyncRead, AsyncReadExt, AsyncWrite, AsyncWriteExt, ReadBuf};
use tokio::net::{lookup_host, TcpStream};
use tokio::time::{sleep, timeout, Sleep};
use tokio_rustls::TlsConnector;
use tokio_tungstenite::{tungstenite::protocol::{Message, Role}, WebSocketStream};

use crate::config::{ParsedProxy, SshBridgeConfig};
use crate::logging::{emit, LogLevel};

pub trait AsyncStream: AsyncRead + AsyncWrite + Unpin + Send {}
impl<T: AsyncRead + AsyncWrite + Unpin + Send> AsyncStream for T {}

pub type BoxedStream = Box<dyn AsyncStream>;
pub type SocketProtector = Arc<dyn Fn(i32) -> bool + Send + Sync>;

pub(crate) static LAST_HTTP_STATUS: std::sync::Mutex<String> =
    std::sync::Mutex::new(String::new());

#[derive(Clone, Default)]
pub(crate) struct TransportDiagnostics {
    pub t_tcp: Option<u128>,
    pub t_payload_to_first_byte: Option<u128>,
    pub t_first_byte_to_close_or_open: Option<String>,
    pub bytes_after_headers: usize,
    pub response_headers: Vec<String>,
    pub path: String,
    pub sent: String,
    pub started: Option<Instant>,
    pub payload_written_at: Option<Instant>,
    pub first_byte_at: Option<Instant>,
}
pub(crate) static TRANSPORT_DIAGNOSTICS: std::sync::Mutex<TransportDiagnostics> =
    std::sync::Mutex::new(TransportDiagnostics {
        t_tcp: None,
        t_payload_to_first_byte: None,
        t_first_byte_to_close_or_open: None,
        bytes_after_headers: 0,
        response_headers: Vec::new(),
        path: String::new(),
        sent: String::new(),
        started: None,
        payload_written_at: None,
        first_byte_at: None,
    });

pub(crate) fn begin_transport_diagnostics(started: Instant) {
    if let Ok(mut d) = TRANSPORT_DIAGNOSTICS.lock() {
        *d = TransportDiagnostics { started: Some(started), ..TransportDiagnostics::default() };
    }
}

pub(crate) fn transport_diagnostics() -> TransportDiagnostics {
    TRANSPORT_DIAGNOSTICS.lock().map(|d| d.clone()).unwrap_or_default()
}

fn escaped_diagnostic(bytes: &[u8], max: usize) -> String {
    let mut out = String::new();
    for &b in bytes {
        let part = match b {
            b'\r' => "\\r".to_string(),
            b'\n' => "\\n".to_string(),
            0 => "<NUL>".to_string(),
            b'\t' => "\\t".to_string(),
            0x20..=0x7e => (b as char).to_string(),
            _ => format!("\\x{b:02x}"),
        };
        if out.len() + part.len() > max { break; }
        out.push_str(&part);
    }
    out
}

fn safe_payload_for_diagnostics(value: &str) -> String {
    let mut safe = value.to_string();
    let mut start = 0usize;
    loop {
        if start >= safe.len() { break; }
        let lower = safe.to_ascii_lowercase();
        let Some(pos) = lower[start..].find("authorization:") else { break; };
        let value_start = start + pos + "authorization:".len();
        let end = safe[value_start..].find("\\r\\n").map(|n| value_start+n).unwrap_or(safe.len());
        safe.replace_range(value_start..end, " ***");
        start = value_start + 4;
    }
    safe = safe.replace("[auth]", "***");
    safe
}

const CONNECT_TIMEOUT: Duration = Duration::from_secs(12);
const MULTI_ADDR_CONNECT_TIMEOUT: Duration = Duration::from_secs(6);
const HANDSHAKE_TIMEOUT: Duration = Duration::from_secs(10);
const DNS_LOOKUP_TIMEOUT: Duration = Duration::from_secs(10);
const INSTANT_SPLIT_GAP: Duration = Duration::from_millis(15);
const DELAY_SPLIT_DURATION: Duration = Duration::from_millis(250);
const PEEK_SECOND_RESPONSE_TIMEOUT: Duration = Duration::from_millis(250);
const MAX_DRAIN_BODY: usize = 256 * 1024;
const MAX_SCAN_BYTES: usize = 128 * 1024;

/// Wraps an `AsyncStream` with already-peeked prefix bytes (e.g. `SSH-` banner) so `russh`
/// receives the complete SSH identification string from byte 0.
struct PrefixedStream {
    prefix: Vec<u8>,
    offset: usize,
    inner: BoxedStream,
}

impl PrefixedStream {
    fn new(prefix: Vec<u8>, inner: BoxedStream) -> BoxedStream {
        if prefix.is_empty() {
            inner
        } else {
            Box::new(Self {
                prefix,
                offset: 0,
                inner,
            })
        }
    }
}

impl AsyncRead for PrefixedStream {
    fn poll_read(
        mut self: Pin<&mut Self>,
        cx: &mut Context<'_>,
        buf: &mut ReadBuf<'_>,
    ) -> Poll<io::Result<()>> {
        if self.offset < self.prefix.len() {
            let rem = &self.prefix[self.offset..];
            let to_copy = rem.len().min(buf.remaining());
            buf.put_slice(&rem[..to_copy]);
            self.offset += to_copy;
            if self.offset >= self.prefix.len() {
                self.prefix.clear();
                self.offset = 0;
            }
            return Poll::Ready(Ok(()));
        }
        Pin::new(&mut *self.inner).poll_read(cx, buf)
    }
}

impl AsyncWrite for PrefixedStream {
    fn poll_write(
        mut self: Pin<&mut Self>,
        cx: &mut Context<'_>,
        buf: &[u8],
    ) -> Poll<io::Result<usize>> {
        Pin::new(&mut *self.inner).poll_write(cx, buf)
    }

    fn poll_flush(mut self: Pin<&mut Self>, cx: &mut Context<'_>) -> Poll<io::Result<()>> {
        Pin::new(&mut *self.inner).poll_flush(cx)
    }

    fn poll_shutdown(mut self: Pin<&mut Self>, cx: &mut Context<'_>) -> Poll<io::Result<()>> {
        Pin::new(&mut *self.inner).poll_shutdown(cx)
    }
}


const DEFERRED_WRITE_LIMIT: usize = 64 * 1024;
const DEFERRED_READ_CHUNK: usize = 8192;

/// Buffers russh's initial client identification until a server banner arrives
/// or the hold timer expires. The timer is polled by every read/write/flush path.
pub(crate) struct DeferredFirstWrite {
    inner: BoxedStream,
    pending_write: Vec<u8>,
    write_offset: usize,
    pending_read: Vec<u8>,
    read_offset: usize,
    hold: Pin<Box<Sleep>>,
    released: bool,
}

impl DeferredFirstWrite {
    pub(crate) fn new(inner: BoxedStream, hold: Duration) -> Self {
        Self {
            inner,
            pending_write: Vec::with_capacity(128),
            write_offset: 0,
            pending_read: Vec::with_capacity(256),
            read_offset: 0,
            hold: Box::pin(sleep(hold)),
            released: false,
        }
    }

    fn poll_hold(&mut self, cx: &mut Context<'_>) {
        if !self.released && self.hold.as_mut().poll(cx).is_ready() {
            self.released = true;
        }
    }

    fn poll_drain_write(&mut self, cx: &mut Context<'_>) -> Poll<io::Result<()>> {
        while self.write_offset < self.pending_write.len() {
            match Pin::new(&mut *self.inner)
                .poll_write(cx, &self.pending_write[self.write_offset..])
            {
                Poll::Ready(Ok(0)) => {
                    return Poll::Ready(Err(io::Error::new(
                        io::ErrorKind::WriteZero,
                        "deferred SSH identification write returned zero",
                    )));
                }
                Poll::Ready(Ok(written)) => self.write_offset += written,
                Poll::Ready(Err(error)) => return Poll::Ready(Err(error)),
                Poll::Pending => return Poll::Pending,
            }
        }

        if !self.pending_write.is_empty() {
            match Pin::new(&mut *self.inner).poll_flush(cx) {
                Poll::Ready(Ok(())) => {
                    self.pending_write.clear();
                    self.write_offset = 0;
                    Poll::Ready(Ok(()))
                }
                Poll::Ready(Err(error)) => Poll::Ready(Err(error)),
                Poll::Pending => Poll::Pending,
            }
        } else {
            Poll::Ready(Ok(()))
        }
    }

    fn copy_pending_read(&mut self, buf: &mut ReadBuf<'_>) -> bool {
        if self.read_offset >= self.pending_read.len() {
            return false;
        }
        let count = (self.pending_read.len() - self.read_offset).min(buf.remaining());
        buf.put_slice(&self.pending_read[self.read_offset..self.read_offset + count]);
        self.read_offset += count;
        if self.read_offset == self.pending_read.len() {
            self.pending_read.clear();
            self.read_offset = 0;
        }
        true
    }
}

impl AsyncRead for DeferredFirstWrite {
    fn poll_read(
        mut self: Pin<&mut Self>,
        cx: &mut Context<'_>,
        buf: &mut ReadBuf<'_>,
    ) -> Poll<io::Result<()>> {
        let this = self.as_mut().get_mut();
        if buf.remaining() == 0 {
            return Poll::Ready(Ok(()));
        }

        this.poll_hold(cx);
        if this.released {
            match this.poll_drain_write(cx) {
                Poll::Ready(Ok(())) => {}
                Poll::Ready(Err(error)) => return Poll::Ready(Err(error)),
                Poll::Pending => return Poll::Pending,
            }
        }

        if this.copy_pending_read(buf) {
            return Poll::Ready(Ok(()));
        }

        let mut scratch = [0u8; DEFERRED_READ_CHUNK];
        let mut read_buf = ReadBuf::new(&mut scratch);
        match Pin::new(&mut *this.inner).poll_read(cx, &mut read_buf) {
            Poll::Ready(Ok(())) => {
                let received = read_buf.filled();
                if received.is_empty() {
                    return Poll::Ready(Ok(()));
                }

                // A real or PrefixedStream-peeked server banner releases the client ID.
                this.pending_read.extend_from_slice(received);
                this.released = true;
                match this.poll_drain_write(cx) {
                    Poll::Ready(Ok(())) => {}
                    Poll::Ready(Err(error)) => return Poll::Ready(Err(error)),
                    Poll::Pending => return Poll::Pending,
                }
                let _ = this.copy_pending_read(buf);
                Poll::Ready(Ok(()))
            }
            Poll::Ready(Err(error)) => Poll::Ready(Err(error)),
            Poll::Pending => Poll::Pending,
        }
    }
}

impl AsyncWrite for DeferredFirstWrite {
    fn poll_write(
        mut self: Pin<&mut Self>,
        cx: &mut Context<'_>,
        data: &[u8],
    ) -> Poll<io::Result<usize>> {
        let this = self.as_mut().get_mut();
        if data.is_empty() {
            return Poll::Ready(Ok(0));
        }

        this.poll_hold(cx);
        if !this.released {
            if this.pending_write.len().saturating_add(data.len()) > DEFERRED_WRITE_LIMIT {
                return Poll::Ready(Err(io::Error::new(
                    io::ErrorKind::InvalidData,
                    "deferred SSH write buffer exceeded 64KB",
                )));
            }
            this.pending_write.extend_from_slice(data);
            return Poll::Ready(Ok(data.len()));
        }

        match this.poll_drain_write(cx) {
            Poll::Ready(Ok(())) => Pin::new(&mut *this.inner).poll_write(cx, data),
            Poll::Ready(Err(error)) => Poll::Ready(Err(error)),
            Poll::Pending => Poll::Pending,
        }
    }

    fn poll_flush(
        mut self: Pin<&mut Self>,
        cx: &mut Context<'_>,
    ) -> Poll<io::Result<()>> {
        let this = self.as_mut().get_mut();
        this.poll_hold(cx);
        if !this.released {
            // Register the timer waker, but never block russh's initial write/flush.
            return Poll::Ready(Ok(()));
        }
        match this.poll_drain_write(cx) {
            Poll::Ready(Ok(())) => Pin::new(&mut *this.inner).poll_flush(cx),
            Poll::Ready(Err(error)) => Poll::Ready(Err(error)),
            Poll::Pending => Poll::Pending,
        }
    }

    fn poll_shutdown(
        mut self: Pin<&mut Self>,
        cx: &mut Context<'_>,
    ) -> Poll<io::Result<()>> {
        let this = self.as_mut().get_mut();
        this.released = true;
        match this.poll_drain_write(cx) {
            Poll::Ready(Ok(())) => match Pin::new(&mut *this.inner).poll_flush(cx) {
                Poll::Ready(Ok(())) => Pin::new(&mut *this.inner).poll_shutdown(cx),
                Poll::Ready(Err(error)) => Poll::Ready(Err(error)),
                Poll::Pending => Poll::Pending,
            },
            Poll::Ready(Err(error)) => Poll::Ready(Err(error)),
            Poll::Pending => Poll::Pending,
        }
    }
}


pub async fn open_transport(
    cfg: &SshBridgeConfig,
    protector: &SocketProtector,
) -> io::Result<BoxedStream> {
    if let Ok(mut status) = LAST_HTTP_STATUS.lock() {
        status.clear();
    }
    let mode = cfg.transport_mode.trim().to_ascii_lowercase();
    let proxy = cfg.parsed_proxy();

    if matches!(mode.as_str(), "ws" | "ssl_ws") && proxy.is_some() {
        return Err(io::Error::new(io::ErrorKind::InvalidInput, "WebSocket transport cannot use the HTTP proxy field; use SSH + Payload + Proxy mode"));
    }

    if mode == "proxy" && proxy.is_none() {
        return Err(io::Error::new(
            io::ErrorKind::InvalidInput,
            "Remote proxy (host:port) is required for SSH + Payload + Proxy mode",
        ));
    }

    let (dial_host, dial_port) = match (&mode[..], &proxy) {
        ("direct" | "", _) => (cfg.host.as_str(), cfg.port),
        (_, Some(p)) => (p.host.as_str(), p.port),
        (_, None) => (cfg.host.as_str(), cfg.port),
    };

    emit(LogLevel::Info, "Connecting to server");
    let tcp_started = Instant::now();
    let tcp = connect_protected_tcp(dial_host, dial_port, cfg.enhanced, protector).await?;
    if let Ok(peer) = tcp.peer_addr() {
        emit(LogLevel::Debug, format!("Resolved {dial_host} -> {}", peer.ip()));
    }
    emit(LogLevel::Info, format!("TCP connected ({} ms)", tcp_started.elapsed().as_millis()));
    if let Ok(mut d) = TRANSPORT_DIAGNOSTICS.lock() {
        d.t_tcp = Some(d.started.map(|started| started.elapsed().as_millis()).unwrap_or_else(|| tcp_started.elapsed().as_millis()));
    }

    match mode.as_str() {
        "direct" | "" => Ok(Box::new(tcp)),
        "payload" | "proxy" | "v2ray_payload" => {
            let stream: BoxedStream = Box::new(tcp);
            send_http_payload(stream, cfg, proxy.as_ref()).await
        }
        "ws" => {
            let stream: BoxedStream = Box::new(tcp);
            send_ws_upgrade(stream, cfg).await
        }
        "ssl" => {
            let sni = cfg.effective_sni();
            let tls = wrap_tls(tcp, &sni).await.map_err(|error| {
                emit(LogLevel::Debug, format!("TLS handshake failed (SNI {sni}): {error}"));
                io::Error::new(error.kind(), "TLS handshake failed")
            })?;
            Ok(Box::new(tls))
        }
        "ssl_payload" | "v2ray_ssl_payload" => {
            let sni = cfg.effective_sni();
            let tls = wrap_tls(tcp, &sni).await.map_err(|error| {
                emit(LogLevel::Debug, format!("TLS handshake failed (SNI {sni}): {error}"));
                io::Error::new(error.kind(), "TLS handshake failed")
            })?;
            let stream: BoxedStream = Box::new(tls);
            send_http_payload(stream, cfg, proxy.as_ref()).await
        }
        "ssl_ws" => {
            let sni = cfg.effective_sni();
            let tls = wrap_tls(tcp, &sni).await.map_err(|error| {
                emit(LogLevel::Error, "TLS handshake failed");
                emit(LogLevel::Debug, format!("TLS handshake failed (SNI {sni}): {error}"));
                error
            })?;
            let stream: BoxedStream = Box::new(tls);
            send_ws_upgrade(stream, cfg).await
        }
        other => Err(io::Error::new(
            io::ErrorKind::InvalidInput,
            format!("unsupported ssh transport mode: {other}"),
        )),
    }
}

async fn connect_protected_tcp(
    host: &str,
    port: u16,
    enhanced: bool,
    protector: &SocketProtector,
) -> io::Result<TcpStream> {
    let resolved = match timeout(DNS_LOOKUP_TIMEOUT, lookup_host((host, port))).await {
        Ok(Ok(addresses)) => addresses,
        Ok(Err(error)) => {
            emit(LogLevel::Debug, format!("DNS lookup failed for {host}:{port}: {error}"));
            return Err(io::Error::new(error.kind(), "DNS lookup failed"));
        }
        Err(_) => {
            emit(LogLevel::Debug, format!("DNS lookup timed out for {host}:{port}"));
            return Err(io::Error::new(io::ErrorKind::TimedOut, "DNS lookup failed"));
        }
    };
    let mut addrs: Vec<SocketAddr> = Vec::new();
    for addr in resolved {
        if !addrs.contains(&addr) {
            addrs.push(addr);
        }
    }
    if addrs.is_empty() {
        emit(LogLevel::Debug, format!("DNS returned no address for {host}:{port}"));
        return Err(io::Error::new(io::ErrorKind::AddrNotAvailable, "DNS lookup failed"));
    }

    // Prioritize IPv4 before IPv6 so 5G/dual-stack networks with blackholed IPv6
    // routes don't stall for 12s before falling back to IPv4.
    addrs.sort_by_key(|a| if a.is_ipv4() { 0u8 } else { 1u8 });
    addrs.truncate(4);

    let per_addr_timeout = if addrs.len() > 1 {
        MULTI_ADDR_CONNECT_TIMEOUT
    } else {
        CONNECT_TIMEOUT
    };

    let mut last_err: Option<io::Error> = None;
    for addr in addrs {
        match connect_single_addr(host, port, addr, enhanced, per_addr_timeout, protector).await {
            Ok(tcp) => return Ok(tcp),
            Err(err) if err.kind() == io::ErrorKind::PermissionDenied => return Err(err),
            Err(err) => {
                emit(LogLevel::Debug, format!("TCP connect to {host}:{port} ({addr}) failed: {err}"));
                last_err = Some(err);
            }
        }
    }

    let error = last_err.unwrap_or_else(|| {
        io::Error::new(io::ErrorKind::TimedOut, "TCP connection timed out")
    });
    let kind = tcp_error_label(error.kind());
    emit(LogLevel::Debug, format!("TCP connection to {host}:{port} failed ({kind}): {error}"));
    Err(error)
}

async fn connect_single_addr(
    host: &str,
    port: u16,
    addr: SocketAddr,
    enhanced: bool,
    wait_timeout: Duration,
    protector: &SocketProtector,
) -> io::Result<TcpStream> {
    let domain = match addr {
        SocketAddr::V4(_) => Domain::IPV4,
        SocketAddr::V6(_) => Domain::IPV6,
    };

    let sock = Socket::new(domain, Type::STREAM, Some(Protocol::TCP))?;
    sock.set_nodelay(true)?;
    sock.set_keepalive(true)?;
    if enhanced {
        let _ = sock.set_recv_buffer_size(256 * 1024);
        let _ = sock.set_send_buffer_size(256 * 1024);
    }
    sock.set_nonblocking(true)?;

    if !protector(sock.as_raw_fd()) {
        return Err(io::Error::new(
            io::ErrorKind::PermissionDenied,
            "VpnService.protect(fd) rejected SSH socket",
        ));
    }

    let target_label = if host == addr.ip().to_string() {
        format!("{addr}")
    } else {
        format!("{host}:{port} -> {addr}")
    };

    match sock.connect(&addr.into()) {
        Ok(()) => {}
        Err(err) if err.raw_os_error() == Some(libc_einprogress()) => {}
        Err(err) => {
            return Err(io::Error::new(
                err.kind(),
                format!("TCP connect error ({target_label}): {err}"),
            ));
        }
    }

    let std_stream: std::net::TcpStream = sock.into();
    let tcp = TcpStream::from_std(std_stream)?;
    timeout(wait_timeout, tcp.writable())
        .await
        .map_err(|_| {
            io::Error::new(
                io::ErrorKind::TimedOut,
                format!("TCP connect timed out ({target_label})"),
            )
        })??;

    if let Some(err) = tcp.take_error()? {
        return Err(io::Error::new(
            err.kind(),
            format!("TCP connect failed ({target_label}): {err}"),
        ));
    }
    tcp.set_nodelay(true)?;
    Ok(tcp)
}

#[cfg(unix)]
fn libc_einprogress() -> i32 {
    115 // EINPROGRESS on Linux/Android
}

#[cfg(not(unix))]
fn libc_einprogress() -> i32 {
    10035
}

async fn wrap_tls(
    tcp: TcpStream,
    sni: &str,
) -> io::Result<tokio_rustls::client::TlsStream<TcpStream>> {
    let provider = Arc::new(rustls::crypto::ring::default_provider());
    let root_store = RootCertStore::from_iter(webpki_roots::TLS_SERVER_ROOTS.iter().cloned());
    let tls_cfg = ClientConfig::builder_with_provider(provider)
        .with_safe_default_protocol_versions()
        .map_err(|e| io::Error::new(io::ErrorKind::Other, e.to_string()))?
        .with_root_certificates(root_store)
        .with_no_client_auth();

    let server_name = ServerName::try_from(sni.to_string())
        .map_err(|_| io::Error::new(io::ErrorKind::InvalidInput, format!("invalid SNI: {sni}")))?;

    let connector = TlsConnector::from(Arc::new(tls_cfg));
    timeout(HANDSHAKE_TIMEOUT, connector.connect(server_name, tcp))
        .await
        .map_err(|_| io::Error::new(io::ErrorKind::TimedOut, "TLS handshake timed out"))?
}

enum PayloadStep {
    Write(String),
    Delay(Duration),
}

async fn send_http_payload(
    mut stream: BoxedStream,
    cfg: &SshBridgeConfig,
    proxy: Option<&ParsedProxy>,
) -> io::Result<BoxedStream> {
    let steps = render_payload_steps(&cfg.payload, cfg, proxy);
    let payload_preview = steps.iter().filter_map(|step| match step {
        PayloadStep::Write(chunk) => Some(chunk.as_str()),
        PayloadStep::Delay(_) => None,
    }).collect::<String>();
    emit(LogLevel::Info, format!("Sending payload ({} bytes)", payload_preview.as_bytes().len()));
    let mut safe_preview = safe_payload_for_diagnostics(&payload_preview);
    if !cfg.password.is_empty() {
        safe_preview = safe_preview.replace(&cfg.password, "***");
    }
    emit(LogLevel::Debug, format!("Payload: {}", escaped_diagnostic(safe_preview.as_bytes(), 2000)));
    let mut sent_diag = String::new();
    let mut http_blocks = 0usize;
    let mut first_req_is_head = false;
    let mut saw_first_write = false;

    let mut counted_blocks = 0usize;
    for step in &steps {
        if let PayloadStep::Write(chunk) = step {
            let trimmed = chunk.trim_start();
            // Do not count trailing fake HTTP response lines (e.g. `[split]HTTP/69[crlf][crlf]`)
            let is_fake_status = counted_blocks > 0
                && trimmed
                    .get(..5)
                    .is_some_and(|p| p.eq_ignore_ascii_case("HTTP/"));
            if is_fake_status {
                continue;
            }
            if !saw_first_write && !trimmed.is_empty() {
                saw_first_write = true;
                first_req_is_head = trimmed
                    .get(..5)
                    .is_some_and(|p| p.eq_ignore_ascii_case("HEAD "));
            }
            let blocks = chunk.matches("\r\n\r\n").count();
            http_blocks += blocks;
            counted_blocks += blocks;
        }
    }
    let expected_responses = http_blocks.clamp(1, 4);

    let mut completed_blocks = 0usize;
    let mut prev_was_write = false;

    for step in steps {
        match step {
            PayloadStep::Write(chunk) => {
                if chunk.is_empty() {
                    continue;
                }
                // Skip trailing dummy HTTP response lines placed after `[split]` in HTTP Custom /
                // 1FTunnel templates (e.g. `[split]HTTP/enhanced 200 Ok[crlf]` or `[split]HTTP/69[crlf][crlf]`)
                // so they never leak into the upgraded SSH or V2Ray HTTPUpgrade stream.
                let trimmed = chunk.trim_start();
                let is_trailing_fake_status = completed_blocks > 0
                    && trimmed
                        .get(..5)
                        .is_some_and(|p| p.eq_ignore_ascii_case("HTTP/"));
                if is_trailing_fake_status {
                    log::info!("Skipping trailing fake HTTP status line after [split]");
                    continue;
                }

                if prev_was_write {
                    sleep(INSTANT_SPLIT_GAP).await;
                }
                if !sent_diag.is_empty() && !sent_diag.ends_with("<DSPLIT>") { sent_diag.push_str("<SPLIT>"); }
                sent_diag.push_str(&chunk.replace("\r", "\\r").replace("\n", "\\n"));
                stream.write_all(chunk.as_bytes()).await?;
                stream.flush().await?;
                completed_blocks += chunk.matches("\r\n\r\n").count();
                prev_was_write = true;
            }
            PayloadStep::Delay(dur) => {
                if !sent_diag.is_empty() { sent_diag.push_str("<DSPLIT>"); }
                sleep(dur).await;
                prev_was_write = false;
            }
        }
    }
    if let Ok(mut d) = TRANSPORT_DIAGNOSTICS.lock() {
        d.sent = escaped_diagnostic(safe_payload_for_diagnostics(&sent_diag).as_bytes(), 500);
        d.payload_written_at = Some(Instant::now());
    }
    consume_http_responses(stream, expected_responses, first_req_is_head).await
}

async fn send_ws_upgrade(
    mut stream: BoxedStream,
    cfg: &SshBridgeConfig,
) -> io::Result<BoxedStream> {
    if !cfg.payload.trim().is_empty() {
        return Err(io::Error::new(
            io::ErrorKind::InvalidInput,
            "Custom payload is not used by WebSocket mode; configure WebSocket Host and Path",
        ));
    }

    let mut key_bytes = [0u8; 16];
    ring::rand::SystemRandom::new()
        .fill(&mut key_bytes)
        .map_err(|_| io::Error::new(io::ErrorKind::Other, "failed to generate WebSocket key"))?;
    let key = base64::engine::general_purpose::STANDARD.encode(key_bytes);
    let path = if cfg.ws_path.starts_with('/') {
        cfg.ws_path.as_str()
    } else {
        "/"
    };
    let host = cfg.effective_ws_host();
    let req = format!(
        "GET {path} HTTP/1.1\r\nHost: {host}\r\nUpgrade: websocket\r\nConnection: Upgrade\r\nSec-WebSocket-Key: {key}\r\nSec-WebSocket-Version: 13\r\n\r\n"
    );
    stream.write_all(req.as_bytes()).await?;
    stream.flush().await?;

    let mut accept_input = key.into_bytes();
    accept_input.extend_from_slice(b"258EAFA5-E914-47DA-95CA-C5AB0DC85B11");
    let digest = ring::digest::digest(&ring::digest::SHA1_FOR_LEGACY_USE_ONLY, &accept_input);
    let expected_accept = base64::engine::general_purpose::STANDARD.encode(digest.as_ref());
    let stream = consume_websocket_response(stream, &expected_accept).await?;
    wrap_websocket_stream(stream).await
}

async fn consume_websocket_response(
    mut stream: BoxedStream,
    expected_accept: &str,
) -> io::Result<BoxedStream> {
    let mut response = Vec::with_capacity(1024);
    let mut byte = [0u8; 1];
    timeout(HANDSHAKE_TIMEOUT, async {
        loop {
            let read = stream.read(&mut byte).await?;
            if read == 0 {
                return Err(io::Error::new(io::ErrorKind::UnexpectedEof, "WebSocket server closed during upgrade"));
            }
            response.push(byte[0]);
            if response.len() > 16 * 1024 {
                return Err(io::Error::new(io::ErrorKind::InvalidData, "WebSocket response headers too large"));
            }
            if response.ends_with(b"\r\n\r\n") {
                return Ok::<(), io::Error>(());
            }
        }
    })
    .await
    .map_err(|_| io::Error::new(io::ErrorKind::TimedOut, "WebSocket upgrade timed out"))??;

    let headers = String::from_utf8_lossy(&response);
    let status_line = headers.lines().next().unwrap_or_default();
    let status = status_line.split_whitespace().nth(1).unwrap_or_default();
    if status != "101" {
        return Err(io::Error::new(io::ErrorKind::ConnectionAborted, format!("WebSocket upgrade rejected: {status_line}")));
    }

    let mut upgrade_ok = false;
    let mut connection_ok = false;
    let mut accept_value = None;
    for line in headers.lines().skip(1) {
        let Some((name, value)) = line.split_once(':') else { continue; };
        match name.trim().to_ascii_lowercase().as_str() {
            "upgrade" => upgrade_ok = value.trim().eq_ignore_ascii_case("websocket"),
            "connection" => {
                connection_ok = value
                    .split(',')
                    .any(|token| token.trim().eq_ignore_ascii_case("upgrade"));
            }
            "sec-websocket-accept" => accept_value = Some(value.trim().to_string()),
            _ => {}
        }
    }

    if !upgrade_ok || !connection_ok || accept_value.as_deref() != Some(expected_accept) {
        return Err(io::Error::new(io::ErrorKind::InvalidData, "Invalid WebSocket upgrade response"));
    }
    if let Ok(mut status) = LAST_HTTP_STATUS.lock() {
        *status = status_line.to_string();
    }
    Ok(stream)
}

async fn wrap_websocket_stream(stream: BoxedStream) -> io::Result<BoxedStream> {
    let mut websocket = WebSocketStream::from_raw_socket(stream, Role::Client, None).await;
    let (app_stream, bridge_stream) = tokio::io::duplex(64 * 1024);
    let (mut bridge_reader, mut bridge_writer) = tokio::io::split(bridge_stream);

    tokio::spawn(async move {
        let mut buffer = vec![0u8; 16 * 1024];
        loop {
            tokio::select! {
                incoming = websocket.next() => {
                    match incoming {
                        Some(Ok(Message::Binary(data))) => {
                            if bridge_writer.write_all(data.as_ref()).await.is_err() { break; }
                        }
                        Some(Ok(Message::Ping(data))) => {
                            if websocket.send(Message::Pong(data)).await.is_err() { break; }
                        }
                        Some(Ok(Message::Close(_))) => {
                            let _ = websocket.close(None).await;
                            break;
                        }
                        Some(Ok(_)) => {}
                        Some(Err(_)) | None => break,
                    }
                }
                read = bridge_reader.read(&mut buffer) => {
                    match read {
                        Ok(0) => {
                            let _ = websocket.close(None).await;
                            break;
                        }
                        Ok(count) => {
                            if websocket.send(Message::Binary(buffer[..count].to_vec().into())).await.is_err() { break; }
                        }
                        Err(_) => break,
                    }
                }
            }
        }
    });

    Ok(Box::new(app_stream))
}

fn inject_v2ray_upgrade_path(expanded: String, path: &str) -> String {
    if path.is_empty() || path == "/" || expanded.contains(path) {
        return expanded;
    }
    let parts: Vec<&str> = expanded.split("\r\n\r\n").collect();
    if parts.len() <= 1 {
        return expanded;
    }
    let mut out = Vec::with_capacity(parts.len());
    for part in parts {
        if part.to_ascii_lowercase().contains("upgrade:") {
            if let Some((first_line, rest)) = part.split_once("\r\n") {
                if first_line.contains(" / ") {
                    let patched = first_line.replacen(" / ", &format!(" {path} "), 1);
                    out.push(format!("{patched}\r\n{rest}"));
                    continue;
                }
            }
        }
        out.push(part.to_string());
    }
    out.join("\r\n\r\n")
}

fn render_payload_steps(
    template: &str,
    cfg: &SshBridgeConfig,
    proxy: Option<&ParsedProxy>,
) -> Vec<PayloadStep> {
    let is_v2ray = cfg.transport_mode.trim().to_ascii_lowercase().starts_with("v2ray_");
    let effective_host = if is_v2ray {
        cfg.effective_ws_host()
    } else {
        cfg.host.clone()
    };
    let effective_path = if cfg.ws_path.trim().starts_with('/') {
        cfg.ws_path.trim().to_string()
    } else if !cfg.ws_path.trim().is_empty() {
        format!("/{}", cfg.ws_path.trim())
    } else {
        "/".to_string()
    };
    let host_port = format!("{}:{}", effective_host, cfg.port);
    let auth_header = proxy
        .and_then(|p| p.auth.as_deref())
        .filter(|a| !a.trim().is_empty())
        .map(|creds| {
            let encoded = base64::engine::general_purpose::STANDARD.encode(creds.as_bytes());
            format!("Proxy-Authorization: Basic {encoded}")
        })
        .unwrap_or_default();

    let base = if template.trim().is_empty() {
        if proxy.is_some() || cfg.transport_mode.eq_ignore_ascii_case("proxy") {
            if auth_header.is_empty() {
                format!("CONNECT {host_port} HTTP/1.1[crlf]Host: {host_port}[crlf][crlf]")
            } else {
                format!("CONNECT {host_port} HTTP/1.1[crlf]Host: {host_port}[crlf][auth][crlf][crlf]")
            }
        } else {
            format!(
                "GET {effective_path} HTTP/1.1[crlf]Host: {}[crlf]Upgrade: websocket[crlf]Connection: Upgrade[crlf][crlf]",
                cfg.effective_ws_host()
            )
        }
    } else {
        template.to_string()
    };

    const INSTANT_SPLIT: &str = "\u{0000}SPLIT\u{0000}";
    const DELAY_SPLIT: &str = "\u{0000}DSPLIT\u{0000}";

    let expanded = base
        .replace("[instant_split]", INSTANT_SPLIT)
        .replace("[splitNoDelay]", INSTANT_SPLIT)
        .replace("[split]", INSTANT_SPLIT)
        .replace("[delay_split]", DELAY_SPLIT)
        .replace("[splitDelay]", DELAY_SPLIT)
        .replace("[crlf]", "\r\n")
        .replace("[lfcr]", "\n\r")
        .replace("[lf]", "\n")
        .replace("[cr]", "\r")
        .replace("[netData]", &format!("CONNECT {host_port} HTTP/1.1"))
        .replace("[real_raw]", &format!("CONNECT {host_port} HTTP/1.1\r\n\r\n"))
        .replace("[raw]", &format!("CONNECT {host_port} HTTP/1.1\r\n\r\n"))
        .replace("[method]", "CONNECT")
        .replace("[host_port]", &host_port)
        .replace("[ssh]", &host_port)
        .replace("[host]", &effective_host)
        .replace("[port]", &cfg.port.to_string())
        .replace("[path]", &effective_path)
        .replace("[ws_host]", &cfg.effective_ws_host())
        .replace("[sni]", &cfg.effective_sni())
        .replace("[protocol]", "HTTP/1.1")
        .replace("[ua]", "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36")
        .replace("[auth]", &auth_header);

    let expanded = if is_v2ray {
        inject_v2ray_upgrade_path(expanded, &effective_path)
    } else {
        expanded
    };

    let mut steps = Vec::new();
    for (d_idx, delay_part) in expanded.split(DELAY_SPLIT).enumerate() {
        if d_idx > 0 {
            steps.push(PayloadStep::Delay(DELAY_SPLIT_DURATION));
        }
        for split_part in delay_part.split(INSTANT_SPLIT) {
            if !split_part.is_empty() {
                steps.push(PayloadStep::Write(split_part.to_string()));
            }
        }
    }
    steps
}


pub(crate) async fn diagnostic_eager_probe(
    cfg: &SshBridgeConfig,
    protector: &SocketProtector,
) -> String {
    let started = Instant::now();
    let result = timeout(Duration::from_secs(3), async {
        let mut stream = open_transport(cfg, protector).await?;
        stream.write_all(b"SSH-2.0-RustRayProbe\r\n").await?;
        stream.flush().await?;
        let mut line = Vec::new();
        let mut byte = [0u8; 1];
        loop {
            match stream.read(&mut byte).await {
                Ok(0) => return Ok::<String, io::Error>(format!("none,{}ms,close", started.elapsed().as_millis())),
                Ok(_) => {
                    line.push(byte[0]);
                    if line.ends_with(b"\n") {
                        let text = String::from_utf8_lossy(&line).trim().to_string();
                        if text.starts_with("SSH-") {
                            let _ = stream.shutdown().await;
                            return Ok(format!("{},{}ms", sanitize_probe_text(&text), started.elapsed().as_millis()));
                        }
                        line.clear();
                    }
                    if line.len() > 512 { line.clear(); }
                }
                Err(e) => return Err(e),
            }
        }
    }).await;
    match result {
        Ok(Ok(value)) => value,
        Ok(Err(error)) => format!("none,{}ms,{}", started.elapsed().as_millis(), sanitize_probe_text(&error.to_string())),
        Err(_) => format!("none,{}ms,open", started.elapsed().as_millis()),
    }
}

pub(crate) async fn diagnostic_pipe_probe(
    cfg: &SshBridgeConfig,
    protector: &SocketProtector,
) -> String {
    let started = Instant::now();
    let status_seen = Arc::new(std::sync::Mutex::new("none".to_string()));
    let status_capture = Arc::clone(&status_seen);
    let result = timeout(Duration::from_secs(3), async {
        let mode = cfg.transport_mode.trim().to_ascii_lowercase();
        let proxy = cfg.parsed_proxy();
        let (dial_host, dial_port) = match (&mode[..], &proxy) {
            ("direct" | "", _) => (cfg.host.as_str(), cfg.port),
            (_, Some(p)) => (p.host.as_str(), p.port),
            (_, None) => (cfg.host.as_str(), cfg.port),
        };
        let tcp = connect_protected_tcp(dial_host, dial_port, cfg.enhanced, protector).await?;
        let mut stream: BoxedStream = Box::new(tcp);
        let steps = render_payload_steps(&cfg.payload, cfg, proxy.as_ref());
        let mut payload = Vec::new();
        let mut response_blocks = 0usize;
        for step in steps {
            if let PayloadStep::Write(chunk) = step {
                let trimmed = chunk.trim_start();
                if response_blocks > 0 && trimmed.get(..5).is_some_and(|p| p.eq_ignore_ascii_case("HTTP/")) {
                    continue;
                }
                response_blocks += chunk.matches("\r\n\r\n").count();
                payload.extend_from_slice(chunk.as_bytes());
            }
        }
        payload.extend_from_slice(b"SSH-2.0-RustRayProbe\r\n");
        stream.write_all(&payload).await?;
        stream.flush().await?;

        let mut received = Vec::new();
        let mut byte = [0u8; 1];
        let mut status = "none".to_string();
        let mut headers_skipped = 0usize;
        loop {
            match stream.read(&mut byte).await? {
                0 => return Ok::<String, io::Error>(format!("status={status},server=none,{}ms,close", started.elapsed().as_millis())),
                _ => received.push(byte[0]),
            }
            if received.len() > 16384 { received.drain(..8192); }
            while let Some(end) = find_header_end(&received) {
                let block = received.drain(..end).collect::<Vec<_>>();
                let text = String::from_utf8_lossy(&block);
                if headers_skipped == 0 {
                    status = text.lines().next().unwrap_or("none").trim().to_string();
                    if let Ok(mut seen) = status_capture.lock() { *seen = status.clone(); }
                }
                headers_skipped += 1;
            }
            if headers_skipped > 0 {
                if let Some(pos) = find_subslice(&received, b"SSH-") {
                    let tail = &received[pos..];
                    if let Some(nl) = tail.iter().position(|b| *b == b'\n') {
                        let ident = String::from_utf8_lossy(&tail[..nl]).trim().to_string();
                        if ident.starts_with("SSH-") {
                            let _ = stream.shutdown().await;
                            return Ok(format!("status={},server={},{}ms", sanitize_probe_text(&status), sanitize_probe_text(&ident), started.elapsed().as_millis()));
                        }
                    }
                }
            }
        }
    }).await;
    match result {
        Ok(Ok(value)) => value,
        Ok(Err(error)) => {
            let status = status_seen.lock().map(|s| s.clone()).unwrap_or_else(|_| "none".to_string());
            format!("status={},server=none,{}ms,{}", sanitize_probe_text(&status), started.elapsed().as_millis(), sanitize_probe_text(&error.to_string()))
        },
        Err(_) => {
            let status = status_seen.lock().map(|s| s.clone()).unwrap_or_else(|_| "none".to_string());
            format!("status={},server=none,{}ms,open", sanitize_probe_text(&status), started.elapsed().as_millis())
        },
    }
}

fn sanitize_probe_text(value: &str) -> String {
    value.chars().map(|c| if c.is_control() || c == ';' { ' ' } else { c }).collect()
}

fn find_header_end(bytes: &[u8]) -> Option<usize> {
    bytes.windows(4).position(|w| w == b"\r\n\r\n").map(|p| p + 4)
}

fn find_subslice(haystack: &[u8], needle: &[u8]) -> Option<usize> {
    haystack.windows(needle.len()).position(|w| w == needle)
}

fn tcp_error_label(kind: io::ErrorKind) -> &'static str {
    match kind {
        io::ErrorKind::TimedOut => "timeout",
        io::ErrorKind::ConnectionRefused => "refused",
        _ => "failed",
    }
}

#[cfg(test)]
mod friendly_error_tests {
    use super::*;

    #[test]
    fn tcp_errors_map_to_short_labels() {
        assert_eq!(tcp_error_label(io::ErrorKind::TimedOut), "timeout");
        assert_eq!(tcp_error_label(io::ErrorKind::ConnectionRefused), "refused");
        assert_eq!(tcp_error_label(io::ErrorKind::Other), "failed");
    }
}

/// HTTP Custom-style response handler:
/// - Immediately hands off to SSH on `101 Switching Protocols` (protocol upgraded).
/// - Handles stacked HTTP responses (`200`, `400`, `302`, `101`) including `Transfer-Encoding: chunked`
///   and `Content-Length` bodies emitted by CDN/proxy responses before the real `101`/`SSH-` stream.
/// - Never stalls trying to drain bodies on `HEAD` responses or `200` tunnel handoffs.
/// - Scans forward for `SSH-` or `HTTP/` if a proxy emits custom banner/body text before SSH starts.
/// - Preserves any peeked `SSH-` banner via `PrefixedStream`.
async fn consume_http_responses(
    mut stream: BoxedStream,
    expected_responses: usize,
    first_req_is_head: bool,
) -> io::Result<BoxedStream> {
    let mut responses_seen = 0usize;
    let mut first_byte_seen = false;
    let mut last_status_line = String::new();
    let mut last_code: u16 = 0;

    for attempt in 0..6usize {
        let response_started = Instant::now();
        let mut probe = [0u8; 4];
        let wait_dur = if attempt == 0 || responses_seen < expected_responses {
            HANDSHAKE_TIMEOUT
        } else {
            PEEK_SECOND_RESPONSE_TIMEOUT
        };

        let first_read = match timeout(wait_dur, read_exact_or_partial(&mut stream, &mut probe)).await {
            Ok(Ok(0)) => {
                if last_code == 101 || last_code == 200 {
                    if let Ok(mut d) = TRANSPORT_DIAGNOSTICS.lock() {
                        d.path = if last_code == 101 { "101".to_string() } else { "200+eof".to_string() };
                        d.t_first_byte_to_close_or_open = Some(format!("{}ms,close", d.first_byte_at.map(|t| t.elapsed().as_millis()).unwrap_or(0)));
                    }
                    return Ok(stream);
                }
                return Err(io::Error::new(
                    io::ErrorKind::UnexpectedEof,
                    if last_status_line.is_empty() {
                        "EOF waiting for HTTP proxy/upgrade response".to_string()
                    } else {
                        format!("Proxy closed after: {last_status_line}")
                    },
                ));
            }
            Ok(Ok(n)) => {
                if responses_seen > 0 {
                    if let Ok(mut d) = TRANSPORT_DIAGNOSTICS.lock() { d.bytes_after_headers = d.bytes_after_headers.saturating_add(n); }
                }
                if n > 0 && !first_byte_seen {
                    first_byte_seen = true;
                    if let Ok(mut d) = TRANSPORT_DIAGNOSTICS.lock() {
                        d.first_byte_at = Some(Instant::now());
                        d.t_payload_to_first_byte = d.payload_written_at.map(|t| t.elapsed().as_millis());
                    }
                }
                n
            },
            Ok(Err(e)) => return Err(e),
            Err(_) => {
                if last_code == 101 || last_code == 200 {
                    if let Ok(mut d) = TRANSPORT_DIAGNOSTICS.lock() {
                        d.path = if last_code == 101 { "101".to_string() } else { "200+peek-timeout".to_string() };
                        d.t_first_byte_to_close_or_open = Some(format!("{}ms,open", d.first_byte_at.map(|t| t.elapsed().as_millis()).unwrap_or(0)));
                    }
                    return Ok(stream);
                }
                return Err(io::Error::new(
                    io::ErrorKind::TimedOut,
                    "HTTP proxy/upgrade timed out",
                ));
            }
        };

        if first_read >= 4 && &probe[..4] == b"SSH-" {
            if let Ok(mut d) = TRANSPORT_DIAGNOSTICS.lock() { d.path = "ssh-banner-direct".to_string(); }
            return Ok(PrefixedStream::new(probe[..first_read].to_vec(), stream));
        }

        let header = if first_read >= 4 && &probe[..4] == b"HTTP" {
            read_http_header_remainder(&mut stream, probe[..first_read].to_vec()).await?
        } else {
            // Some CDN/proxy setups emit a chunked/text body before the next HTTP header or SSH banner.
            match scan_for_http_or_ssh(&mut stream, &probe[..first_read]).await? {
                ScanHit::Ssh(prefix) => { if let Ok(mut d) = TRANSPORT_DIAGNOSTICS.lock() { d.path = "scan-ssh".to_string(); } return Ok(PrefixedStream::new(prefix, stream)); },
                ScanHit::Http(prefix) => { if let Ok(mut d) = TRANSPORT_DIAGNOSTICS.lock() { d.path = "scan-http".to_string(); } read_http_header_remainder(&mut stream, prefix).await? },
                ScanHit::None => {
                    if last_code == 101 || last_code == 200 {
                        if let Ok(mut d) = TRANSPORT_DIAGNOSTICS.lock() {
                            d.path = if last_code == 101 { "101".to_string() } else { "200+peek-timeout".to_string() };
                            d.t_first_byte_to_close_or_open = Some(format!("{}ms,open", d.first_byte_at.map(|t| t.elapsed().as_millis()).unwrap_or(0)));
                        }
                        return Ok(stream);
                    }
                    return Err(io::Error::new(
                        io::ErrorKind::ConnectionRefused,
                        if last_status_line.is_empty() {
                            format!(
                                "Unexpected proxy response: {}",
                                String::from_utf8_lossy(&probe[..first_read]).trim()
                            )
                        } else {
                            format!("Proxy/bug rejected: {last_status_line}")
                        },
                    ));
                }
            }
        };

        let (code, status_line, content_len, is_chunked) = parse_http_meta(&header);
        if let Ok(mut d) = TRANSPORT_DIAGNOSTICS.lock() {
            d.response_headers.push(compact_http_response(&header));
            if d.path != "scan-http" { d.path = if code == 101 { "101".to_string() } else if code == 200 { "200".to_string() } else { "error".to_string() }; }
        }
        let response_ms = response_started.elapsed().as_millis();
        emit(LogLevel::Info, format!("Response: {} ({} ms)", status_line, response_ms));
        emit(LogLevel::Debug, format!("Response headers: {}", compact_http_response(&header)));
        responses_seen += 1;
        last_status_line = status_line.clone();
        if let Ok(mut last_status) = LAST_HTTP_STATUS.lock() {
            *last_status = status_line.clone();
        }
        last_code = code;

        // Once 101 Switching Protocols is received, the stream is upgraded to raw SSH/WS tunnel.
        if code == 101 {
            if let Ok(mut d) = TRANSPORT_DIAGNOSTICS.lock() { d.path = "101".to_string(); d.t_first_byte_to_close_or_open = Some(format!("{}ms,open", d.first_byte_at.map(|t| t.elapsed().as_millis()).unwrap_or(0))); }
            return Ok(stream);
        }

        let no_body_allowed = (first_req_is_head && responses_seen == 1) || code == 204 || code == 304;

        if code == 200 {
            if !no_body_allowed && (is_chunked || content_len > 0) && responses_seen < expected_responses {
                drain_http_body_best_effort(&mut stream, content_len, is_chunked).await?;
            }
            continue;
        }

        // Non-101/200 (301, 302, 400, 403, 502): drain any body (chunked or Content-Length)
        // when more responses are expected from pipelined / `[split]` payloads.
        if responses_seen < expected_responses {
            if !no_body_allowed && (is_chunked || content_len > 0) {
                drain_http_body_best_effort(&mut stream, content_len, is_chunked).await?;
            }
            continue;
        }

        return Err(io::Error::new(
            io::ErrorKind::ConnectionRefused,
            format!("Payload rejected: {status_line}"),
        ));
    }

    if last_code == 101 || last_code == 200 {
        if let Ok(mut d) = TRANSPORT_DIAGNOSTICS.lock() {
            d.path = if last_code == 101 { "101".to_string() } else { "200+peek-timeout".to_string() };
            d.t_first_byte_to_close_or_open = Some(format!("{}ms,open", d.first_byte_at.map(|t| t.elapsed().as_millis()).unwrap_or(0)));
        }
        Ok(stream)
    } else {
        Err(io::Error::new(
            io::ErrorKind::ConnectionRefused,
            format!("Proxy/bug rejected: {last_status_line}"),
        ))
    }
}

async fn read_http_header_remainder(
    stream: &mut BoxedStream,
    mut header: Vec<u8>,
) -> io::Result<Vec<u8>> {
    let mut byte = [0u8; 1];
    timeout(HANDSHAKE_TIMEOUT, async {
        while !header.ends_with(b"\r\n\r\n") {
            let n = stream.read(&mut byte).await?;
            if n == 0 {
                return Err(io::Error::new(
                    io::ErrorKind::UnexpectedEof,
                    "EOF while reading HTTP response headers",
                ));
            }
            header.push(byte[0]);
            if header.len() > 8192 {
                return Err(io::Error::new(
                    io::ErrorKind::InvalidData,
                    "HTTP response header exceeded 8KB",
                ));
            }
        }
        Ok(())
    })
    .await
    .map_err(|_| io::Error::new(io::ErrorKind::TimedOut, "HTTP header read timed out"))??;
    Ok(header)
}

fn compact_http_response(header: &[u8]) -> String {
    let text = String::from_utf8_lossy(header);
    let mut lines = text.lines();
    let mut selected = Vec::new();
    if let Some(status) = lines.next() {
        selected.push(status.trim().to_string());
    }
    for line in lines {
        let Some((name, value)) = line.split_once(':') else { continue; };
        let key = name.trim();
        if ["server", "via", "upgrade", "connection", "cf-ray"]
            .iter().any(|allowed| key.eq_ignore_ascii_case(allowed)) {
            selected.push(format!("{}: {}", key, value.trim()));
        }
    }
    escaped_diagnostic(selected.join("\r\n").as_bytes(), 250)
}

fn parse_http_meta(header: &[u8]) -> (u16, String, usize, bool) {
    let header_str = String::from_utf8_lossy(header);
    let status_line = header_str.lines().next().unwrap_or("").trim().to_string();
    let code = status_line
        .split_whitespace()
        .nth(1)
        .and_then(|s| s.parse::<u16>().ok())
        .unwrap_or(0);
    let mut content_len = 0usize;
    let mut is_chunked = false;
    for line in header_str.lines().skip(1) {
        if let Some((k, v)) = line.split_once(':') {
            let key = k.trim();
            let val = v.trim();
            if key.eq_ignore_ascii_case("content-length") {
                if let Ok(n) = val.parse::<usize>() {
                    content_len = n;
                }
            } else if key.eq_ignore_ascii_case("transfer-encoding")
                && val.to_ascii_lowercase().contains("chunked")
            {
                is_chunked = true;
            }
        }
    }
    (code, status_line, content_len, is_chunked)
}

/// Best-effort HTTP body drainer for pipelined payloads:
/// drains chunked or `Content-Length` bodies up to `MAX_DRAIN_BODY`, and stops gracefully on
/// timeout rather than aborting so the next loop can still match `HTTP/` or `SSH-`.
async fn drain_http_body_best_effort(
    stream: &mut BoxedStream,
    content_len: usize,
    is_chunked: bool,
) -> io::Result<()> {
    if is_chunked {
        let mut total_drained = 0usize;
        loop {
            let line = match read_crlf_line(stream, 64).await {
                Ok(l) => l,
                Err(err) if err.kind() == io::ErrorKind::TimedOut => break,
                Err(err) => return Err(err),
            };
            let size_hex = line.split(';').next().unwrap_or("").trim();
            let chunk_size = match usize::from_str_radix(size_hex, 16) {
                Ok(sz) => sz,
                Err(_) => break,
            };
            if chunk_size == 0 {
                let _ = read_crlf_line(stream, 64).await;
                break;
            }
            if total_drained + chunk_size > MAX_DRAIN_BODY {
                break;
            }
            let mut discard = vec![0u8; chunk_size + 2];
            match timeout(Duration::from_secs(3), stream.read_exact(&mut discard)).await {
                Ok(Ok(_)) => total_drained += chunk_size,
                Ok(Err(e)) => return Err(e),
                Err(_) => break,
            }
        }
    } else if content_len > 0 && content_len <= MAX_DRAIN_BODY {
        let mut remaining = content_len;
        let mut buf = [0u8; 4096];
        while remaining > 0 {
            let to_read = remaining.min(buf.len());
            match timeout(Duration::from_secs(3), stream.read(&mut buf[..to_read])).await {
                Ok(Ok(0)) => break,
                Ok(Ok(n)) => remaining -= n,
                Ok(Err(e)) => return Err(e),
                Err(_) => break,
            }
        }
    }
    Ok(())
}

async fn read_crlf_line(stream: &mut BoxedStream, max_len: usize) -> io::Result<String> {
    let mut buf = Vec::with_capacity(32);
    let mut b = [0u8; 1];
    timeout(Duration::from_secs(3), async {
        while buf.len() < max_len {
            let n = stream.read(&mut b).await?;
            if n == 0 {
                break;
            }
            buf.push(b[0]);
            if buf.ends_with(b"\r\n") {
                break;
            }
        }
        Ok::<(), io::Error>(())
    })
    .await
    .map_err(|_| io::Error::new(io::ErrorKind::TimedOut, "Line read timed out"))??;
    Ok(String::from_utf8_lossy(&buf).trim().to_string())
}

enum ScanHit {
    Ssh(Vec<u8>),
    Http(Vec<u8>),
    None,
}

async fn scan_for_http_or_ssh(stream: &mut BoxedStream, initial: &[u8]) -> io::Result<ScanHit> {
    let mut ring: Vec<u8> = initial.to_vec();
    let mut b = [0u8; 1];
    let mut scanned = initial.len();
    while scanned < MAX_SCAN_BYTES {
        if ring.ends_with(b"SSH-") {
            return Ok(ScanHit::Ssh(b"SSH-".to_vec()));
        }
        if ring.ends_with(b"HTTP/") {
            return Ok(ScanHit::Http(b"HTTP/".to_vec()));
        }
        match timeout(Duration::from_secs(2), stream.read(&mut b)).await {
            Ok(Ok(0)) | Err(_) => return Ok(ScanHit::None),
            Ok(Ok(_)) => {
                if let Ok(mut d) = TRANSPORT_DIAGNOSTICS.lock() {
                    if !d.response_headers.is_empty() { d.bytes_after_headers = d.bytes_after_headers.saturating_add(1); }
                }
                ring.push(b[0]);
                scanned += 1;
                if ring.len() > 8 {
                    let drop_n = ring.len() - 8;
                    ring.drain(..drop_n);
                }
            }
            Ok(Err(e)) => return Err(e),
        }
    }
    Ok(ScanHit::None)
}

async fn read_exact_or_partial(stream: &mut BoxedStream, buf: &mut [u8]) -> io::Result<usize> {
    let mut read_total = 0usize;
    while read_total < buf.len() {
        let n = stream.read(&mut buf[read_total..]).await?;
        if n == 0 {
            break;
        }
        read_total += n;
    }
    Ok(read_total)
}


#[cfg(test)]
mod diagnostic_tests {
    use super::*;

    #[test]
    fn escapes_payload_control_bytes_and_split_marker() {
        assert_eq!(escaped_diagnostic(b"GET /\r\nX: y\0", 100), "GET /\\r\\nX: y<NUL>");
    }

    #[test]
    fn finds_complete_http_header_block() {
        let bytes = b"HTTP/1.1 200 OK\r\nServer: edge\r\n\r\nSSH-2.0-test";
        let end = find_header_end(bytes).expect("header terminator");
        assert_eq!(&bytes[..end], b"HTTP/1.1 200 OK\r\nServer: edge\r\n\r\n");
        assert_eq!(&bytes[end..], b"SSH-2.0-test");
    }
}


#[cfg(test)]
mod deferred_first_write_tests {
    use super::*;
    use tokio::io::duplex;

    fn wrap(client: tokio::io::DuplexStream, hold: Duration) -> DeferredFirstWrite {
        DeferredFirstWrite::new(Box::new(client), hold)
    }

    #[tokio::test]
    async fn write_is_buffered_until_server_sends_banner() {
        let (client, mut server) = duplex(1024);
        let mut client = wrap(client, Duration::from_secs(5));
        client.write_all(b"SSH-2.0-client\r\n").await.unwrap();

        let mut byte = [0u8; 1];
        assert!(timeout(Duration::from_millis(30), server.read(&mut byte)).await.is_err());

        server.write_all(b"S").await.unwrap();
        client.read_exact(&mut byte).await.unwrap();
        assert_eq!(&byte, b"S");

        let mut ident = [0u8; 16];
        server.read_exact(&mut ident).await.unwrap();
        assert_eq!(&ident, b"SSH-2.0-client\r\n");
    }

    #[tokio::test]
    async fn prefetched_ssh_banner_releases_buffer_immediately() {
        let (client, mut server) = duplex(1024);
        let prefixed = PrefixedStream::new(b"SSH-2.0-server\r\n".to_vec(), Box::new(client));
        let mut client = DeferredFirstWrite::new(prefixed, Duration::from_secs(5));
        client.write_all(b"SSH-2.0-client\r\n").await.unwrap();

        let mut banner = [0u8; 16];
        client.read_exact(&mut banner).await.unwrap();
        assert_eq!(&banner, b"SSH-2.0-server\r\n");

        let mut ident = [0u8; 16];
        server.read_exact(&mut ident).await.unwrap();
        assert_eq!(&ident, b"SSH-2.0-client\r\n");
    }

    #[tokio::test]
    async fn hold_timeout_releases_buffer_while_server_is_silent() {
        let (client, mut server) = duplex(1024);
        let mut client = wrap(client, Duration::from_millis(35));
        client.write_all(b"delayed").await.unwrap();

        let reader = tokio::spawn(async move {
            let mut one = [0u8; 1];
            let _ = client.read(&mut one).await;
        });

        let mut received = [0u8; 7];
        timeout(Duration::from_secs(1), server.read_exact(&mut received))
            .await
            .expect("hold timer must release queued write")
            .unwrap();
        assert_eq!(&received, b"delayed");
        reader.abort();
    }

    #[tokio::test]
    async fn preserves_multiple_write_order() {
        let (client, mut server) = duplex(1024);
        let mut client = wrap(client, Duration::from_secs(5));
        client.write_all(b"first-").await.unwrap();
        client.write_all(b"second").await.unwrap();
        server.write_all(b"SSH-").await.unwrap();

        let mut banner = [0u8; 4];
        client.read_exact(&mut banner).await.unwrap();
        assert_eq!(&banner, b"SSH-");

        let mut received = [0u8; 12];
        server.read_exact(&mut received).await.unwrap();
        assert_eq!(&received, b"first-second");
    }

    #[tokio::test]
    async fn flush_returns_without_waiting_for_hold() {
        let (client, mut server) = duplex(1024);
        let mut client = wrap(client, Duration::from_secs(5));
        client.write_all(b"queued").await.unwrap();
        timeout(Duration::from_millis(40), client.flush())
            .await
            .expect("pre-release flush must not block")
            .unwrap();

        let mut byte = [0u8; 1];
        assert!(timeout(Duration::from_millis(30), server.read(&mut byte)).await.is_err());
    }

    #[tokio::test]
    async fn russh_write_then_read_sequence_does_not_deadlock() {
        let (client, mut server) = duplex(1024);
        let server_task = tokio::spawn(async move {
            server.write_all(b"SSH-2.0-server\r\n").await.unwrap();
            let mut ident = [0u8; 16];
            server.read_exact(&mut ident).await.unwrap();
            ident
        });

        let mut client = wrap(client, Duration::from_millis(35));
        client.write_all(b"SSH-2.0-client\r\n").await.unwrap();
        let mut banner = [0u8; 16];
        timeout(Duration::from_secs(1), client.read_exact(&mut banner))
            .await
            .expect("write-ident then read must not deadlock")
            .unwrap();
        assert_eq!(&banner, b"SSH-2.0-server\r\n");
        assert_eq!(&server_task.await.unwrap(), b"SSH-2.0-client\r\n");
    }
}
