use super::*;
use pneud::ipc::{self, Command};

async fn until(mut condition: impl FnMut() -> bool) -> Result<()> {
    tokio::time::timeout(Duration::from_secs(5), async {
        while !condition() {
            tokio::time::sleep(Duration::from_millis(5)).await;
        }
    })
    .await
    .context("phone-control state deadline")?;
    Ok(())
}
async fn connect(h: &Harness, phone: &Phone, ring: bool, mesh: bool) -> Result<PhoneTls> {
    let mut tls = raw_connect(h, phone).await?;
    let mut capabilities = vec!["clipboard_text".into()];
    if mesh {
        capabilities.push("mesh".into());
    }
    if ring {
        capabilities.push(CAP_RING.into());
    }
    write_frame(
        &mut tls,
        &Message::Hello(Hello {
            sms_activated: None,

            setup: None,
            role: mesh.then_some(DeviceRole::Phone),
            addresses: mesh.then(Vec::new),
            version: 1,
            device_id: phone.identity.device_id.clone(),
            name: "Fake phone".into(),
            capabilities,
            paused: Some(false),
        }),
    )
    .await?;
    let Some(Message::Hello(hello)) = read_frame(&mut tls).await? else {
        anyhow::bail!("expected HELLO");
    };
    assert!(hello.capabilities.iter().any(|c| c == CAP_BATTERY));
    assert!(hello.capabilities.iter().any(|c| c == CAP_RING));
    until(|| {
        h.core
            .connected_devices()
            .contains(&phone.identity.device_id)
    })
    .await?;
    if mesh {
        until(|| {
            h.core
                .ui_snapshot()
                .phone_controls
                .get(&phone.identity.device_id)
                .is_some_and(|p| p.connection.is_some())
        })
        .await?;
    }
    Ok(tls)
}
async fn next(tls: &mut PhoneTls) -> Result<Message> {
    tokio::time::timeout(Duration::from_secs(5), async {
        loop {
            match read_frame(tls).await?.context("peer closed")? {
                Message::PeerSettings(settings) => {
                    write_frame(
                        tls,
                        &Message::Ack(Ack {
                            transfer_id: settings.transfer_id,
                            deduplicated: false,
                        }),
                    )
                    .await?
                }
                Message::Ping(p) => write_frame(tls, &Message::Pong(p)).await?,
                message => return Ok(message),
            }
        }
    })
    .await?
}
async fn disconnect(h: &Harness, phone: &Phone, tls: PhoneTls) -> Result<()> {
    drop(tls);
    until(|| {
        !h.core
            .connected_devices()
            .contains(&phone.identity.device_id)
    })
    .await
}
#[tokio::test]
async fn phone_controls_fake_phone_two_computers_battery_ring_and_disconnect() -> Result<()> {
    let a = Harness::new().await?;
    let b = Harness::new().await?;
    let phone = a.phone("controls-phone")?;
    let first = a.pair(&phone).await?;
    drop(first);
    until(|| a.core.connected_devices().is_empty()).await?;
    let second = b.pair(&phone).await?;
    drop(second);
    until(|| b.core.connected_devices().is_empty()).await?;
    let mut at = connect(&a, &phone, true, true).await?;
    let mut bt = connect(&b, &phone, true, true).await?;
    let id = phone.identity.device_id.clone();
    let (listener, _owner) = ipc::bind(&a.core.paths.socket)?;
    let (stop, rx) = tokio::sync::watch::channel(false);
    let a_ipc = tokio::spawn(ipc::serve(a.core.clone(), listener, rx));
    let (listener, _owner_b) = ipc::bind(&b.core.paths.socket)?;
    let b_ipc = tokio::spawn(ipc::serve(b.core.clone(), listener, stop.subscribe()));
    let outcome: Result<()> = async {
        // Receiver-only battery support: the fake phone does not advertise battery_v1.
        for level in [82, 0] {
            write_frame(
                &mut at,
                &Message::BatteryState(BatteryState {
                    level: Some(level),
                    charging: Some(level == 82),
                }),
            )
            .await?;
            until(|| a.core.ui_snapshot().phone_controls[&id].battery == Some(level)).await?;
        }
        write_frame(
            &mut at,
            &Message::BatteryState(BatteryState {
                level: None,
                charging: None,
            }),
        )
        .await?;
        until(|| a.core.ui_snapshot().phone_controls[&id].battery.is_none()).await?;
        let ac = a.core.ui_snapshot().phone_controls[&id].connection.unwrap();
        let bc = b.core.ui_snapshot().phone_controls[&id].connection.unwrap();
        ipc::request(
            &a.core.paths.socket,
            Command::Ring {
                device: id.clone(),
                connection: ac,
                action: RingAction::Start,
            },
        )
        .await?;
        assert!(matches!(
            next(&mut at).await?,
            Message::Ring(Ring {
                action: RingAction::Start
            })
        ));
        // The fake phone broadcasts global state to both authenticated computers.
        for tls in [&mut at, &mut bt] {
            write_frame(tls, &Message::RingState(RingState { ringing: true })).await?;
        }
        until(|| {
            a.core.ui_snapshot().phone_controls[&id].ringing
                && b.core.ui_snapshot().phone_controls[&id].ringing
        })
        .await?;
        ipc::request(
            &b.core.paths.socket,
            Command::Ring {
                device: id.clone(),
                connection: bc,
                action: RingAction::Stop,
            },
        )
        .await?;
        assert!(matches!(
            next(&mut bt).await?,
            Message::Ring(Ring {
                action: RingAction::Stop
            })
        ));
        for tls in [&mut at, &mut bt] {
            write_frame(tls, &Message::RingState(RingState { ringing: false })).await?;
        }
        until(|| {
            !a.core.ui_snapshot().phone_controls[&id].ringing
                && !b.core.ui_snapshot().phone_controls[&id].ringing
        })
        .await?;
        write_frame(
            &mut at,
            &Message::BatteryState(BatteryState {
                level: Some(15),
                charging: Some(false),
            }),
        )
        .await?;
        until(|| a.core.ui_snapshot().phone_controls[&id].battery == Some(15)).await?;
        disconnect(&a, &phone, at).await?;
        assert!(a.core.ui_snapshot().phone_controls[&id].battery.is_none());
        assert!(!a.core.ui_snapshot().phone_controls[&id].ringing);
        assert!(
            ipc::request(
                &a.core.paths.socket,
                Command::Ring {
                    device: id.clone(),
                    connection: ac,
                    action: RingAction::Start
                }
            )
            .await
            .is_err()
        );
        let at = connect(&a, &phone, false, true).await?;
        let control = a.core.ui_snapshot().phone_controls[&id].clone();
        assert!(control.battery.is_none());
        assert!(!control.ring_supported);
        assert!(!control.ringing);
        assert!(
            ipc::request(
                &a.core.paths.socket,
                Command::Ring {
                    device: id.clone(),
                    connection: ac,
                    action: RingAction::Start
                }
            )
            .await
            .is_err()
        );
        disconnect(&a, &phone, at).await?;
        disconnect(&b, &phone, bt).await?;
        Ok(())
    }
    .await;
    stop.send_replace(true);
    a_ipc.await??;
    b_ipc.await??;
    a.stop().await?;
    b.stop().await?;
    outcome
}
#[tokio::test]
async fn phone_controls_fake_phone_legacy_and_unnegotiated_frames() -> Result<()> {
    let h = Harness::new().await?;
    let phone = h.phone("legacy-phone")?;
    let mut legacy = h.pair(&phone).await?;
    // No unsolicited new frames: ordinary legacy traffic retains its original receipt.
    let text = phone.text("legacy text".into(), ClipboardOrigin::Clipboard)?;
    let receipt = legacy.send_text(text.clone()).await?;
    assert_eq!(receipt.transfer_id, text.transfer_id);
    let expected_json = format!(
        r#"{{"transfer_id":"{}","deduplicated":false}}"#,
        text.transfer_id
    );
    let mut expected_frame = ((expected_json.len() + 1) as u32).to_be_bytes().to_vec();
    expected_frame.push(0x13);
    expected_frame.extend_from_slice(expected_json.as_bytes());
    assert_eq!(
        encode_frame(&Message::Ack(receipt))?,
        expected_frame,
        "legacy receipt bytes must remain unchanged"
    );

    assert!(h.core.ui_snapshot().phone_controls.is_empty());
    legacy.close().await?;
    drop(legacy);
    until(|| h.core.connected_devices().is_empty()).await?;
    for (ring, mesh, message) in [
        (
            false,
            false,
            Message::BatteryState(BatteryState {
                level: Some(82),
                charging: Some(true),
            }),
        ),
        (false, true, Message::RingState(RingState { ringing: true })),
        (
            true,
            true,
            Message::Ring(Ring {
                action: RingAction::Start,
            }),
        ),
    ] {
        let mut tls = connect(&h, &phone, ring, mesh).await?;
        write_frame(&mut tls, &message).await?;
        assert!(matches!(
            next(&mut tls).await?,
            Message::Error(ErrorMessage {
                code: ErrorCode::UnexpectedMessage,
                ..
            })
        ));
        disconnect(&h, &phone, tls).await?;
    }
    for payload in [
        r#"{"level":101,"charging":false}"#,
        r#"{"level":82}"#,
        r#"{"charging":null}"#,
        r#"{"ringing":1}"#,
    ] {
        use tokio::io::AsyncWriteExt;
        let mut tls = connect(&h, &phone, true, true).await?;
        let mut frame = ((payload.len() + 1) as u32).to_be_bytes().to_vec();
        frame.push(if payload.contains("ringing") {
            0x32
        } else {
            0x30
        });
        frame.extend_from_slice(payload.as_bytes());
        tls.write_all(&frame).await?;
        assert!(matches!(
            next(&mut tls).await?,
            Message::Error(ErrorMessage {
                code: ErrorCode::MalformedMessage,
                ..
            })
        ));
        disconnect(&h, &phone, tls).await?;
    }
    h.stop().await
}

async fn connect_alert(h:&Harness,phone:&Phone)->Result<PhoneTls> {
    connect_alert_with_desktop(h,phone,false).await
}
async fn connect_alert_with_desktop(h:&Harness,phone:&Phone,desktop:bool)->Result<PhoneTls> {
    let mut tls=raw_connect(h,phone).await?;
    let mut capabilities=vec!["mesh".into(),CAP_ALERT.into(),CAP_RING.into()];
    if desktop {capabilities.push(CAP_DESKTOP_ALERT.into());}
    write_frame(&mut tls,&Message::Hello(Hello{version:1,device_id:phone.identity.device_id.clone(),name:"Pneu simulator".into(),capabilities,role:Some(DeviceRole::Phone),addresses:None,paused:Some(false),setup:None,sms_activated:None})).await?;
    assert!(matches!(read_frame(&mut tls).await?,Some(Message::Hello(_))));
    until(||h.core.connected_devices().contains(&phone.identity.device_id)).await?;
    Ok(tls)
}
#[tokio::test]
async fn agent_alert_fake_phone_offline_reconnect_receipt_and_withdraw()->Result<()> {
    let dir=test_support::scratch()?;
    let configured=DesktopRoute{environment:"env-1".into(),targets:vec![Hash::new("a".repeat(64))?],chime:None};
    std::fs::create_dir_all(dir.path().join("config"))?;
    std::fs::write(dir.path().join("config/desktop-alerts.toml"),toml::to_string(&configured)?)?;
    let h=Harness::with_dir(dir).await?;let phone=h.phone("alert-phone")?;drop(h.pair(&phone).await?);
    until(||h.core.connected_devices().is_empty()).await?;
    let (listener,_owner)=ipc::bind(&h.core.paths.socket)?;let (stop,rx)=tokio::sync::watch::channel(false);
    let server=tokio::spawn(ipc::serve(h.core.clone(),listener,rx));
    let now=pneud::now_ms();let alert=AgentAlert{desktop:None,id:Id::new("aa".repeat(16))?,op:"show".into(),project:"Demo".into(),line1:"Review needed".into(),line2:None,emoji:None,thread:None,thread_ref:Some("thread-1/first".into()),suggest:None,due:None,created:now,expiry:now+43_200_000};
    let result:Result<()>=async {
        let mut injected=alert.clone();
        injected.desktop=Some(DesktopRoute{environment:"other".into(),targets:vec![Hash::new("b".repeat(64))?],chime:None});
        let result=ipc::request(&h.core.paths.socket,Command::AgentAlert{alert:injected,wait_secs:0}).await?;assert_eq!(result["state"],"queued");
        // A negotiated phone sees the stored local route, a legacy phone sees no route.
        let mut tls=connect_alert_with_desktop(&h,&phone,true).await?;
        let mut expected=alert.clone();
        if cfg!(target_os="linux") {expected.desktop=Some(configured);}
        assert!(matches!(next(&mut tls).await?,Message::Alert(a) if a==expected));
        disconnect(&h,&phone,tls).await?;
        let mut tls=connect_alert(&h,&phone).await?;assert!(matches!(next(&mut tls).await?,Message::Alert(a) if a==alert));
        disconnect(&h,&phone,tls).await?;
        let mut tls=connect_alert(&h,&phone).await?;assert!(matches!(next(&mut tls).await?,Message::Alert(a) if a==alert));
        // A stale receipt must not discard this version's payload.
        write_frame(&mut tls,&Message::AlertState(AgentAlertState{seq:None,id:alert.id.clone(),created:now-1,state:"ringing".into(),until:None,day:None})).await?;
        assert!(matches!(next(&mut tls).await?,Message::Alert(_)));
        write_frame(&mut tls,&Message::AlertState(AgentAlertState{seq:None,id:alert.id.clone(),created:now,state:"snoozed".into(),until:Some(now+300_000),day:None})).await?;
        let outcome=ipc::request(&h.core.paths.socket,Command::AgentAlertStatus{id:alert.id.clone(),wait_secs:5}).await?;assert_eq!(outcome["state"],"snoozed");assert_eq!(outcome["until"],now+300_000);
        disconnect(&h,&phone,tls).await?;
        // While offline, a different matter in this thread replaces the snoozed alert.
        let mut replacement = alert.clone();
        replacement.id = Id::new("bb".repeat(16))?;
        replacement.thread_ref = Some("thread-1/second".into());
        ipc::request(&h.core.paths.socket, Command::AgentAlert {
            alert: replacement.clone(), wait_secs: 0,
        }).await?;
        let mut tls=connect_alert_with_desktop(&h,&phone,true).await?;
        assert!(matches!(next(&mut tls).await?,Message::Alert(a) if a.op=="withdraw" && a.id==alert.id && a.desktop.is_none()));
        write_frame(&mut tls,&Message::AlertState(AgentAlertState{seq:None,id:alert.id.clone(),created:now,state:"withdrawn".into(),until:None,day:None})).await?;
        replacement.desktop = expected.desktop;
        assert_eq!(next(&mut tls).await?, Message::Alert(replacement.clone()));
        ipc::request(&h.core.paths.socket, Command::AgentAlertWithdraw { id: replacement.id.clone() }).await?;
        assert!(matches!(next(&mut tls).await?, Message::Alert(a) if a.op=="withdraw" && a.id==replacement.id));
        disconnect(&h,&phone,tls).await?;Ok(())
    }.await;
    stop.send_replace(true);server.await??;h.stop().await?;result
}

#[tokio::test]
async fn agent_alert_large_backlog_keeps_receipts_and_ring_responsive()->Result<()> {
    let h=Harness::new().await?;let phone=h.phone("alert-backlog")?;drop(h.pair(&phone).await?);
    until(||h.core.connected_devices().is_empty()).await?;
    let (listener,_owner)=ipc::bind(&h.core.paths.socket)?;let (stop,rx)=tokio::sync::watch::channel(false);
    let server=tokio::spawn(ipc::serve(h.core.clone(),listener,rx));
    let result:Result<()>=async {
        let now=pneud::now_ms();
        // More than one 128-row poll and the 32-slot writer queue.
        for i in 0..140 {
            let alert=AgentAlert{desktop:None,id:Id::new(format!("{i:032x}"))?,op:"show".into(),project:"Test".into(),line1:"Test only".into(),line2:None,emoji:None,thread:None,thread_ref:None,suggest:Some("x".repeat(500)),due:None,created:now,expiry:now+43_200_000};
            ipc::request(&h.core.paths.socket,Command::AgentAlert{alert,wait_secs:0}).await?;
        }
        let mut tls=connect_alert(&h,&phone).await?;
        until(||h.core.ui_snapshot().phone_controls.get(&phone.identity.device_id).is_some_and(|p|p.connection.is_some())).await?;
        let connection=h.core.ui_snapshot().phone_controls[&phone.identity.device_id].connection.unwrap();
        ipc::request(&h.core.paths.socket,Command::Ring{device:phone.identity.device_id.clone(),connection,action:RingAction::Start}).await?;
        let mut seen=std::collections::HashSet::new();let mut ring=false;
        tokio::time::timeout(Duration::from_secs(10),async {
            while seen.len()<140 || !ring {
                match next(&mut tls).await? {
                    Message::Alert(a)=>{
                        seen.insert(a.id.clone());
                        write_frame(&mut tls,&Message::AlertState(AgentAlertState{seq:Some(1),id:a.id,created:a.created,state:"done".into(),until:None,day:None})).await?;
                    },
                    Message::Ring(_)=>{ring=true;write_frame(&mut tls,&Message::RingState(RingState{ringing:true})).await?;},
                    other=>anyhow::bail!("unexpected frame {other:?}"),
                }
            }
            Ok::<_,anyhow::Error>(())
        }).await??;
        until(||h.core.ui_snapshot().phone_controls[&phone.identity.device_id].ringing).await?;
        assert_eq!(ipc::request(&h.core.paths.socket,Command::AgentAlertStatus{id:Id::new(format!("{:032x}",139))?,wait_secs:5}).await?["state"],"done");
        disconnect(&h,&phone,tls).await?;Ok(())
    }.await;
    stop.send_replace(true);server.await??;h.stop().await?;result
}

/// Answers the next alert like the app, where a withdrawn copy never rings again.
async fn answer_alert(
    tls: &mut PhoneTls,
    withdrawn: &mut std::collections::HashSet<Id>,
) -> Result<AgentAlert> {
    let Message::Alert(alert) = next(tls).await? else {
        anyhow::bail!("expected ALERT");
    };
    if alert.op == "withdraw" {
        withdrawn.insert(alert.id.clone());
    }
    let rings = !withdrawn.contains(&alert.id);
    write_frame(
        tls,
        &Message::AlertState(AgentAlertState {
            seq: None,
            id: alert.id.clone(),
            created: alert.created,
            state: if rings { "snoozed" } else { "withdrawn" }.into(),
            until: rings.then_some(alert.created + 300_000),
            day: None,
        }),
    )
    .await?;
    Ok(alert)
}
#[tokio::test]
async fn agent_alert_rings_on_the_reinstalled_phone_that_replaces_its_owner() -> Result<()> {
    let h = Harness::new().await?;
    let (old, new) = (h.phone("before")?, h.phone("reinstalled")?);
    drop(h.pair(&old).await?);
    until(|| h.core.connected_devices().is_empty()).await?;
    let (listener, _owner) = ipc::bind(&h.core.paths.socket)?;
    let (stop, rx) = tokio::sync::watch::channel(false);
    let server = tokio::spawn(ipc::serve(h.core.clone(), listener, rx));
    let send = |alert: &AgentAlert| {
        let alert = alert.clone();
        let command = Command::AgentAlert {
            alert,
            wait_secs: 0,
        };
        ipc::request(&h.core.paths.socket, command)
    };
    let now = pneud::now_ms();
    let mut pending = AgentAlert {
        desktop: None,
        id: Id::new("aa".repeat(16))?,
        op: "show".into(),
        project: "Demo".into(),
        line1: "Still pending".into(),
        line2: None,
        emoji: None,
        thread: None,
        thread_ref: None,
        suggest: None,
        due: None,
        created: now,
        expiry: now + 43_200_000,
    };
    let result: Result<()> = async {
        send(&pending).await?;
        let mut tls = connect_alert(&h, &old).await?;
        let first = answer_alert(&mut tls, &mut Default::default()).await?;
        assert_eq!(first, pending);
        let status = || {
            let command = Command::AgentAlertStatus {
                id: pending.id.clone(),
                wait_secs: 5,
            };
            ipc::request(&h.core.paths.socket, command)
        };
        assert_eq!(status().await?["state"], "snoozed");
        disconnect(&h, &old, tls).await?;

        // The app unpaired without a connection, so this computer still knows it. The older
        // one says that it dropped its copy; this one can ring it again.
        drop(h.pair(&old).await?);
        until(|| h.core.connected_devices().is_empty()).await?;
        let mut tls = connect_alert(&h, &old).await?;
        let dropped = AgentAlertState {
            seq: None,
            id: pending.id.clone(),
            created: pending.created,
            state: "withdrawn".into(),
            until: None,
            day: None,
        };
        write_frame(&mut tls, &Message::AlertState(dropped)).await?;
        pending.created += 1;
        let offered = answer_alert(&mut tls, &mut Default::default()).await?;
        assert_eq!(offered, pending);
        assert_eq!(status().await?["state"], "snoozed");
        disconnect(&h, &old, tls).await?;

        // The reinstalled app pairs and connects before anyone answers the
        // replacement prompt. A later alert closes that first exchange.
        drop(h.pair(&new).await?);
        until(|| h.core.connected_devices().is_empty()).await?;
        let mut later = pending.clone();
        later.id = Id::new("bb".repeat(16))?;
        later.line1 = "Sent after pairing".into();
        send(&later).await?;
        let mut tls = connect_alert(&h, &new).await?;
        let (mut withdrawn, mut received) = (Default::default(), Vec::new());
        while !received.contains(&later) {
            received.push(answer_alert(&mut tls, &mut withdrawn).await?);
        }
        let offer = h.core.ui_snapshot().replacements.pop();
        let offer = offer.context("replacement offer")?;
        h.core.decide_replacement(offer.id, true, None).await?;
        received.push(answer_alert(&mut tls, &mut withdrawn).await?);
        pending.created += 1;
        let outcome = status().await?;
        assert_eq!(
            (received, &outcome["state"]),
            (vec![later, pending.clone()], &"snoozed".into())
        );

        pending.created += 1000;
        pending.line1 = "Updated after the change".into();
        send(&pending).await?;
        assert_eq!(answer_alert(&mut tls, &mut withdrawn).await?, pending);
        disconnect(&h, &new, tls).await
    }
    .await;
    stop.send_replace(true);
    server.await??;
    h.stop().await?;
    result
}
