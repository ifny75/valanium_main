//! Explicit opt-in integration check against the public relay. Creates two
//! disposable profiles per direction. No user database or live account is used.
use serde_json::{json, Value};
use valanium_core::{ffi::Session, keys::Credentials, store::Store};

fn wait(s: &Session, state: &str) -> Value {
    loop {
        let event: Value =
            serde_json::from_slice(&s.poll(90000).expect("pairing timeout")).unwrap();
        assert!(
            event["type"] != "failed" && event["state"] != "failed",
            "failed while waiting for {state}"
        );
        if event["state"] == state {
            return event;
        }
    }
}

fn main() {
    assert!(
        std::env::args().any(|arg| arg == "--public-relay"),
        "pass --public-relay to opt in"
    );
    let onion = std::env::args().any(|a| a == "--tor");
    for pc_sends in [false, true] {
        let dir = std::env::temp_dir().join(format!(
            "valanium-relay-{}",
            hex::encode(valanium_core::crypto::random_bytes(16))
        ));
        std::fs::create_dir(&dir).unwrap();
        let db = |owner: bool| {
            dir.join(if owner { "source.db" } else { "target.db" })
                .to_string_lossy()
                .to_string()
        };
        let key = b"disposable-qa-only";
        let original = Credentials::generate();
        let body = vec![b'x'; 600000];
        {
            let source = Store::open(&db(true), key).unwrap();
            source.save_credentials(&original).unwrap();
            source.set_conversation(&[0xbb; 32], b"qa-thread").unwrap();
            source
                .insert_message(&[4; 16], b"qa-thread", true, 200, &body)
                .unwrap();
        }
        let pc = Session::open(&db(pc_sends), key.to_vec()).unwrap();
        let phone = Session::open(&db(!pc_sends), key.to_vec()).unwrap();
        pc.submit(&json!({"type":"pairing_online","sending":pc_sends,"onion":onion}).to_string())
            .unwrap();
        let invite = wait(&pc, "listening");
        assert!(!invite["qr"].as_str().unwrap().contains("addresses"));
        phone.submit(&json!({"type":"pairing_online","sending":!pc_sends,"onion":onion,"qr":invite["qr"]}).to_string()).unwrap();
        let a = wait(&pc, "verify");
        let b = wait(&phone, "verify");
        assert_eq!(a["code"], b["code"]);
        for (device, source) in [(&pc, pc_sends), (&phone, !pc_sends)] {
            device.submit(&json!({"type":"pairing_confirm","session":a["session"],"unlock":if source {hex::encode(key)}else{String::new()}}).to_string()).unwrap();
        }
        wait(&pc, "complete");
        wait(&phone, "complete");
        drop(pc);
        drop(phone);
        {
            let dest = Store::open(&db(false), key).unwrap();
            let copy = dest.load_credentials().unwrap();
            assert_eq!(copy.identity.public(), original.identity.public());
            assert_ne!(copy.device.public(), original.device.public());
            assert_eq!(
                dest.list_messages(b"qa-thread", 10, None).unwrap()[0].body,
                body
            );
        }
        for file in std::fs::read_dir(&dir).unwrap().flatten() {
            if file.file_type().unwrap().is_file() {
                let _ = std::fs::remove_file(file.path());
            }
        }
        let _ = std::fs::remove_dir(dir);
        println!(
            "{}: verified comparison, new device and 600000-byte message",
            if pc_sends {
                "pc -> phone"
            } else {
                "phone -> pc"
            }
        );
    }
}
