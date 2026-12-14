//! Linux end of alert_pc_v1. Only the phone owns the durable alert and its outcome.
use super::*;
use crate::ui::{activation::NotificationTokens, notifications::escape};
use futures_util::StreamExt;
use tokio::time::timeout;
use wayland_client::{
    Connection, Dispatch, QueueHandle, delegate_noop,
    globals::{GlobalListContents, registry_queue_init},
    protocol::{wl_registry, wl_seat::WlSeat},
};
use wayland_protocols::ext::idle_notify::v1::client::{
    ext_idle_notification_v1::{Event as IdleEvent, ExtIdleNotificationV1},
    ext_idle_notifier_v1::ExtIdleNotifierV1,
};
use zbus::zvariant::Value;

#[path = "urgent_notice.rs"]
mod urgent_notice;
use urgent_notice::Popup;

pub(super) struct Desktop {
    pub route: DesktopRoute,
    present: watch::Receiver<bool>,
}
impl Desktop {
    pub fn load(paths: &Paths) -> Option<Self> {
        let path = paths.config.with_file_name("desktop-alerts.toml");
        let text = std::fs::read_to_string(path).ok()?;
        let Some(route) = toml::from_str::<DesktopRoute>(&text)
            .ok()
            .filter(|r| !r.targets.is_empty() && r.validate().is_ok())
        else {
            eprintln!("pneud: invalid desktop-alerts.toml, desktop notices disabled");
            return None;
        };
        let (tx, present) = watch::channel(false);
        std::thread::Builder::new()
            .name("pneu-idle".into())
            .spawn(move || {
                let mut monitor = Presence(tx);
                if let Err(e) = monitor.run() {
                    monitor.0.send_replace(false);
                    eprintln!("pneud: desktop presence unavailable: {e}");
                }
            })
            .ok()?;
        Some(Self { route, present })
    }
}

// The compositor exposes only idle/resumed, never keystrokes or coordinates.
// The input-only request ignores video playback and other idle inhibitors.
struct Presence(watch::Sender<bool>);
delegate_noop!(Presence: ignore WlSeat);
delegate_noop!(Presence: ExtIdleNotifierV1);
impl Dispatch<wl_registry::WlRegistry, GlobalListContents> for Presence {
    fn event(
        _: &mut Self,
        _: &wl_registry::WlRegistry,
        _: wl_registry::Event,
        _: &GlobalListContents,
        _: &Connection,
        _: &QueueHandle<Self>,
    ) {
    }
}
impl Dispatch<ExtIdleNotificationV1, bool> for Presence {
    fn event(
        state: &mut Self,
        notification: &ExtIdleNotificationV1,
        event: IdleEvent,
        bootstrap: &bool,
        _: &Connection,
        _: &QueueHandle<Self>,
    ) {
        match event {
            IdleEvent::Resumed => {
                state.0.send_replace(true);
                if *bootstrap {
                    notification.destroy();
                }
            }
            IdleEvent::Idled if !bootstrap => {
                state.0.send_replace(false);
            }
            _ => {}
        }
    }
}
impl Presence {
    fn run(&mut self) -> Result<()> {
        let connection = Connection::connect_to_env()?;
        let (globals, mut queue) = registry_queue_init::<Self>(&connection)?;
        let handle = queue.handle();
        let seat: WlSeat = globals.bind(&handle, 1..=1, ())?;
        let notifier: ExtIdleNotifierV1 = globals.bind(&handle, 2..=2, ())?;
        // New watches start "active" even on an empty desk. Require one resume first.
        let _first = notifier.get_input_idle_notification(1, &seat, &handle, true);
        let _idle = notifier.get_input_idle_notification(300_000, &seat, &handle, false);
        while !self.0.is_closed() {
            queue.blocking_dispatch(self)?;
        }
        Ok(())
    }
}

#[derive(Default)]
pub(super) struct Offers(HashMap<Id, watch::Sender<bool>>);
impl Offers {
    pub fn receive(
        &mut self,
        alert: AgentAlert,
        desktop: &Desktop,
        writer: &mpsc::Sender<Message>,
    ) -> Result<()> {
        self.0.retain(|_, v| !v.is_closed());
        if alert.op == "withdraw" || alert.expiry <= crate::now_ms() {
            self.0.remove(&alert.id);
            return Ok(());
        }
        ensure!(
            alert.desktop.as_ref().is_some_and(|r| r.targets.is_empty()),
            "invalid desktop offer"
        );
        if let Some(chime) = self.0.get(&alert.id) {
            // Only a subsequent phone grant can sound an existing notice, once.
            if alert.desktop.as_ref().and_then(|d| d.chime) == Some(true) && !*chime.borrow() {
                chime.send_replace(true);
            }
        } else if self.0.len() < 32 {
            // Dropping the sender on withdrawal or disconnect retires the notice.
            let (tx, rx) = watch::channel(false);
            self.0.insert(alert.id.clone(), tx);
            let present = desktop.present.clone();
            let writer = writer.clone();
            tokio::spawn(async move {
                if let Err(e) = display(&alert, rx, present, &writer).await {
                    eprintln!("pneud: unable to display urgent notice: {e}");
                }
                let _ = timeout(
                    Duration::from_secs(1),
                    writer.send(visibility(&alert.id, false)),
                )
                .await;
            });
        }
        Ok(())
    }
}

fn visibility(id: &Id, shown: bool) -> Message {
    Message::AlertVisible(AlertVisible {
        id: id.clone(),
        shown,
    })
}

fn thread_link(alert: &AgentAlert) -> Option<String> {
    let route = alert.desktop.as_ref()?;
    route.validate().ok()?;
    let (thread, _matter) = alert.thread_ref.as_ref()?.rsplit_once('/')?;
    if thread.is_empty()
        || !thread
            .bytes()
            .all(|c| c.is_ascii_alphanumeric() || matches!(c, b'-' | b'_' | b':' | b'%'))
    {
        return None;
    }
    let encoded = thread.replace('%', "%25").replace(':', "%3A");
    Some(format!("t3code://threads/{}/{encoded}", route.environment))
}

fn title_parts(alert: &AgentAlert) -> (&str, &str) {
    let emoji = alert.emoji.as_deref().unwrap_or("🔔").trim();
    let thread = alert.thread.as_deref().unwrap_or(&alert.project).trim();
    (emoji, thread)
}

fn alert_header(alert: &AgentAlert) -> String {
    let (emoji, thread) = title_parts(alert);
    format!("{emoji} {thread}")
}

const SERVICE: &str = "org.freedesktop.Notifications";
async fn owner(bus: &zbus::Connection) -> Result<String> {
    let dbus = zbus::fdo::DBusProxy::new(bus).await?;
    Ok(dbus
        .get_name_owner(zbus::names::BusName::try_from(SERVICE)?)
        .await?
        .to_string())
}
async fn post(proxy: &zbus::Proxy<'_>, alert: &AgentAlert, linked: bool) -> Result<u32> {
    let hints = HashMap::from([
        ("urgency", Value::from(2u8)),
        ("suppress-sound", Value::from(true)),
        ("resident", Value::from(true)),
        ("category", Value::from("pneu.alert")),
    ]);
    let summary = alert_header(alert);
    let mut body = escape(&alert.line1);
    if let Some(detail) = &alert.line2 {
        body.push('\n');
        body.push_str(&escape(detail));
    }
    let actions = if linked {
        vec!["default", "Abrir en T3", "open", "Abrir en T3"]
    } else {
        vec![]
    };
    let id: u32 = proxy
        .call(
            "Notify",
            &(
                "Pneu",
                0u32,
                "pneu-urgent",
                summary,
                body,
                actions,
                hints,
                0i32,
            ),
        )
        .await?;
    ensure!(id != 0, "no notice handle");
    Ok(id)
}

// Never block presence renewals or change the system volume for a desktop cue.
async fn play_chime() -> Result<()> {
    let mut player = tokio::process::Command::new("paplay")
        .args([
            "--client-name=Pneu",
            "--stream-name=Pneu alert",
            "--property=media.role=event",
        ])
        .stdin(std::process::Stdio::piped())
        .kill_on_drop(true)
        .spawn()?;
    let mut input = player.stdin.take().context("missing audio pipe")?;
    input
        .write_all(include_bytes!("../../../assets/agent_alert.wav"))
        .await?;
    drop(input);
    ensure!(player.wait().await?.success(), "paplay failed");
    Ok(())
}

fn open_thread(bus: &zbus::Connection, uri: String, token: Option<String>) {
    let connection = bus.clone();
    tokio::spawn(async move {
        let _ = crate::actions::begin_open_uri(&uri, &connection, token.as_deref())
            .await
            .await;
    });
}

async fn display(
    alert: &AgentAlert,
    mut chime: watch::Receiver<bool>,
    mut present: watch::Receiver<bool>,
    writer: &mpsc::Sender<Message>,
) -> Result<()> {
    let bus = zbus::Connection::session().await?;
    // Never reuse a numeric handle across restarts of Plasma.
    let server = owner(&bus).await?;
    let proxy = zbus::Proxy::new_owned(
        bus.clone(),
        server.clone(),
        "/org/freedesktop/Notifications",
        SERVICE,
    )
    .await?;
    let screen = zbus::Proxy::new(
        &bus,
        "org.freedesktop.ScreenSaver",
        "/ScreenSaver",
        "org.freedesktop.ScreenSaver",
    )
    .await?;
    let mut signals = proxy.receive_all_signals().await?;
    let link = thread_link(alert);
    let mut tokens = NotificationTokens::default();
    let mut handle = None;
    let mut popup = None;
    let mut native_only = false;
    let mut dismissed = false;
    let mut check = tokio::time::interval(Duration::from_secs(1));
    check.set_missed_tick_behavior(tokio::time::MissedTickBehavior::Skip);
    let mut sent = false;
    let mut renew_at = Instant::now();
    loop {
        if chime.has_changed().is_err()
            || alert.expiry <= crate::now_ms()
            || present.has_changed().is_err()
        {
            break;
        }
        let active = *present.borrow_and_update();
        let usable = if active {
            match timeout(Duration::from_secs(1), async {
                let locked: bool = screen.call("GetActive", &()).await?;
                ensure!(owner(&bus).await? == server, "notification server changed");
                Ok::<_, anyhow::Error>(!locked)
            })
            .await
            {
                Ok(Ok(unlocked)) => unlocked,
                _ => break, // Retry with a new connection on the next phone refresh.
            }
        } else {
            false
        };
        if !usable {
            popup = None;
            native_only = false;
            dismissed = false;
            if let Some(id) = handle.take() {
                tokens.remove(id);
                let _ = proxy.call::<_, _, ()>("CloseNotification", &(id,)).await;
            }
        } else if handle.is_none() && popup.is_none() && !dismissed {
            if chime.has_changed().is_err() {
                break;
            }
            if !native_only {
                // Watch for withdrawal without consuming a late sound grant during startup.
                let mut retirement = chime.clone();
                tokio::select! {
                    view = Popup::show(alert, link.is_some()) => popup = view,
                    _ = present.changed() => continue,
                    _ = retirement.wait_for(|_| false) => break,
                }
            }
            if popup.is_none() {
                if chime.has_changed().is_err()
                    || !*present.borrow()
                    || alert.expiry <= crate::now_ms()
                {
                    continue;
                }
                handle = Some(post(&proxy, alert, link.is_some()).await?);
            }
            // Recheck presence, expiry and the screen lock after asynchronous startup.
            continue;
        }
        let visible = popup.is_some() || handle.is_some();
        let shown = visible || dismissed;
        // The phone may be asleep. Renew from the PC without waiting for a refresh.
        // On a full writer queue retry on the next tick, including a release.
        if (shown != sent || shown && Instant::now() >= renew_at)
            && writer.try_send(visibility(&alert.id, shown)).is_ok()
        {
            sent = shown;
            renew_at = Instant::now() + Duration::from_secs(5);
        }
        tokio::select! {
            _=check.tick()=>{},
            _=present.changed()=>{},
            grant=chime.changed()=>{
                if grant.is_err() {break;}
                if visible && *present.borrow() && alert.expiry > crate::now_ms() {
                    tokio::spawn(async {
                        if !matches!(timeout(Duration::from_secs(4),play_chime()).await,Ok(Ok(()))) {
                            eprintln!("pneud: desktop alert sound unavailable");
                        }
                    });
                }
            },
            event=async { popup.as_mut().unwrap().event().await }, if popup.is_some()=>{
                popup=None;
                if chime.has_changed().is_err() || !*present.borrow() || alert.expiry <= crate::now_ms() {
                    continue;
                }
                match (event, link.as_ref()) {
                    (Some(b'O'), Some(uri)) => {
                        dismissed=true;
                        open_thread(&bus, uri.clone(), None);
                    }
                    (Some(b'D'), _) => dismissed=true,
                    _ => native_only=true, // Unexpected loss: show a native notice instead.
                }
            }
            signal=signals.next()=>{
                let Some(signal)=signal else{break;};
                let Some(id)=handle else{continue;};
                match signal.header().member().map(|m|m.as_str()){
                    Some("ActivationToken")=>{
                        if let Ok((key,value))=signal.body().deserialize::<(u32,String)>() && key==id {
                            tokens.receive(id,value,std::time::Instant::now());
                        }
                    }
                    Some("ActionInvoked")=>{
                        if let Ok((key,action))=signal.body().deserialize::<(u32,String)>()
                            && key==id && matches!(action.as_str(),"default"|"open")
                            && let Some(uri)=link.clone() {
                            let token=tokens.take(id,std::time::Instant::now());
                            // Opening the thread dismisses only this presentation.
                            handle=None;
                            dismissed=true;
                            open_thread(&bus, uri, token);
                            let _=proxy.call::<_,_,()>("CloseNotification",&(id,)).await;
                        }
                    }
                    Some("NotificationClosed")=>{
                        if let Ok((key,reason))=signal.body().deserialize::<(u32,u32)>() && key==id {
                            handle=None;
                            // A user dismissal does not resolve the matter, or force a phone interruption.
                            if reason!=2 {break;}
                            dismissed=true;
                        }
                    }
                    _=>{}
                }
            }
        }
    }
    if let Some(id) = handle {
        let _ = proxy.call::<_, _, ()>("CloseNotification", &(id,)).await;
    }
    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;

    fn sample() -> AgentAlert {
        let now = crate::now_ms();
        serde_json::from_value(serde_json::json!({
            "id":"ab".repeat(16),"op":"show","project":"Trámites","line1":"Vence un plazo hoy",
            "line2":"Falta tu firma · ver T3","created":now,"expiry":now+60_000,
            "emoji":"⚖️","thread":"Revision Causas","thread_ref":"mcp:launch:example%3A1/matter",
            "desktop":{"environment":"env-1","targets":[]}
        }))
        .unwrap()
    }

    #[test]
    fn alert_header_identifies_the_thread_without_repeating_the_project() {
        let mut alert = sample();
        alert.thread = Some("  Case review  ".into());
        assert_eq!(alert_header(&alert), "⚖️ Case review");
        alert.emoji = None;
        assert_eq!(alert_header(&alert), "🔔 Case review");
        alert.thread = None;
        assert_eq!(alert_header(&alert), "🔔 Trámites");
        alert.emoji = Some("⚖️".into());
        assert_eq!(alert_header(&alert), "⚖️ Trámites");
    }

    #[test]
    fn a_chime_is_a_single_update_to_an_existing_offer() -> Result<()> {
        let mut alert = sample();
        let (_, present) = watch::channel(true);
        let desktop = Desktop {
            route: alert.desktop.clone().unwrap(),
            present,
        };
        let (writer, _) = mpsc::channel(1);
        let (signal, mut receiver) = watch::channel(false);
        let mut offers = Offers::default();
        offers.0.insert(alert.id.clone(), signal);
        offers.receive(alert.clone(), &desktop, &writer)?;
        assert!(!receiver.has_changed()?);
        alert.desktop.as_mut().unwrap().chime = Some(true);
        let message = Message::Alert(alert.clone());
        let bytes = encode_frame(&message)?;
        assert_eq!(decode_frame(&bytes).unwrap(), message);
        offers.receive(alert.clone(), &desktop, &writer)?;
        assert!(*receiver.borrow_and_update());
        offers.receive(alert.clone(), &desktop, &writer)?;
        assert!(!receiver.has_changed()?);
        alert.op = "withdraw".into();
        offers.receive(alert, &desktop, &writer)?;
        assert!(receiver.has_changed().is_err());
        Ok(())
    }

    #[test]
    fn thread_link_uses_only_the_sender_environment_and_a_single_path_segment() {
        let mut alert = sample();
        assert_eq!(
            thread_link(&alert).as_deref(),
            Some("t3code://threads/env-1/mcp%3Alaunch%3Aexample%253A1")
        );
        for reference in [
            "../foo",
            "opaque",
            "a/b/c",
            "/x",
            "id?prompt=1/x",
            "new#fragment/x",
        ] {
            alert.thread_ref = Some(reference.into());
            assert!(thread_link(&alert).is_none());
        }
        let mut alert = sample();
        alert.desktop.as_mut().unwrap().environment = "../new".into();
        assert!(alert.validate().is_err());
        assert!(thread_link(&alert).is_none());
    }

    #[test]
    fn route_is_opt_in_and_only_valid_certificates_are_accepted() {
        let route: DesktopRoute = toml::from_str(&format!(
            "environment='env-1'\ntargets=['{}']",
            "a".repeat(64)
        ))
        .unwrap();
        assert!(route.validate().is_ok());
        assert!(toml::from_str::<DesktopRoute>("environment='env'\ntargets=['any']").is_err());
        let frame = Message::AlertVisible(AlertVisible {
            id: sample().id,
            shown: true,
        });
        let bytes = encode_frame(&frame).unwrap();
        assert_eq!(bytes[4], 0x36);
        assert_eq!(decode_frame(&bytes).unwrap(), frame);
    }

    // Run only in a disposable Plasma session. No daemon, CLI, transport or phone.
    #[tokio::test]
    #[ignore = "requires isolated Plasma with its own bus and a stub URL handler"]
    async fn private_plasma() -> Result<()> {
        let bus = std::env::var("PNEU_TEST_PRIVATE_DBUS")?;
        ensure!(
            bus == std::env::var("DBUS_SESSION_BUS_ADDRESS")?
                && !bus.contains("/run/user/")
                && std::env::var("WAYLAND_DISPLAY")? == "pneu-private",
            "requires a private desktop"
        );
        let (active, present) = watch::channel(false);
        let alert = sample();
        let desktop = Desktop {
            route: alert.desktop.clone().unwrap(),
            present,
        };
        let mut offers = Offers::default();
        let (tx, mut rx) = mpsc::channel(8);
        offers.receive(alert.clone(), &desktop, &tx)?;
        assert!(
            timeout(Duration::from_millis(250), rx.recv())
                .await
                .is_err()
        );
        active.send(true)?;
        let shown = Message::AlertVisible(AlertVisible {
            id: alert.id.clone(),
            shown: true,
        });
        let away = Message::AlertVisible(AlertVisible {
            id: alert.id.clone(),
            shown: false,
        });
        assert_eq!(
            timeout(Duration::from_secs(3), rx.recv()).await?,
            Some(shown.clone())
        );
        println!("desktop-visible");
        // No phone refresh. The PC must renew even past the old 15-second expiry.
        for _ in 0..3 {
            assert_eq!(
                timeout(Duration::from_secs(8), rx.recv()).await?,
                Some(shown.clone())
            );
        }
        active.send(false)?;
        assert_eq!(
            timeout(Duration::from_secs(2), rx.recv()).await?,
            Some(away.clone())
        );
        active.send(true)?;
        assert_eq!(
            timeout(Duration::from_secs(2), rx.recv()).await?,
            Some(shown)
        );
        offers.receive(
            AgentAlert {
                op: "withdraw".into(),
                ..alert
            },
            &desktop,
            &tx,
        )?;
        assert_eq!(
            timeout(Duration::from_secs(2), rx.recv()).await?,
            Some(away)
        );
        tokio::time::sleep(Duration::from_millis(700)).await;
        Ok(())
    }
}
