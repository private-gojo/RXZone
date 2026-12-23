use std::collections::HashMap;
use std::sync::atomic::{AtomicBool, AtomicU64, Ordering};
use std::sync::{Mutex, OnceLock};
use std::time::{Duration, Instant};

use crate::ssh_pool::ChannelFailureClass;
use crate::logging::{emit, LogLevel};

static LAST_CHANNEL_LOG: OnceLock<Mutex<HashMap<String, Instant>>> = OnceLock::new();

pub struct BridgeStats {
    pub tcp_opened: AtomicU64,
    pub tcp_failed: AtomicU64,
    pub udp_assoc_opened: AtomicU64,
    pub udp_tx_packets: AtomicU64,
    pub udp_rx_packets: AtomicU64,
    pub udpgw_written_bytes: AtomicU64,
    pub udpgw_raw_rx_bytes: AtomicU64,
    pub udp_domain_resolved: AtomicU64,
    pub udp_domain_failed: AtomicU64,
    pub udpgw_probe_ok: AtomicBool,
    channel_cf: AtomicU64,
    channel_ap: AtomicU64,
    channel_rs: AtomicU64,
    channel_uc: AtomicU64,
    channel_to: AtomicU64,
    channel_dead: AtomicU64,
    channel_other: AtomicU64,
    last_cf: Mutex<String>,
    last_ap: Mutex<String>,
    last_rs: Mutex<String>,
    last_uc: Mutex<String>,
    last_to: Mutex<String>,
    last_dead: Mutex<String>,
    last_other: Mutex<String>,
    udpgw_status: Mutex<String>,
    last_dst: Mutex<String>,
    last_error: Mutex<String>,
}

impl BridgeStats {
    pub fn new() -> Self {
        Self {
            tcp_opened: AtomicU64::new(0),
            tcp_failed: AtomicU64::new(0),
            udp_assoc_opened: AtomicU64::new(0),
            udp_tx_packets: AtomicU64::new(0),
            udp_rx_packets: AtomicU64::new(0),
            udpgw_written_bytes: AtomicU64::new(0),
            udpgw_raw_rx_bytes: AtomicU64::new(0),
            udp_domain_resolved: AtomicU64::new(0),
            udp_domain_failed: AtomicU64::new(0),
            udpgw_probe_ok: AtomicBool::new(false),
            channel_cf: AtomicU64::new(0),
            channel_ap: AtomicU64::new(0),
            channel_rs: AtomicU64::new(0),
            channel_uc: AtomicU64::new(0),
            channel_to: AtomicU64::new(0),
            channel_dead: AtomicU64::new(0),
            channel_other: AtomicU64::new(0),
            last_cf: Mutex::new(String::new()),
            last_ap: Mutex::new(String::new()),
            last_rs: Mutex::new(String::new()),
            last_uc: Mutex::new(String::new()),
            last_to: Mutex::new(String::new()),
            last_dead: Mutex::new(String::new()),
            last_other: Mutex::new(String::new()),
            udpgw_status: Mutex::new("initializing".to_string()),
            last_dst: Mutex::new(String::new()),
            last_error: Mutex::new(String::new()),
        }
    }

    pub fn set_udpgw_status(&self, status: impl Into<String>) {
        if let Ok(mut guard) = self.udpgw_status.lock() {
            *guard = status.into();
        }
    }

    pub fn set_last_dst(&self, dst: impl Into<String>) {
        if let Ok(mut guard) = self.last_dst.lock() {
            *guard = dst.into();
        }
    }

    pub fn set_last_error(&self, err: impl Into<String>) {
        if let Ok(mut guard) = self.last_error.lock() {
            *guard = err.into();
        }
    }

    pub fn record_tcp_channel_failure(&self, class: ChannelFailureClass, dst: &str, error: &str) {
        let (counter, last) = match class {
            ChannelFailureClass::ConnectFailed => (&self.channel_cf, &self.last_cf),
            ChannelFailureClass::AdministrativelyProhibited => (&self.channel_ap, &self.last_ap),
            ChannelFailureClass::ResourceShortage => (&self.channel_rs, &self.last_rs),
            ChannelFailureClass::UnknownChannelType => (&self.channel_uc, &self.last_uc),
            ChannelFailureClass::Timeout => (&self.channel_to, &self.last_to),
            ChannelFailureClass::SessionDead => (&self.channel_dead, &self.last_dead),
            ChannelFailureClass::Other => (&self.channel_other, &self.last_other),
        };
        let count = counter.fetch_add(1, Ordering::Relaxed) + 1;
        if let Ok(mut value) = last.lock() {
            *value = dst.to_string();
        }
        let now = Instant::now();
        let should_log = LAST_CHANNEL_LOG
            .get_or_init(|| Mutex::new(HashMap::new()))
            .lock()
            .map(|mut entries| {
                let allowed = entries.get(dst)
                    .map(|last| now.duration_since(*last) >= Duration::from_secs(60))
                    .unwrap_or(true);
                if allowed {
                    entries.insert(dst.to_string(), now);
                }
                allowed
            })
            .unwrap_or(false);
        if should_log {
            emit(
                LogLevel::Debug,
                format!("TCP channel-open failed class={} dst={} count={} detail={}", class.label(), dst, count, error),
            );
        }
    }

    fn last_value(value: &Mutex<String>) -> String {
        value.lock().map(|g| g.clone()).unwrap_or_default()
    }

    pub fn summary(&self) -> String {
        let status = self.udpgw_status.lock().map(|g| g.clone()).unwrap_or_else(|_| "unknown".to_string());
        let last_dst = Self::last_value(&self.last_dst);
        let last_err = Self::last_value(&self.last_error);
        let probe = if self.udpgw_probe_ok.load(Ordering::Relaxed) { "ok" } else { "no-reply" };
        let dst_part = if last_dst.is_empty() { String::new() } else { format!(" | last_dst={last_dst}") };
        let err_part = if last_err.is_empty() { String::new() } else { format!(" | last_err={last_err}") };

        let last_cf = Self::last_value(&self.last_cf);
        let last_ap = Self::last_value(&self.last_ap);
        let last_rs = Self::last_value(&self.last_rs);
        let last_uc = Self::last_value(&self.last_uc);
        let last_to = Self::last_value(&self.last_to);
        let last_dead = Self::last_value(&self.last_dead);
        let last_other = Self::last_value(&self.last_other);

        let mut last_parts = Vec::new();
        for (name, value) in [
            ("last_cf", last_cf),
            ("last_ap", last_ap),
            ("last_rs", last_rs),
            ("last_uc", last_uc),
            ("last_to", last_to),
            ("last_dead", last_dead),
            ("last_other", last_other),
        ] {
            if !value.is_empty() {
                last_parts.push(format!("{name}={value}"));
            }
        }
        let class_last_part = if last_parts.is_empty() { String::new() } else { format!(" {}", last_parts.join(" ")) };

        format!(
            "SSH Engine (russh 0.65): udpgw={} probe={} (txB={} rxB={}) | tcp_ok={} tcp_err={} err[cf={},ap={},rs={},uc={},to={},dead={},other={}]{} | udp_assoc={} tx={} rx={} | dns_ok={} dns_err={}{}{}",
            status,
            probe,
            self.udpgw_written_bytes.load(Ordering::Relaxed),
            self.udpgw_raw_rx_bytes.load(Ordering::Relaxed),
            self.tcp_opened.load(Ordering::Relaxed),
            self.tcp_failed.load(Ordering::Relaxed),
            self.channel_cf.load(Ordering::Relaxed),
            self.channel_ap.load(Ordering::Relaxed),
            self.channel_rs.load(Ordering::Relaxed),
            self.channel_uc.load(Ordering::Relaxed),
            self.channel_to.load(Ordering::Relaxed),
            self.channel_dead.load(Ordering::Relaxed),
            self.channel_other.load(Ordering::Relaxed),
            class_last_part,
            self.udp_assoc_opened.load(Ordering::Relaxed),
            self.udp_tx_packets.load(Ordering::Relaxed),
            self.udp_rx_packets.load(Ordering::Relaxed),
            self.udp_domain_resolved.load(Ordering::Relaxed),
            self.udp_domain_failed.load(Ordering::Relaxed),
            dst_part,
            err_part,
        )
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn records_channel_failure_class_and_destination() {
        let stats = BridgeStats::new();
        stats.record_tcp_channel_failure(ChannelFailureClass::ConnectFailed, "example.com:443", "refused");
        let summary = stats.summary();
        assert!(summary.contains("err[cf=1,ap=0,rs=0,uc=0,to=0,dead=0,other=0]"));
        assert!(summary.contains("last_cf=example.com:443"));
    }
}
