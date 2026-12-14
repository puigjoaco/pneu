//! A bounded stack of transient Plasma Wayland windows. No GUI or Python runtime
//! in the daemon. If a window cannot paint, use the normal notification server.
use super::*;
use std::{os::unix::fs::FileTypeExt, process::Stdio};
use tokio::io::AsyncReadExt;

// Highest occupied edge per window, in logical pixels. Reserve before spawning
// so a backlog cannot start a helper per offer. Dropping also covers timeouts.
static EDGES: Mutex<[Option<u16>; 3]> = Mutex::new([None; 3]);

struct Slot(usize);

impl Slot {
    fn reserve() -> Option<Self> {
        let mut edges = EDGES.lock().ok()?;
        let slot = edges.iter().position(Option::is_none)?;
        edges[slot] = Some(0);
        Some(Self(slot))
    }

    fn place(&self, height: u16) -> Option<u16> {
        let mut edges = EDGES.lock().ok()?;
        let top = edges.iter().flatten().copied().max().unwrap_or(0);
        let bottom = top.checked_add(16)?;
        edges[self.0] = Some(bottom.checked_add(height)?);
        Some(bottom)
    }
}

impl Drop for Slot {
    fn drop(&mut self) {
        if let Ok(mut edges) = EDGES.lock() {
            edges[self.0] = None;
        }
    }
}

pub(super) struct Popup {
    child: tokio::process::Child,
    _slot: Slot,
}

fn properties(alert: &AgentAlert, linked: bool) -> serde_json::Value {
    let (emoji, heading) = title_parts(alert);
    serde_json::json!({
        "qml": include_str!("UrgentNotice.qml"),
        "warning": include_str!("../../../assets/pneu-urgent.svg"),
        "emoji": emoji, "heading": heading, "fact": alert.line1,
        "action": alert.line2.as_deref().unwrap_or_default(), "linked": linked,
    })
}

impl Popup {
    pub(super) async fn show(alert: &AgentAlert, linked: bool) -> Option<Self> {
        // Leave time for native delivery within the phone's three-second grace period.
        timeout(Duration::from_millis(1400), Self::start(alert, linked))
            .await
            .ok()?
            .ok()
    }

    async fn start(alert: &AgentAlert, linked: bool) -> Result<Self> {
        ensure!(
            std::env::var("XDG_CURRENT_DESKTOP").is_ok_and(|v| v.split(':').any(|s| s == "KDE")),
            "not Plasma"
        );
        let display = PathBuf::from(std::env::var_os("XDG_RUNTIME_DIR").context("runtime")?)
            .join(std::env::var_os("WAYLAND_DISPLAY").context("display")?);
        ensure!(
            display.metadata()?.file_type().is_socket(),
            "Wayland unavailable"
        );
        let slot = Slot::reserve().context("no free slot")?;
        let mut child = crate::ui::activation::command("/usr/bin/python3", None)
            .args(["-I", "-B", "-c", include_str!("urgent_notice.py")])
            .env("QT_QPA_PLATFORM", "wayland")
            .env("QT_WAYLAND_SHELL_INTEGRATION", "layer-shell")
            .env("QT_QUICK_BACKEND", "software")
            .stdin(Stdio::piped())
            .stdout(Stdio::piped())
            .stderr(Stdio::null())
            .kill_on_drop(true)
            .spawn()?;
        let input = child.stdin.as_mut().context("missing popup input")?;
        let output = child.stdout.as_mut().context("missing popup output")?;
        // Never put alert text on the command line or interpolate it into QML.
        let mut data = serde_json::to_vec(&properties(alert, linked))?;
        data.push(b'\n');
        input.write_all(&data).await?;
        let bottom = slot.place(output.read_u16().await?).context("too tall")?;
        input.write_u16(bottom).await?;
        ensure!(output.read_u8().await? == b'R', "popup not painted");
        Ok(Self { child, _slot: slot })
    }

    pub(super) async fn event(&mut self) -> Option<u8> {
        self.child.stdout.as_mut()?.read_u8().await.ok()
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn reserve_space_for_wrapped_text_and_release_it_on_drop() {
        let short = Slot::reserve().unwrap();
        let long = Slot::reserve().unwrap();
        assert_eq!(short.place(199), Some(16));
        assert_eq!(long.place(307), Some(231));
        drop(short);
        let third = Slot::reserve().unwrap();
        assert_eq!(third.place(160), Some(554));
        let pending = Slot::reserve().unwrap();
        assert!(Slot::reserve().is_none());
        drop((long, third, pending));
        assert_eq!(Slot::reserve().unwrap().place(199), Some(16));
    }
}
