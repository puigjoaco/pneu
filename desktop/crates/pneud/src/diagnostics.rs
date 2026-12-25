//! Formatting for daemon diagnostics. Callers must supply content-free messages.
use pneu_proto::Id;
use std::{collections::HashMap, time::Duration};
use tokio::time::Instant;

pub(crate) fn error_line(device: Option<&Id>, message: &str) -> String {
    // journald timestamps Linux stderr; the macOS LaunchAgent appends it verbatim.
    #[cfg(target_os = "macos")]
    let timestamp = format!(
        "{} ",
        chrono::Utc::now().to_rfc3339_opts(chrono::SecondsFormat::Millis, true)
    );
    #[cfg(not(target_os = "macos"))]
    let timestamp = "";
    match device {
        Some(device) => format!("pneud: {timestamp}peer={device} {message}"),
        None => format!("pneud: {timestamp}{message}"),
    }
}

/// Messages that a client can cause over and over. The first of each is due at
/// once and its repeats are counted into at most one line per interval. Callers
/// must build them from a fixed set of texts, never from what a peer sent.
#[derive(Default)]
pub(crate) struct Repeated(HashMap<String, (u64, Instant)>);
impl Repeated {
    const INTERVAL: Duration = Duration::from_secs(60);
    pub fn note(&mut self, message: String) {
        let first = (0, Instant::now());
        self.0.entry(message).or_insert(first).0 += 1;
    }
    /// When `take` has something to do.
    pub fn due(&self) -> Option<Instant> {
        self.0.values().map(|(_, due)| *due).min()
    }
    pub fn take(&mut self) -> Vec<String> {
        let now = Instant::now();
        let mut lines = Vec::new();
        self.0.retain(|message, (count, due)| {
            if *due > now {
                return true;
            }
            // Quiet for a whole interval: the next one is a first again.
            if *count == 0 {
                return false;
            }
            lines.push(if *count == 1 {
                message.clone()
            } else {
                format!("{message} ({count} times)")
            });
            (*count, *due) = (0, now + Self::INTERVAL);
            true
        });
        lines
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    #[tokio::test(start_paused = true)]
    async fn repeats_become_one_counted_line_per_interval() {
        let mut repeated = Repeated::default();
        repeated.note("refused".into());
        assert_eq!(repeated.take(), ["refused"]);
        for _ in 0..500 {
            repeated.note("refused".into());
        }
        repeated.note("closed".into());
        assert_eq!(repeated.take(), ["closed"], "a new message does not wait");
        assert!(repeated.take().is_empty());
        tokio::time::sleep_until(repeated.due().unwrap()).await;
        assert_eq!(repeated.take(), ["refused (500 times)"]);
        tokio::time::advance(Repeated::INTERVAL).await;
        assert!(repeated.take().is_empty());
        assert!(repeated.due().is_none(), "nothing left to wake up for");
        repeated.note("refused".into());
        assert_eq!(repeated.take(), ["refused"]);
    }
}
