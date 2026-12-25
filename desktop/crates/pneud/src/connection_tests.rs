// Accept loop, inbound room, provisional handshakes and received names.
async fn eventually(check: impl Fn() -> bool) -> Result<()> {
    tokio::time::timeout(Duration::from_secs(5), async {
        while !check() {
            tokio::time::sleep(Duration::from_millis(5)).await;
        }
    })
    .await?;
    Ok(())
}
async fn answers(connection: &mut crate::client::PhoneConnection) -> Result<()> {
    let ping = Ping {
        nonce: Nonce::new(crate::random_hex(8))?,
    };
    connection.write(&Message::Ping(ping.clone())).await?;
    while connection.read(Duration::from_secs(5)).await? != Message::Pong(ping.clone()) {}
    Ok(())
}
/// Without the count, because how many repeats reach the first line depends on timing.
fn error_lines(events: &mut broadcast::Receiver<Event>, start: &str) -> Vec<String> {
    std::iter::from_fn(|| events.try_recv().ok())
        .filter_map(|event| match event {
            Event::Error { message, .. } if message.starts_with(start) => {
                Some(message.split(" (").next().unwrap_or_default().to_owned())
            }
            _ => None,
        })
        .collect()
}

#[test]
fn inbound_room_is_shared_between_sources_and_returned_on_drop() {
    let ingress = Arc::new(Semaphore::new(ADMISSION_LIMIT));
    let mut waiting = Waiting::default();
    let mut admit = |address: String| waiting.admit(&ingress, address.parse().unwrap());
    // An IPv4 host is the same source when a dual-stack listener reports it.
    let spellings = ["192.0.2.1", "::ffff:192.0.2.1"];
    let mut ipv4: Vec<_> = (0..ADMISSION_LIMIT)
        .filter_map(|n| admit(spellings[n % 2].into()))
        .collect();
    assert_eq!(ipv4.len(), SOURCE_ADMISSION_LIMIT);
    let ipv6: Vec<_> = (0..ADMISSION_LIMIT)
        .filter_map(|n| admit(format!("2001:db8::{n:x}")))
        .collect();
    assert_eq!(ipv6.len(), IPV6_ADMISSION_LIMIT);
    assert!(admit("192.0.2.2".into()).is_some());
    ipv4.pop();
    ipv4.push(admit(spellings[1].into()).expect("room returned to its source"));
    assert!(admit(spellings[0].into()).is_none());
    drop((ipv4, ipv6));
    assert_eq!(ingress.available_permits(), ADMISSION_LIMIT);
}

// macOS answers only on 127.0.0.1, so it has no second source to connect from.
#[cfg(not(target_os = "macos"))]
#[tokio::test]
async fn a_paired_phone_gets_in_while_another_source_holds_its_room() -> Result<()> {
    let (dir, core, _) = fixture(Arc::new(NoActions)).await?;
    let listener = crate::net::listen(0).await?;
    let address = SocketAddr::from(([127, 0, 0, 1], listener.local_addr()?.port()));
    let server = tokio::spawn(core.clone().serve(listener, false));
    let phone = crate::client::Phone::new(dir.path().join("phone"))?;
    let invitation = core
        .start_pairing_with_addresses(vec![address.to_string()])
        .await?;
    drop(phone.pair(&invitation).await?);
    let mut events = core.subscribe();
    // The second round needs the room that the first one gave back.
    for _ in 0..2 {
        let mut silent = Vec::new();
        for _ in 0..ADMISSION_LIMIT {
            let socket = tokio::net::TcpSocket::new_v4()?;
            socket.bind("127.0.0.2:0".parse()?)?;
            silent.push(socket.connect(address).await?);
        }
        // Accepted in order, so after all of the silent ones.
        answers(&mut phone.reconnect().await?).await?;
        assert_eq!(
            core.ingress.available_permits(),
            ADMISSION_LIMIT - SOURCE_ADMISSION_LIMIT
        );
        drop(silent);
        eventually(|| core.ingress.available_permits() == ADMISSION_LIMIT).await?;
    }
    assert_eq!(
        error_lines(&mut events, "connection refused"),
        ["connection refused: too many are waiting for admission"],
        "one line a minute, however many were refused"
    );
    core.request_shutdown();
    tokio::time::timeout(Duration::from_secs(5), server).await???;
    Ok(())
}

#[tokio::test]
async fn accept_errors_are_reported_and_do_not_stop_the_daemon() -> Result<()> {
    let (dir, core, _) = fixture(Arc::new(NoActions)).await?;
    let mut events = core.subscribe();
    // Connections aborted in the queue cost no wait: with one, these would
    // take more than a minute.
    core.store.fail_next("accept_aborted", 1000);
    core.store.fail_next("accept", 2);
    let listener = TcpListener::bind("127.0.0.1:0").await?;
    let address = listener.local_addr()?.to_string();
    let server = tokio::spawn(core.clone().serve(listener, false));
    let phone = crate::client::Phone::new(dir.path().join("phone"))?;
    let invitation = core.start_pairing_with_addresses(vec![address]).await?;
    let mut connection = phone.pair(&invitation).await?;
    answers(&mut connection).await?;
    // A failure that lasts is retried slowly and leaves sessions alone.
    let started = std::time::Instant::now();
    core.store.fail_next("accept", usize::MAX);
    eventually(|| core.store.faults_remaining("accept") < usize::MAX).await?;
    tokio::time::sleep(ACCEPT_RETRY * 3).await;
    answers(&mut connection).await?;
    let attempts = usize::MAX - core.store.faults_remaining("accept");
    let allowed = started.elapsed().as_millis() / ACCEPT_RETRY.as_millis() + 1;
    assert!(attempts as u128 <= allowed, "{attempts} > {allowed}");
    let mut lines = error_lines(&mut events, "accepting connections failed");
    lines.sort();
    assert_eq!(
        lines,
        [
            "accepting connections failed: connection aborted",
            "accepting connections failed: other error"
        ]
    );
    core.request_shutdown();
    tokio::time::timeout(Duration::from_secs(5), server).await???;
    Ok(())
}

#[tokio::test]
async fn only_an_unpaired_dialer_gets_short_handshake_waits() -> Result<()> {
    let (dir, core, _) = fixture(Arc::new(NoActions)).await?;
    let listener = TcpListener::bind("127.0.0.1:0").await?;
    let address = listener.local_addr()?;
    let server = tokio::spawn(core.clone().serve(listener, false));
    let paired = crate::client::Phone::new(dir.path().join("paired"))?;
    let unpaired = crate::client::Phone::new(dir.path().join("unpaired"))?;
    let addresses = vec![address.to_string()];
    let invitation = core.start_pairing_with_addresses(addresses.clone()).await?;
    drop(paired.pair(&invitation).await?);
    core.start_pairing_with_addresses(addresses).await?;
    let connect = async |phone: &crate::client::Phone| -> Result<TlsStream<TcpStream>> {
        let config = crate::tls::client_config(&phone.identity, core.identity.fingerprint.clone())?;
        let name = rustls::pki_types::ServerName::try_from("pneu.local")?;
        let stream = TcpStream::connect(address).await?;
        let connector = tokio_rustls::TlsConnector::from(Arc::new(config));
        Ok(connector.connect(name, stream).await?.into())
    };
    let hello = |phone: &crate::client::Phone| {
        Message::Hello(Hello {
            device_id: phone.identity.device_id.clone(),
            role: None,
            setup: None,
            capabilities: vec!["clipboard_text".into()],
            ..core.computer_hello()
        })
    };
    for says_hello in [false, true] {
        let mut known = connect(&paired).await?;
        core.admission.lock().unwrap().last_unknown = None;
        let mut unknown = connect(&unpaired).await?;
        eventually(|| core.provisional.load(Ordering::SeqCst)).await?;
        if says_hello {
            write_frame(&mut unknown, &hello(&unpaired)).await?;
            assert!(matches!(
                read_frame(&mut unknown).await?,
                Some(Message::Hello(_))
            ));
        }
        tokio::time::pause();
        tokio::time::advance(Duration::from_millis(3100)).await;
        tokio::time::resume();
        let answer = tokio::time::timeout(Duration::from_secs(2), read_frame(&mut unknown));
        assert!(matches!(
            answer.await.context("provisional slot still held")??,
            Some(Message::Error(ErrorMessage {
                code: ErrorCode::Timeout,
                ..
            }))
        ));
        eventually(|| !core.provisional.load(Ordering::SeqCst)).await?;
        // The paired one connected earlier and is still in time.
        write_frame(&mut known, &hello(&paired)).await?;
        let answer = tokio::time::timeout(Duration::from_secs(2), read_frame(&mut known));
        assert!(matches!(answer.await??, Some(Message::Hello(_))));
    }
    core.request_shutdown();
    tokio::time::timeout(Duration::from_secs(5), server).await???;
    Ok(())
}

#[cfg(unix)]
struct Announced(mpsc::UnboundedSender<String>);
#[cfg(unix)]
#[async_trait::async_trait]
impl PcActions for Announced {
    async fn clipboard_text(&self, _: &str) -> Result<()> {
        Ok(())
    }
    async fn clipboard_image(&self, _: &std::path::Path, _: &str) -> Result<()> {
        Ok(())
    }
    async fn notify(&self, _: &std::path::Path, _: &str) -> Result<()> {
        Ok(())
    }
    async fn open(&self, _: &std::path::Path) -> Result<()> {
        Ok(())
    }
    async fn notify_file(
        &self,
        _: &ReceivedFile,
        metadata: &FileBegin,
        _: bool,
        _: Option<NackCode>,
        _: &std::path::Path,
    ) -> Result<()> {
        Ok(self.0.send(metadata.file_name.clone())?)
    }
}

/// The partial comes from a version that stored the name as it was sent.
#[cfg(unix)]
#[tokio::test]
async fn a_resumed_file_is_saved_shown_and_copied_with_the_same_visible_name() -> Result<()> {
    let (sender, mut announced) = mpsc::unbounded_channel();
    let (_dir, core, device) = fixture(Arc::new(Announced(sender))).await?;
    let mut config = core.config();
    config.copy_image_to_clipboard = false;
    core.update_config(config).await?;
    let mut events = core.subscribe();
    let mut store = core.store.clone();
    store.file_resume = true;
    let (sent, shown) = (".notes\u{202e}fdp.exe", "notes_fdp.exe");
    let mut begin = test_begin(b"abc");
    begin.file_name = sent.into();
    begin.resume = Some(true);
    let transfer_id = begin.transfer_id.clone();
    let (tx, mut rx) = mpsc::channel(8);
    let mut incoming = None;
    for (offset, data) in [(0, b"ab".as_slice()), (2, b"c")] {
        let begin = Message::FileBegin(begin.clone());
        core.receive_test(&store, &device, begin, &mut incoming, &tx)
            .await?;
        assert!(
            matches!(rx.recv().await, Some(Message::FileReady(ready)) if ready.offset == offset)
        );
        let chunk = Message::FileChunk(FileChunk {
            transfer_id: transfer_id.clone(),
            offset,
            data: data.into(),
        });
        core.receive_test(&store, &device, chunk, &mut incoming, &tx)
            .await?;
        if offset == 0 {
            let mut state = incoming.take().unwrap();
            state.file.take().unwrap().flush().await?;
            let stage = state.stage.take().unwrap();
            store
                .checkpoint(device.clone(), state.begin, stage, 2, state.hash, true)
                .await?;
            store
                .call(move |c| {
                    let update =
                        "UPDATE file_partials SET record=json_set(record,'$.destination',?)";
                    ensure!(c.execute(update, [sent])? == 1, "one partial");
                    Ok(())
                })
                .await?;
        }
    }
    let end = Message::FileEnd(FileEnd { transfer_id });
    core.receive_test(&store, &device, end, &mut incoming, &tx)
        .await?;
    assert!(matches!(rx.recv().await, Some(Message::Ack(_))));
    let saved = core.config().save_path.join(shown);
    assert_eq!(std::fs::read(&saved)?, b"abc");
    let notice = tokio::time::timeout(Duration::from_secs(5), announced.recv()).await?;
    assert_eq!(notice.as_deref(), Some(shown));
    while let Ok(event) = events.try_recv() {
        match event {
            Event::TransferStarted { metadata, .. } => assert_eq!(metadata.file_name, shown),
            Event::TransferFinished { path, .. } => assert_eq!(path.as_ref(), Some(&saved)),
            _ => {}
        }
    }
    #[cfg(target_os = "linux")]
    {
        let file = ReceivedFile::open(&saved)?.with_clipboard_name(sent.into());
        let copied = crate::actions::named_clipboard_files(vec![file], &core.paths.cache)?;
        assert_eq!(copied[0].path().file_name().unwrap(), shown);
    }
    core.shutdown_actions().await
}

#[cfg(unix)]
#[tokio::test]
async fn a_received_folder_keeps_its_dotfiles_and_shows_its_root() -> Result<()> {
    let (_dir, core, device) = fixture(Arc::new(NoActions)).await?;
    let mut store = core.store.clone();
    store.file_resume = true;
    let mut entries = vec![serde_json::json!({"path": ".git", "type": "directory"})];
    for path in [
        ".git/HEAD",
        ".gitignore",
        " .env",
        "a_b.txt",
        "a\u{202e}b.txt",
    ] {
        let sha256 = hex::encode(Sha256::digest(b""));
        entries
            .push(serde_json::json!({"path": path, "type": "file", "size": 0, "sha256": sha256}));
    }
    let manifest = serde_json::to_vec(&serde_json::json!({ "entries": entries }))?;
    let mut begin = test_begin(&manifest);
    begin.file_name = ".project".into();
    begin.mime = "application/vnd.pneu.folder".into();
    begin.resume = Some(true);
    begin.folder = Some(Box::new(pneu_proto::Folder {
        manifest_len: manifest.len() as u64,
    }));
    let transfer_id = begin.transfer_id.clone();
    let (tx, mut rx) = mpsc::channel(8);
    let mut incoming = None;
    for message in [
        Message::FileBegin(begin),
        Message::FileChunk(FileChunk {
            transfer_id: transfer_id.clone(),
            offset: 0,
            data: manifest,
        }),
        Message::FileEnd(FileEnd { transfer_id }),
    ] {
        core.receive_test(&store, &device, message, &mut incoming, &tx)
            .await?;
    }
    assert!(matches!(rx.recv().await, Some(Message::FileReady(_))));
    assert!(matches!(rx.recv().await, Some(Message::Ack(_))));
    let root = core.config().save_path.join("project");
    for path in [".git/HEAD", ".gitignore", " .env", "a_b.txt", "a_b (2).txt"] {
        assert!(root.join(path).is_file(), "{path}");
    }
    core.shutdown_actions().await
}
