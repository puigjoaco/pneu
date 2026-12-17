//! Durable urgent alerts; ALERT_STATE is the application receipt.
use super::*;
use rusqlite::{OptionalExtension, params};

// T3 supplies THREAD_ID/MATTER. Keep the full reference on the wire and in
// storage, including for older rows that predate thread-wide replacement.
pub(super) fn t3_thread_id(reference: &str) -> Option<&str> {
    let (thread, matter) = reference.rsplit_once('/')?;
    (!thread.is_empty()
        && !matter.trim().is_empty()
        && thread
            .bytes()
            .all(|c| c.is_ascii_alphanumeric() || matches!(c, b'-' | b'_' | b':' | b'%')))
    .then_some(thread)
}

fn superseded_alerts(tx: &rusqlite::Transaction<'_>, alert: &AgentAlert) -> Result<Vec<AgentAlert>> {
    let mut replaced = Vec::new();
    let Some(reference) = alert.thread_ref.as_deref() else {
        return Ok(replaced);
    };
    let thread = t3_thread_id(reference);
    let mut q = tx.prepare(
        "SELECT thread_ref,payload FROM agent_alerts WHERE thread_ref IS NOT NULL
         AND id!=? AND state NOT IN ('done','withdrawn','expired','calendar','calendar_update')",
    )?;
    let mut rows = q.query([alert.id.as_str()])?;
    while let Some(row) = rows.next()? {
        let other: String = row.get(0)?;
        if other == reference || thread.is_some_and(|id| t3_thread_id(&other) == Some(id)) {
            replaced.push(serde_json::from_str(&row.get::<_, String>(1)?)?);
        }
    }
    Ok(replaced)
}

pub(super) fn for_phone(mut alert: AgentAlert, route: Option<&DesktopRoute>) -> AgentAlert {
    if alert.op != "show" || alert.desktop.as_ref() != route {
        alert.desktop = None;
    }
    alert
}

impl Core {
    pub(super) fn desktop_route(&self) -> Option<&DesktopRoute> {
        #[cfg(target_os = "linux")]
        return self.desktop_alerts.as_ref().map(|desktop| &desktop.route);
        #[cfg(not(target_os = "linux"))]
        None
    }

    pub(crate) async fn agent_alert(&self, mut alert: AgentAlert) -> Result<serde_json::Value> {
        // Routing is a local opt-in, never a caller-supplied recipient list.
        alert.desktop = self.desktop_route().cloned();
        alert.validate()?;
        // Only the selected icon travels with the alert. A broken optional map
        // must never stop delivery of an otherwise valid urgent alert.
        if alert.emoji.is_none() {
            let path = self.paths.config.with_file_name("project-emojis.json");
            if let Ok(bytes) = tokio::fs::read(path).await
                && let Ok(mut icons) = serde_json::from_slice::<HashMap<String, String>>(&bytes)
            {
                alert.emoji = icons.remove(&alert.project);
                if alert.validate().is_err() {
                    alert.emoji = None;
                }
            }
        }
        let id = alert.id.clone();
        self.store.call(move |db| {
            let tx=db.transaction()?;
            tx.execute("UPDATE agent_alerts SET state='expired',result=NULL WHERE id=? AND state NOT IN ('done','withdrawn','expired','calendar') AND json_extract(payload,'$.expiry')<=?",params![alert.id.as_str(),crate::now_ms() as i64])?;
            let state:Option<String>=tx.query_row("SELECT state FROM agent_alerts WHERE id=?",[alert.id.as_str()],|r|r.get(0)).optional()?;
            ensure!(!matches!(state.as_deref(), Some("done" | "withdrawn" | "expired")), "alert already final");
            let previous:Option<String>=tx.query_row("SELECT payload FROM agent_alerts WHERE id=?",[alert.id.as_str()],|r|r.get(0)).optional()?;
            if let Some(previous)=previous {
                let previous:AgentAlert=serde_json::from_str(&previous)?;
                if previous==alert {tx.commit()?;return Ok(());}
                ensure!(alert.created>previous.created,"an update must have a newer creation/revision timestamp");
            }
            // An edit to an existing Calendar event still needs delivery, but
            // must neither replace a pending alarm nor be withdrawn by one.
            let calendar_edit = matches!(state.as_deref(), Some("calendar" | "calendar_update"));
            if alert.op == "show" && alert.expiry > crate::now_ms() && !calendar_edit {
                for mut old in superseded_alerts(&tx, &alert)? {
                    old.op = "withdraw".into();
                    tx.execute("UPDATE agent_alerts SET payload=?,state='withdrawn',result=NULL WHERE id=?",params![serde_json::to_string(&old)?,old.id.as_str()])?;
                    tx.execute("DELETE FROM agent_alert_receipts WHERE id=?",[old.id.as_str()])?;
                }
            }
            let queued = if calendar_edit { "calendar_update" } else { "queued" };
            tx.execute(
                "INSERT INTO agent_alerts(id,thread_ref,payload,state) VALUES(?,?,?,?)
                 ON CONFLICT(id) DO UPDATE SET payload=excluded.payload,thread_ref=excluded.thread_ref,
                 state=excluded.state,result=NULL",
                params![alert.id.as_str(),alert.thread_ref,serde_json::to_string(&alert)?,queued],
            )?;
            tx.execute("DELETE FROM agent_alert_receipts WHERE id=?",[alert.id.as_str()])?;tx.commit()?;Ok(())
        }).await?;
        self.agent_alert_status(id).await
    }
    pub(crate) async fn agent_alert_withdraw(&self, id: Id) -> Result<serde_json::Value> {
        let key = id.clone();
        self.store.call(move |db| {
            let tx=db.transaction()?;let payload:String=tx.query_row("SELECT payload FROM agent_alerts WHERE id=?",[key.as_str()],|r|r.get(0)).optional()?.context("unknown alert id")?;
            let mut alert:AgentAlert=serde_json::from_str(&payload)?;alert.op="withdraw".into();
            let changed=tx.execute("UPDATE agent_alerts SET payload=?,state='withdrawn',result=NULL WHERE id=? AND state NOT IN ('done','withdrawn')",params![serde_json::to_string(&alert)?,key.as_str()])?;
            if changed>0 {tx.execute("DELETE FROM agent_alert_receipts WHERE id=?",[key.as_str()])?;}tx.commit()?;Ok(())
        }).await?;
        self.agent_alert_status(id).await
    }
    pub(crate) async fn agent_alert_status(&self, id: Id) -> Result<serde_json::Value> {
        self.store.call(move |db| {
            db.execute("UPDATE agent_alerts SET state='expired',result=NULL WHERE id=? AND state NOT IN ('done','withdrawn','expired','calendar') AND json_extract(payload,'$.expiry')<=?",params![id.as_str(),crate::now_ms() as i64])?;
            let row:Option<(String,Option<String>)>=db.query_row("SELECT state,result FROM agent_alerts WHERE id=?",[id.as_str()],|r|Ok((r.get(0)?,r.get(1)?))).optional()?;
            let (state,result)=row.context("unknown alert id")?;
            let state = if state == "calendar_update" { "queued" } else { &state };
            let v=result.map(|s|serde_json::from_str(&s)).transpose()?.unwrap_or_else(||serde_json::json!({"id":id,"state":state}));Ok(v)
        }).await
    }
    pub(crate) async fn agent_alert_wait(&self, id: Id, seconds: u64) -> Result<serde_json::Value> {
        ensure!(seconds <= 300, "wait exceeds 300 seconds");
        let end = Instant::now() + Duration::from_secs(seconds);
        loop {
            let v = self.agent_alert_status(id.clone()).await?;
            if matches!(
                v["state"].as_str(),
                Some("snoozed" | "calendar" | "done" | "withdrawn" | "expired")
            ) {
                return Ok(v);
            }
            if Instant::now() >= end {
                return Ok(serde_json::json!({"id":id,"state":v["state"],"status":"timeout"}));
            }
            tokio::time::sleep(Duration::from_millis(250)).await;
        }
    }
    pub(super) async fn outgoing_agent_alerts(&self, peer: Id) -> Result<Vec<AgentAlert>> {
        let now = crate::now_ms();
        self.store.call(move |db| {
            let mut q=db.prepare("SELECT a.payload,a.state,(SELECT peer FROM agent_alert_authority WHERE id=a.id) FROM agent_alerts a WHERE (a.state NOT IN ('done','calendar','expired') OR EXISTS(SELECT 1 FROM agent_alert_authority owner WHERE owner.id=a.id AND owner.peer!=?1)) AND NOT EXISTS(SELECT 1 FROM agent_alert_receipts r WHERE r.id=a.id AND r.peer=?1) ORDER BY a.rowid LIMIT 128")?;
            let rows=q.query_map([peer.as_str()],|r|Ok((r.get::<_,String>(0)?,r.get::<_,String>(1)?,r.get::<_,Option<String>>(2)?)))?.collect::<rusqlite::Result<Vec<_>>>()?;drop(q);let mut out=vec![];
            for (row,state,authority) in rows {let mut alert:AgentAlert=serde_json::from_str(&row)?;
                if state=="withdrawn" || authority.as_deref().is_some_and(|owner|owner!=peer.as_str()){alert.op="withdraw".into();}
                if alert.expiry<=now && alert.op=="show" {db.execute("UPDATE agent_alerts SET state='expired',result=NULL WHERE id=? AND state NOT IN ('done','withdrawn','calendar')",[alert.id.as_str()])?;continue;}
                out.push(alert);
            }Ok(out)
        }).await
    }
    pub(super) async fn receive_agent_alert_state(
        &self,
        peer: Id,
        state: AgentAlertState,
    ) -> Result<()> {
        state.validate()?;
        self.store
            .call(move |db| {
                let tx = db.transaction()?;
                let payload: Option<String> = tx
                    .query_row(
                        "SELECT payload FROM agent_alerts WHERE id=?",
                        [state.id.as_str()],
                        |r| r.get(0),
                    )
                    .optional()?;
                if let Some(payload) = payload {
                    let alert: AgentAlert = serde_json::from_str(&payload)?;
                    if alert.created != state.created
                        || alert.op == "withdraw"
                            && !matches!(state.state.as_str(), "withdrawn" | "done" | "expired")
                    {
                        return Ok(());
                    }
                    let prior_authority:Option<String>=tx.query_row("SELECT peer FROM agent_alert_authority WHERE id=?",[state.id.as_str()],|r|r.get(0)).optional()?;
                    let previous:Option<String>=tx.query_row("SELECT result FROM agent_alerts WHERE id=?",[state.id.as_str()],|r|r.get(0))?;
                    let previous=previous.map(|raw|serde_json::from_str::<AgentAlertState>(&raw)).transpose()?;
                    // Older builds did not store the result's author. If several phones
                    // had ACKed it, preserve its final outcome until a final receipt binds
                    // an owner; an unrelated counter cannot be interpreted as Undo.
                    if prior_authority.is_none() && previous.as_ref().is_some_and(|old|
                        matches!(old.state.as_str(),"done"|"withdrawn"|"expired") && old.state!=state.state
                    ){return Ok(());}
                    // The first valid ACK binds this alert to one phone, across updates/restarts.
                    // Independent phone counters must never share an outcome/sequence domain.
                    tx.execute("INSERT OR IGNORE INTO agent_alert_authority VALUES(?,?)",params![state.id.as_str(),peer.as_str()])?;
                    let authority:String=tx.query_row("SELECT peer FROM agent_alert_authority WHERE id=?",[state.id.as_str()],|r|r.get(0))?;
                    if authority!=peer.as_str() {
                        // Other copies are withdrawn by outgoing_agent_alerts. Their terminal
                        // receipts acknowledge only that cleanup, never the authoritative result.
                        if matches!(state.state.as_str(),"withdrawn"|"done"|"expired") {
                            tx.execute("INSERT OR IGNORE INTO agent_alert_receipts VALUES(?,?)",params![state.id.as_str(),peer.as_str()])?;
                        }
                        tx.commit()?;
                        return Ok(());
                    }
                    if let Some(previous) = previous.filter(|_|prior_authority.is_some()) {
                        // State sequence belongs to the phone's durable row, across content revisions.
                        // Only a strictly newer phone transition (e.g. explicit Undo) may reopen it.
                        if state.seq.zip(previous.seq).is_some_and(|(new, old)| new <= old)
                            || previous.seq.is_some() && state.seq.is_none()
                            || matches!(previous.state.as_str(), "done" | "withdrawn" | "expired")
                                && !state.seq.zip(previous.seq).is_some_and(|(new, old)| new > old)
                        { return Ok(()); }
                    }
                    tx.execute(
                        "INSERT OR IGNORE INTO agent_alert_receipts VALUES(?,?)",
                        params![state.id.as_str(), peer.as_str()],
                    )?;
                    tx.execute(
                        "UPDATE agent_alerts SET state=?,result=? WHERE id=?",
                        params![
                            state.state,
                            serde_json::to_string(&state)?,
                            state.id.as_str()
                        ],
                    )?;
                }
                tx.commit()?;
                Ok(())
            })
            .await
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    use crate::actions::PcActions;
    struct Silent;
    #[async_trait::async_trait]
    impl PcActions for Silent {
        async fn clipboard_text(&self, _: &str) -> Result<()> {
            Ok(())
        }
        async fn clipboard_image(&self, _: &std::path::Path, _: &str) -> Result<()> {
            Ok(())
        }
        async fn open(&self, _: &std::path::Path) -> Result<()> {
            Ok(())
        }
        async fn notify(&self, _: &std::path::Path, _: &str) -> Result<()> {
            Ok(())
        }
        async fn notify_text(&self, _: &str) -> Result<()> {
            Ok(())
        }
    }
    fn alert(thread: Option<&str>) -> AgentAlert {
        let now = crate::now_ms();
        AgentAlert {
            desktop: None,
            id: Id::new(crate::random_hex(16)).unwrap(),
            op: "show".into(),
            project: "Demo".into(),
            line1: "Review needed".into(),
            line2: None,
            emoji: None,
            thread: None,
            thread_ref: thread.map(str::to_owned),
            suggest: None,
            due: None,
            created: now,
            expiry: now + 43_200_000,
        }
    }
    async fn fixture() -> Result<(tempfile::TempDir, Arc<Core>, Id)> {
        let dir = crate::test_support::scratch()?;
        let paths = Paths {
            data: dir.path().join("data"),
            cache: dir.path().join("cache"),
            config: dir.path().join("config.toml"),
            socket: dir.path().join("socket"),
        };
        let core = Core::new(
            paths,
            Config {
                save_path: dir.path().join("saved"),
                ..Config::default()
            },
            Arc::new(Silent),
        )
        .await?;
        let peer = Id::new(crate::random_hex(16))?;
        Ok((dir, core, peer))
    }
    #[tokio::test]
    async fn agent_alert_uses_only_the_matching_project_emoji_unless_explicit() -> Result<()> {
        let (_dir, core, peer) = fixture().await?;
        let path = core.paths.config.with_file_name("project-emojis.json");
        std::fs::write(&path, r#"{"Demo":"⚖️","Other":"📦","Bad":" "}"#)?;
        let mut explicit = alert(None);
        explicit.emoji = Some("📅".into());
        core.agent_alert(alert(None)).await?;
        core.agent_alert(explicit).await?;
        let mut bad = alert(None);
        bad.project = "Bad".into();
        core.agent_alert(bad).await?;
        std::fs::write(path, "{")?;
        core.agent_alert(alert(None)).await?;
        let out = core.outgoing_agent_alerts(peer).await?;
        assert_eq!(
            out.iter().map(|a| a.emoji.as_deref()).collect::<Vec<_>>(),
            [Some("⚖️"), Some("📅"), None, None]
        );
        Ok(())
    }

    #[tokio::test]
    async fn agent_alert_only_forwards_the_configured_unchanged_route() -> Result<()> {
        let (_dir, core, peer) = fixture().await?;
        let mut a = alert(None);
        let route = DesktopRoute {
            environment: "env-1".into(),
            targets: vec![Hash::new("a".repeat(64))?],
            chime: None,
        };
        a.desktop = Some(route.clone());
        // IPC cannot add recipients to a computer with desktop routing disabled.
        core.agent_alert(a.clone()).await?;
        assert!(core.outgoing_agent_alerts(peer).await?[0].desktop.is_none());
        let mut changed = route.clone();
        changed.targets.clear();
        assert_eq!(for_phone(a.clone(), Some(&route)), a);
        assert!(for_phone(a.clone(), Some(&changed)).desktop.is_none());
        assert!(for_phone(a.clone(), None).desktop.is_none());
        a.op = "withdraw".into();
        assert!(for_phone(a, Some(&route)).desktop.is_none());
        Ok(())
    }

    #[tokio::test]
    async fn agent_alert_replaces_only_the_same_t3_thread_across_restart() -> Result<()> {
        let (_dir, core, peer) = fixture().await?;
        let mut first = alert(Some("mcp:launch:one%3A_1/first"));
        first.thread = Some("Review".into());
        core.agent_alert(first.clone()).await?;
        let receipt = AgentAlertState {
            id: first.id.clone(),
            created: first.created,
            state: "snoozed".into(),
            until: Some(first.created + 300_000),
            day: None,
            seq: Some(1),
        };
        core.receive_agent_alert_state(peer.clone(), receipt.clone())
            .await?;
        let mut other = alert(Some("mcp:launch:one%3A_10/first"));
        other.thread = first.thread.clone();
        core.agent_alert(other.clone()).await?;
        let mut newest = alert(Some("mcp:launch:one%3A_1/second"));
        newest.thread = Some("Renamed".into());
        core.agent_alert(newest.clone()).await?;

        // A late receipt must not cancel the pending withdrawal on reconnect.
        core.receive_agent_alert_state(peer.clone(), receipt)
            .await?;
        let paths = core.paths.clone();
        let config = core.config();
        core.shutdown_actions().await?;
        drop(core);
        let core = Core::new(paths, config, Arc::new(Silent)).await?;
        assert_eq!(
            core.agent_alert_status(first.id.clone()).await?["state"],
            "withdrawn"
        );
        assert_eq!(
            core.agent_alert_status(other.id.clone()).await?["state"],
            "queued"
        );
        assert!(core.agent_alert(first.clone()).await.is_err());
        first.op = "withdraw".into();
        assert_eq!(
            core.outgoing_agent_alerts(peer).await?,
            vec![first, other, newest]
        );
        core.shutdown_actions().await?;
        Ok(())
    }

    #[tokio::test]
    async fn agent_alert_preserves_closed_alerts_and_unrelated_references() -> Result<()> {
        let (_dir, core, peer) = fixture().await?;
        for state in ["done", "calendar"] {
            let old = alert(Some(&format!("import:codex:123/{state}")));
            core.agent_alert(old.clone()).await?;
            core.receive_agent_alert_state(
                peer.clone(),
                AgentAlertState {
                    id: old.id,
                    created: old.created,
                    state: state.into(),
                    seq: Some(1),
                    until: None,
                    day: (state == "calendar").then(|| "2026-12-17".into()),
                },
            )
            .await?;
        }
        let mut expected = Vec::new();
        for reference in [
            None,
            Some("import:codex:123"),
            Some("import:codex:123/a/b"),
            Some("import:codex:123/"),
            Some("import:codex:123/current"),
        ] {
            let a = alert(reference);
            core.agent_alert(a.clone()).await?;
            expected.push(a);
        }
        let mut expired = alert(Some("import:codex:123/late"));
        expired.created = 1;
        expired.expiry = 2;
        core.agent_alert(expired).await?;
        assert_eq!(core.outgoing_agent_alerts(peer).await?, expected);
        core.shutdown_actions().await?;
        Ok(())
    }

    #[tokio::test]
    async fn agent_alert_calendar_revisions_do_not_replace_or_get_replaced() -> Result<()> {
        let (_dir, core, peer) = fixture().await?;
        let mut saved = alert(Some("thread/event"));
        let mut receipt = AgentAlertState {
            id: saved.id.clone(),
            created: saved.created,
            state: "calendar".into(),
            day: Some("2026-12-17".into()),
            until: None,
            seq: Some(1),
        };
        core.agent_alert(saved.clone()).await?;
        core.receive_agent_alert_state(peer.clone(), receipt.clone())
            .await?;
        let pending = alert(Some("thread/pending"));
        core.agent_alert(pending.clone()).await?;
        // Multiple updates while the phone is offline must still target the event.
        for _ in 0..2 {
            saved.created += 1;
            assert_eq!(core.agent_alert(saved.clone()).await?["state"], "queued");
            assert_eq!(
                core.agent_alert_status(pending.id.clone()).await?["state"],
                "queued"
            );
        }
        let latest = alert(Some("thread/latest"));
        core.agent_alert(latest.clone()).await?;
        let mut withdrawn = pending;
        withdrawn.op = "withdraw".into();
        assert_eq!(
            core.outgoing_agent_alerts(peer.clone()).await?,
            vec![saved.clone(), withdrawn, latest]
        );
        receipt.created = saved.created;
        receipt.seq = Some(2);
        core.receive_agent_alert_state(peer, receipt).await?;
        assert_eq!(
            core.agent_alert_status(saved.id).await?["state"],
            "calendar"
        );
        core.shutdown_actions().await?;
        Ok(())
    }

    #[tokio::test]
    async fn agent_alert_queue_ack_replace_withdraw_and_expiry() -> Result<()> {
        let (_dir, core, peer) = fixture().await?;
        let a = alert(Some("opaque"));
        core.agent_alert(a.clone()).await?;
        assert_eq!(
            core.outgoing_agent_alerts(peer.clone()).await?,
            vec![a.clone()]
        );
        core.receive_agent_alert_state(
            peer.clone(),
            AgentAlertState {
                seq: None,
                id: a.id.clone(),
                created: a.created,
                state: "ringing".into(),
                until: None,
                day: None,
            },
        )
        .await?;
        assert!(core.outgoing_agent_alerts(peer.clone()).await?.is_empty());
        let b = alert(Some("opaque"));
        core.agent_alert(b.clone()).await?;
        assert_eq!(
            core.agent_alert_status(a.id.clone()).await?["state"],
            "withdrawn"
        );
        let out = core.outgoing_agent_alerts(peer.clone()).await?;
        assert_eq!(out.len(), 2);
        assert_eq!(out[0].op, "withdraw");
        core.agent_alert_withdraw(b.id.clone()).await?;
        core.receive_agent_alert_state(
            peer.clone(),
            AgentAlertState {
                seq: None,
                id: b.id.clone(),
                created: b.created,
                state: "ringing".into(),
                until: None,
                day: None,
            },
        )
        .await?;
        assert_eq!(
            core.agent_alert_status(b.id.clone()).await?["state"],
            "withdrawn"
        );
        assert!(
            core.outgoing_agent_alerts(peer.clone())
                .await?
                .iter()
                .any(|a| a.id == b.id)
        );
        core.receive_agent_alert_state(
            peer.clone(),
            AgentAlertState {
                seq: None,
                id: b.id.clone(),
                created: b.created,
                state: "withdrawn".into(),
                until: None,
                day: None,
            },
        )
        .await?;
        assert!(
            !core
                .outgoing_agent_alerts(peer)
                .await?
                .iter()
                .any(|a| a.id == b.id)
        );
        let mut old = alert(None);
        old.created = 1;
        old.expiry = 2;
        core.agent_alert(old.clone()).await?;
        assert_eq!(
            core.agent_alert_status(old.id.clone()).await?["state"],
            "expired"
        );
        old.created = crate::now_ms();
        old.expiry = old.created + 1000;
        assert!(core.agent_alert(old).await.is_err());
        let c = alert(None);
        core.agent_alert(c.clone()).await?;
        for outcome in ["done", "ringing"] {
            core.receive_agent_alert_state(
                Id::new("cc".repeat(16))?,
                AgentAlertState {
                seq: None,
                    id: c.id.clone(),
                    created: c.created,
                    state: outcome.into(),
                    until: None,
                    day: None,
                },
            )
            .await?;
            assert_eq!(
                core.agent_alert_status(c.id.clone()).await?["state"],
                "done"
            );
        }
        core.agent_alert_withdraw(c.id.clone()).await?;
        core.receive_agent_alert_state(
            Id::new("cc".repeat(16))?,
            AgentAlertState {
                seq: None,
                id: c.id.clone(),
                created: c.created,
                state: "done".into(),
                until: None,
                day: None,
            },
        )
        .await?;
        assert_eq!(core.agent_alert_status(c.id).await?["state"], "done");
        core.shutdown_actions().await?;
        Ok(())
    }
    #[tokio::test]
    async fn agent_alert_offline_final_acknowledges_new_revision_and_orders_phone_undo() -> Result<()> {
        let (_dir,core,peer)=fixture().await?;
        let a=alert(None); core.agent_alert(a.clone()).await?;
        let mut update=a.clone();update.created+=1;update.expiry+=1;
        core.agent_alert(update.clone()).await?;
        // Offline Done for A is not an ACK for B; the phone retains Done but
        // acknowledges B using its highest durably observed revision.
        let mut receipt=AgentAlertState {id:a.id.clone(),created:a.created,seq:Some(2),state:"done".into(),until:None,day:None};
        core.receive_agent_alert_state(peer.clone(),receipt.clone()).await?;
        assert_eq!(core.outgoing_agent_alerts(peer.clone()).await?.len(),1);
        receipt.created=update.created;receipt.seq=Some(3);
        core.receive_agent_alert_state(peer.clone(),receipt.clone()).await?;
        assert!(core.outgoing_agent_alerts(peer.clone()).await?.is_empty());
        assert_eq!(core.agent_alert_wait(a.id.clone(),0).await?["state"],"done");
        // Delayed state cannot overwrite Done, but explicit newer phone Undo can.
        let mut stale=receipt.clone();stale.seq=Some(2);stale.state="ringing".into();
        core.receive_agent_alert_state(peer.clone(),stale.clone()).await?;
        assert_eq!(core.agent_alert_status(a.id.clone()).await?["state"],"done");
        stale.seq=Some(4);core.receive_agent_alert_state(peer.clone(),stale).await?;
        assert_eq!(core.agent_alert_status(a.id.clone()).await?["state"],"ringing");
        core.agent_alert_withdraw(a.id.clone()).await?;
        receipt.seq=Some(5);core.receive_agent_alert_state(peer.clone(),receipt).await?;
        assert!(core.outgoing_agent_alerts(peer.clone()).await?.is_empty());
        assert_eq!(core.agent_alert_status(a.id).await?["state"],"done");
        core.shutdown_actions().await?;Ok(())
    }
    #[tokio::test]
    async fn agent_alert_first_phone_authority_survives_other_counters_and_restart() -> Result<()> {
        let (_dir,core,owner)=fixture().await?;
        let other=Id::new("bb".repeat(16))?;let a=alert(None);
        let state=|name:&str,seq|AgentAlertState{id:a.id.clone(),created:a.created,seq:Some(seq),state:name.into(),until:None,day:None};
        core.agent_alert(a.clone()).await?;
        core.receive_agent_alert_state(owner.clone(),state("ringing",2)).await?;
        core.receive_agent_alert_state(other.clone(),state("ringing",100)).await?;
        assert_eq!(core.agent_alert_status(a.id.clone()).await?["seq"],2);
        let secondary=core.outgoing_agent_alerts(other.clone()).await?;
        assert_eq!(secondary.len(),1);assert_eq!(secondary[0].op,"withdraw");
        core.receive_agent_alert_state(owner.clone(),state("done",3)).await?;
        core.receive_agent_alert_state(other.clone(),state("ringing",1000)).await?;
        assert_eq!(core.agent_alert_status(a.id.clone()).await?["state"],"done");
        // Equal counters on another phone still ACK its withdrawal, not shared state.
        core.receive_agent_alert_state(other.clone(),state("withdrawn",3)).await?;
        assert!(core.outgoing_agent_alerts(other.clone()).await?.is_empty());
        core.receive_agent_alert_state(owner.clone(),state("ringing",4)).await?;
        assert_eq!(core.agent_alert_status(a.id.clone()).await?["state"],"ringing");
        core.receive_agent_alert_state(owner.clone(),state("done",5)).await?;
        let paths=core.paths.clone();let config=core.config();core.shutdown_actions().await?;drop(core);
        let core=Core::new(paths,config,Arc::new(Silent)).await?;
        core.receive_agent_alert_state(other,state("ringing",10_000)).await?;
        assert_eq!(core.agent_alert_status(a.id.clone()).await?["state"],"done");
        core.receive_agent_alert_state(owner,state("ringing",6)).await?;
        assert_eq!(core.agent_alert_status(a.id.clone()).await?["state"],"ringing");
        let legacy=alert(None);core.agent_alert(legacy.clone()).await?;
        let old=AgentAlertState{id:legacy.id.clone(),created:legacy.created,seq:Some(5),state:"done".into(),until:None,day:None};
        let raw=serde_json::to_string(&old)?;let legacy_id=legacy.id.clone();
        core.store.call(move |db|{db.execute("UPDATE agent_alerts SET state='done',result=? WHERE id=?",params![raw,legacy_id.as_str()])?;Ok(())}).await?;
        let mut unrelated=old.clone();unrelated.state="ringing".into();unrelated.seq=Some(99);
        core.receive_agent_alert_state(Id::new("dd".repeat(16))?,unrelated).await?;
        assert_eq!(core.agent_alert_status(legacy.id.clone()).await?["state"],"done");
        // A same-outcome receipt establishes the new counter domain, even if equal.
        let legacy_owner=Id::new("ee".repeat(16))?;
        core.receive_agent_alert_state(legacy_owner.clone(),old.clone()).await?;
        let mut undo=old;undo.state="ringing".into();undo.seq=Some(6);
        core.receive_agent_alert_state(legacy_owner,undo).await?;
        assert_eq!(core.agent_alert_status(legacy.id).await?["state"],"ringing");
        core.shutdown_actions().await?;Ok(())
    }
    #[tokio::test]
    async fn agent_alert_repeated_acknowledged_withdrawal_keeps_receipt() -> Result<()> {
        let (_dir,core,peer)=fixture().await?;let a=alert(None);
        core.agent_alert(a.clone()).await?;core.agent_alert_withdraw(a.id.clone()).await?;
        core.receive_agent_alert_state(peer.clone(),AgentAlertState{id:a.id.clone(),created:a.created,seq:Some(2),state:"withdrawn".into(),until:None,day:None}).await?;
        for _ in 0..3 {
            core.agent_alert_withdraw(a.id.clone()).await?;
            assert!(core.outgoing_agent_alerts(peer.clone()).await?.is_empty());
            assert_eq!(core.agent_alert_status(a.id.clone()).await?["seq"],2);
        }
        core.shutdown_actions().await?;Ok(())
    }
    #[tokio::test]
    async fn agent_alert_outcome_wait_and_persistence() -> Result<()> {
        let (_dir, core, peer) = fixture().await?;
        let a = alert(None);
        core.agent_alert(a.clone()).await?;
        assert_eq!(
            core.agent_alert_wait(a.id.clone(), 0).await?["status"],
            "timeout"
        );
        core.receive_agent_alert_state(
            peer,
            AgentAlertState {
                seq: None,
                id: a.id.clone(),
                created: a.created,
                state: "calendar".into(),
                until: None,
                day: Some("2026-12-11".into()),
            },
        )
        .await?;
        assert_eq!(
            core.agent_alert_wait(a.id.clone(), 1).await?["day"],
            "2026-12-11"
        );
        let paths = core.paths.clone();
        let config = core.config();
        core.shutdown_actions().await?;
        drop(core);
        let core = Core::new(paths, config, Arc::new(Silent)).await?;
        assert_eq!(core.agent_alert_status(a.id).await?["state"], "calendar");
        core.shutdown_actions().await?;
        Ok(())
    }
}
