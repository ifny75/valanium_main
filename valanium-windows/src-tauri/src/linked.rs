//! A signed-in computer receives into an isolated, initially empty store.
//! Nothing changes the active profile until the user explicitly opens the copy.
use super::*;
use std::fs;
use std::path::Path;
use std::sync::atomic::{AtomicBool, Ordering};
use valanium_core::command::Event;

const LIST: &str = "linked-profiles.json";

fn valid(name: &str) -> bool {
    name == "valanium.db"
        || (name.starts_with("valanium-session-")
            && name.ends_with(".db")
            && name
                .chars()
                .all(|c| c.is_ascii_alphanumeric() || matches!(c, '-' | '_' | '.')))
}

fn paths(app: &AppHandle, core: &Core) -> Result<(PathBuf, String), String> {
    if std::env::var("VALANIUM_DB").is_ok_and(|s| !s.is_empty())
        || core.engine.lock().map_err(|_| "busy")?.is_none()
    {
        return Err("unavailable".into());
    }
    let (db, _) = data_paths(app)?;
    let name = db
        .file_name()
        .and_then(|n| n.to_str())
        .filter(|n| valid(n))
        .ok_or("profile")?;
    Ok((db.parent().ok_or("directory")?.to_owned(), name.into()))
}

fn names(root: &Path) -> Result<Vec<String>, String> {
    let path = root.join(LIST);
    if !path.exists() {
        return Ok(vec![]);
    }
    let mut list: Vec<String> =
        serde_json::from_slice(&fs::read(path).map_err(|_| "list")?).map_err(|_| "list")?;
    list.retain(|name| {
        valid(name)
            && root.join(name).is_file()
            && root.join(name).with_extension("key.dpapi").is_file()
    });
    Ok(list)
}

fn replace(root: &Path, file: &str, data: &[u8]) -> Result<(), String> {
    let tmp = root.join(format!("{file}.{}.tmp", std::process::id()));
    fs::write(&tmp, data)
        .and_then(|_| fs::rename(tmp, root.join(file)))
        .map_err(|_| "profile write".into())
}

fn register(root: &Path, original: &str, incoming: &str) -> Result<(), String> {
    let mut list = names(root)?;
    for item in [original, incoming] {
        if !list.iter().any(|s| s == item) {
            list.push(item.into());
        }
    }
    replace(root, LIST, &serde_json::to_vec(&list).map_err(|_| "list")?)
}

pub(super) fn forget(db: &Path) -> Result<(), String> {
    let root = db.parent().ok_or("directory")?;
    if !root.join(LIST).exists() {
        return Ok(());
    }
    let mut list = names(root)?;
    list.retain(|n| root.join(n) != db);
    replace(root, LIST, &serde_json::to_vec(&list).map_err(|_| "list")?)
}

pub(super) struct Receiver {
    id: String,
    db: PathBuf,
    engine: Option<Engine>,
    installed: Arc<AtomicBool>,
}

impl Drop for Receiver {
    fn drop(&mut self) {
        if let Some(engine) = self.engine.take() {
            if !self.installed.load(Ordering::Acquire) {
                let _ = engine.submit(Command::PairingCancel);
            }
            engine.shutdown();
        }
        // Only files created for a cancelled, never-installed candidate.
        if !self.installed.load(Ordering::Acquire) {
            for suffix in ["", "-shm", "-wal", ".engine-lock", ".engine-lock-journal"] {
                let mut file = self.db.clone().into_os_string();
                file.push(suffix);
                let _ = fs::remove_file(file);
            }
            let _ = fs::remove_file(self.db.with_extension("key.dpapi"));
        }
    }
}

pub(super) fn cancel(core: &Core) {
    if let Ok(mut slot) = core.receiver.lock() {
        if let Some(rx) = slot.as_ref() {
            if !rx.installed.load(Ordering::Acquire) {
                if let Some(engine) = &rx.engine {
                    let _ = engine.submit(Command::PairingCancel);
                }
            }
        }
        if let Some(rx) = slot.take() {
            std::thread::spawn(move || drop(rx));
        }
    }
}

#[tauri::command]
pub(super) async fn prepare_receiver(
    app: AppHandle,
    core: State<'_, Arc<Core>>,
    password: Option<String>,
) -> Result<String, String> {
    let (root, current) = paths(&app, &core)?;
    let candidate = create_receiver(root, current, password, move |event| {
        let _ = app.emit("valanium:incoming", event);
    })?;
    let id = candidate.id.clone();
    let mut slot = core.receiver.lock().map_err(|_| "busy")?;
    if slot.is_some() {
        return Err("busy".into());
    }
    *slot = Some(candidate);
    Ok(id)
}

fn create_receiver(
    root: PathBuf,
    current: String,
    password: Option<String>,
    publish: impl Fn(serde_json::Value) + Send + Sync + 'static,
) -> Result<Receiver, String> {
    names(&root)?;
    let active_key = root.join(&current).with_extension("key.dpapi");
    if !active_key.is_file() {
        return Err("key".into());
    }
    let protection = if key_is_locked(&active_key) {
        let mut verified =
            read_key_file(&active_key, password.as_deref()).map_err(|_| "password")?;
        verified.fill(0);
        Some(password.as_deref().ok_or("password")?)
    } else {
        None
    };
    let id = hex::encode(valanium_core::crypto::random_bytes(16));
    let name = format!("valanium-session-{id}.db");
    let db = root.join(&name);
    let key = db.with_extension("key.dpapi");
    if db.exists() || key.exists() {
        return Err("profile exists".into());
    }
    let mut secret = vec![0u8; 32];
    OsRng.fill_bytes(&mut secret);
    write_key_file(&key, &secret, protection)?;
    let installed = Arc::new(AtomicBool::new(false));
    let mut candidate = Receiver {
        id: id.clone(),
        db,
        engine: None,
        installed: installed.clone(),
    };
    let token = id.clone();
    let engine = Engine::start(candidate.db.to_string_lossy().into_owned(), secret, Arc::new(move |event| {
        if matches!(&event, Event::Status { has_identity:true, .. }) {
            installed.store(true, Ordering::Release);
            if register(&root, &current, &name).is_err() {
                publish(serde_json::json!({"id":token,"event":{"type":"failed","message":"profile"}}));
            }
        } else if matches!(&event, Event::Pairing{..} | Event::Failed{..}) {
            publish(serde_json::json!({"id":token,"event":event}));
        }
    })).map_err(|_|"receiver")?;
    candidate.engine = Some(engine);
    Ok(candidate)
}

fn allowed(command: &Command) -> bool {
    matches!(
        command,
        Command::PairingListen
            | Command::PairingOnline {
                sending: false,
                qr: None,
                ..
            }
            | Command::PairingConnect { .. }
            | Command::PairingCancel
    ) || matches!(command,Command::PairingConfirm{unlock,..} if unlock.is_empty())
}

#[tauri::command]
pub(super) fn receiver_command(
    core: State<'_, Arc<Core>>,
    id: String,
    json: String,
) -> Result<(), String> {
    let mut slot = core.receiver.lock().map_err(|_| "busy")?;
    let rx = slot.as_ref().filter(|rx| rx.id == id).ok_or("inactive")?;
    if json == "close" {
        if let Some(rx) = slot.take() {
            std::thread::spawn(move || drop(rx));
        }
        return Ok(());
    }
    let command = serde_json::from_str::<Command>(&json).map_err(|_| "command")?;
    if !allowed(&command) || rx.installed.load(Ordering::Acquire) {
        return Err("invalid".into());
    }
    rx.engine
        .as_ref()
        .ok_or("inactive")?
        .submit(command)
        .map_err(|_| "receiver".into())
}

#[tauri::command]
pub(super) fn linked_profiles(
    app: AppHandle,
    core: State<'_, Arc<Core>>,
) -> Result<Vec<(usize, String)>, String> {
    let (root, current) = paths(&app, &core)?;
    Ok(names(&root)?
        .into_iter()
        .enumerate()
        .filter(|(_, name)| name != &current)
        .map(|(i, n)| (i + 1, n))
        .collect())
}

#[tauri::command]
pub(super) async fn switch_profile(
    app: AppHandle,
    core: State<'_, Arc<Core>>,
    name: String,
) -> Result<(), String> {
    let (root, current) = paths(&app, &core)?;
    let list = names(&root)?;
    if !list.contains(&name) || name == current {
        return Err("profile".into());
    }
    let candidate = core.receiver.lock().map_err(|_| "busy")?.take();
    drop(candidate);
    let mut slot = core.engine.lock().map_err(|_| "busy")?;
    replace(&root, "active-profile", name.as_bytes())?;
    if let Some(engine) = slot.take() {
        engine.shutdown();
    }
    Ok(())
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn isolated_receiver_cannot_send_or_register() {
        assert!(allowed(&Command::PairingListen));
        assert!(!allowed(&Command::PairingOffer));
        assert!(!allowed(&Command::PairingOnline {
            sending: true,
            onion: false,
            qr: None
        }));
        assert!(!allowed(&Command::PairingConfirm {
            session: "x".into(),
            unlock: "01".into()
        }));
        assert!(!allowed(&Command::Status));
        assert!(!valid("../valanium.db"));
        assert!(!valid("valanium-session-../x.db"));
    }
    #[test]
    fn cancelled_receiver_keeps_original_protection_and_removes_only_candidate() {
        let root = std::env::temp_dir().join(hex::encode(valanium_core::crypto::random_bytes(16)));
        fs::create_dir(&root).unwrap();
        let db = root.join("valanium.db");
        fs::write(&db, b"preserve").unwrap();
        let key = db.with_extension("key.dpapi");
        write_key_file(&key, &[4; 32], Some("test password")).unwrap();
        let create = |password: &str| {
            create_receiver(
                root.clone(),
                "valanium.db".into(),
                Some(password.to_owned()),
                |_| {},
            )
        };
        assert!(create("wrong").is_err());
        let candidate = create("test password").unwrap();
        let new_db = candidate.db.clone();
        let new_key = new_db.with_extension("key.dpapi");
        assert!(key_is_locked(&new_key));
        assert_ne!(
            read_key_file(&new_key, Some("test password")).unwrap(),
            vec![4; 32]
        );
        drop(candidate);
        assert!(!new_db.exists() && !new_key.exists());
        assert_eq!(fs::read(&db).unwrap(), b"preserve");
        assert_eq!(
            read_key_file(&key, Some("test password")).unwrap(),
            vec![4; 32]
        );
        fs::remove_file(key).unwrap();
        fs::remove_file(db).unwrap();
        fs::remove_dir(root).unwrap();
    }

    #[test]
    #[ignore = "uses the public Valanium pairing relay with disposable data"]
    fn receive_while_signed_in() {
        use std::{sync::mpsc, time::Duration};
        use valanium_core::{keys::Credentials, store::Store};
        let root = std::env::temp_dir().join(hex::encode(valanium_core::crypto::random_bytes(16)));
        fs::create_dir(&root).unwrap();
        let db = root.join("valanium.db");
        let phone = root.join("phone.db");
        let original = Credentials::generate();
        let mobile = Credentials::generate();
        let key = db.with_extension("key.dpapi");
        write_key_file(&key, &[4; 32], None).unwrap();
        Store::open(&db.to_string_lossy(), &[4; 32])
            .unwrap()
            .save_credentials(&original)
            .unwrap();
        Store::open(&phone.to_string_lossy(), &[5; 32])
            .unwrap()
            .save_credentials(&mobile)
            .unwrap();
        let active = Engine::start(
            db.to_string_lossy().into_owned(),
            vec![4; 32],
            Arc::new(|_| {}),
        )
        .unwrap();
        let (tx, rx) = mpsc::channel();
        let incoming = create_receiver(root.clone(), "valanium.db".into(), None, move |event| {
            let _ = tx.send(event);
        })
        .unwrap();
        let destination = incoming.engine.as_ref().unwrap();
        let (ptx, prx) = mpsc::channel();
        let source = Engine::start(
            phone.to_string_lossy().into_owned(),
            vec![5; 32],
            Arc::new(move |e| {
                if let Event::Pairing {
                    session,
                    state,
                    code,
                    ..
                } = e
                {
                    let _ = ptx.send((session, state, code));
                }
            }),
        )
        .unwrap();
        let wait = |expected: &str| loop {
            let event = rx.recv_timeout(Duration::from_secs(60)).unwrap();
            assert_eq!(event["id"], incoming.id);
            assert_ne!(event["event"]["state"], "failed");
            if event["event"]["state"] == expected {
                break event["event"].clone();
            }
        };
        destination
            .submit(Command::PairingOnline {
                sending: false,
                onion: false,
                qr: None,
            })
            .unwrap();
        let qr = wait("listening")["qr"].as_str().unwrap().to_string();
        source
            .submit(Command::PairingOnline {
                sending: true,
                onion: false,
                qr: Some(qr),
            })
            .unwrap();
        let check = wait("verify");
        let (session, code) = loop {
            let (id, phase, code) = prx.recv_timeout(Duration::from_secs(60)).unwrap();
            if phase == "verify" {
                break (id, code);
            }
        };
        assert_eq!(check["code"], code);
        assert!(names(&root).unwrap().is_empty());
        source
            .submit(Command::PairingConfirm {
                session: session.clone(),
                unlock: hex::encode([5; 32]),
            })
            .unwrap();
        destination
            .submit(Command::PairingConfirm {
                session,
                unlock: String::new(),
            })
            .unwrap();
        wait("complete");
        while prx.recv_timeout(Duration::from_secs(45)).unwrap().1 != "complete" {}
        let target = incoming.db.clone();
        drop(incoming);
        active.shutdown();
        source.shutdown();
        assert_eq!(names(&root).unwrap().len(), 2);
        let secret = read_key_file(&target.with_extension("key.dpapi"), None).unwrap();
        assert_eq!(
            Store::open(&target.to_string_lossy(), &secret)
                .unwrap()
                .load_credentials()
                .unwrap()
                .identity_pub(),
            mobile.identity_pub()
        );
        assert_eq!(
            Store::open(&db.to_string_lossy(), &[4; 32])
                .unwrap()
                .load_credentials()
                .unwrap()
                .identity_pub(),
            original.identity_pub()
        );
        assert!(!root.join("active-profile").exists());
        for entry in fs::read_dir(&root).unwrap().flatten() {
            fs::remove_file(entry.path()).unwrap();
        }
        fs::remove_dir(root).unwrap();
    }

    #[test]
    fn staging_preserves_original_and_switching_is_reversible() {
        let root = std::env::temp_dir().join(hex::encode(valanium_core::crypto::random_bytes(16)));
        fs::create_dir(&root).unwrap();
        let a = "valanium.db";
        let b = "valanium-session-test.db";
        for n in [a, b] {
            fs::write(root.join(n), n).unwrap();
            fs::write(root.join(n).with_extension("key.dpapi"), n).unwrap();
        }
        register(&root, a, b).unwrap();
        assert_eq!(names(&root).unwrap(), vec![a, b]);
        assert!(!root.join("active-profile").exists());
        for n in [b, a] {
            replace(&root, "active-profile", n.as_bytes()).unwrap();
            assert_eq!(fs::read_to_string(root.join("active-profile")).unwrap(), n);
        }
        forget(&root.join(b)).unwrap();
        assert_eq!(names(&root).unwrap(), vec![a]);
        for n in [a, b] {
            assert_eq!(fs::read_to_string(root.join(n)).unwrap(), n);
            fs::remove_file(root.join(n)).unwrap();
            fs::remove_file(root.join(n).with_extension("key.dpapi")).unwrap();
        }
        for f in [LIST, "active-profile"] {
            fs::remove_file(root.join(f)).unwrap();
        }
        fs::remove_dir(root).unwrap();
    }
}
