use std::collections::VecDeque;
use std::sync::{Mutex, OnceLock};
use std::time::{SystemTime, UNIX_EPOCH};

const CAPACITY: usize = 256;

#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub(crate) enum LogLevel {
    Info,
    Warn,
    Error,
    Debug,
}

impl LogLevel {
    fn label(self) -> &'static str {
        match self {
            Self::Info => "INFO",
            Self::Warn => "WARN",
            Self::Error => "ERROR",
            Self::Debug => "DEBUG",
        }
    }
}

#[derive(Clone, Debug, PartialEq, Eq)]
struct LogEvent {
    ts_ms: u128,
    level: LogLevel,
    msg: String,
}

static EVENTS: OnceLock<Mutex<VecDeque<LogEvent>>> = OnceLock::new();

fn queue() -> &'static Mutex<VecDeque<LogEvent>> {
    EVENTS.get_or_init(|| Mutex::new(VecDeque::with_capacity(CAPACITY)))
}

fn now_ms() -> u128 {
    SystemTime::now()
        .duration_since(UNIX_EPOCH)
        .map(|d| d.as_millis())
        .unwrap_or(0)
}

fn format_event(event: &LogEvent) -> String {
    let message = event.msg.replace('\r', "").replace('\n', " ");
    format!("{}|{}|{}", event.level.label(), event.ts_ms, message)
}

fn push_event(events: &mut VecDeque<LogEvent>, event: LogEvent) {
    if events.len() == CAPACITY {
        events.pop_front();
    }
    events.push_back(event);
}

pub(crate) fn emit(level: LogLevel, message: impl Into<String>) {
    let message = message.into().replace('\r', "").replace('\n', " ");
    if let Ok(mut events) = queue().lock() {
        push_event(&mut events, LogEvent {
            ts_ms: now_ms(),
            level,
            msg: message.clone(),
        });
    }

    match level {
        LogLevel::Info => log::info!(target: "RustRaySSH", "{}", message),
        LogLevel::Warn => log::warn!(target: "RustRaySSH", "{}", message),
        LogLevel::Error => log::error!(target: "RustRaySSH", "{}", message),
        LogLevel::Debug => log::debug!(target: "RustRaySSH", "{}", message),
    }
}

pub(crate) fn drain() -> String {
    let Ok(mut events) = queue().lock() else {
        return String::new();
    };
    events.drain(..).map(|event| format_event(&event)).collect::<Vec<_>>().join("\n")
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn event_format_escapes_line_breaks() {
        let event = LogEvent {
            ts_ms: 123,
            level: LogLevel::Info,
            msg: "first\nsecond\rthird".to_string(),
        };
        assert_eq!(format_event(&event), "INFO|123|first secondthird");
    }

    #[test]
    fn ring_buffer_drops_oldest_events() {
        let mut events = VecDeque::with_capacity(CAPACITY);
        for n in 0..=CAPACITY {
            push_event(&mut events, LogEvent {
                ts_ms: n as u128,
                level: LogLevel::Debug,
                msg: format!("event-{n}"),
            });
        }
        assert_eq!(events.len(), CAPACITY);
        assert_eq!(events.front().map(|event| event.ts_ms), Some(1));
        assert_eq!(events.back().map(|event| event.ts_ms), Some(CAPACITY as u128));
    }
}
