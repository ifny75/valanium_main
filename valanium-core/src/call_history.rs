//! Local Android timeline markers. Never create messages, receipts or network traffic.
use crate::{
    error::{CoreError, Result},
    store::Store,
};
use serde::{Deserialize, Serialize};

#[derive(Clone, Debug, Serialize, Deserialize)]
pub struct Entry {
    pub at: u64,
    pub seconds: u64,
    pub kind: String,
}

pub(crate) fn key(group: &[u8]) -> String {
    format!("local-calls:{}", hex::encode(group))
}

pub(crate) fn load(store: &Store, group: &[u8]) -> Result<Vec<Entry>> {
    match store.load_setting(&key(group))? {
        None => Ok(Vec::new()),
        Some(data) => serde_json::from_slice(&data).map_err(|_| CoreError::BadFrame),
    }
}

pub(crate) fn append(store: &Store, group: &[u8], entry: &Entry) -> Result<Vec<Entry>> {
    let mut entries = load(store, group)?;
    entries.push(entry.clone());
    if entries.len() > 100 {
        entries.drain(..entries.len() - 100);
    }
    store.save_setting(
        &key(group),
        &serde_json::to_vec(&entries).map_err(|_| CoreError::BadFrame)?,
    )?;
    Ok(entries)
}

#[cfg(any(target_os = "android", test))]
mod runtime {
    use super::Entry;
    use crate::{
        client::EventSink,
        command::{Command, Event},
    };
    use std::{
        sync::{Arc, Mutex},
        time::{Instant, SystemTime, UNIX_EPOCH},
    };

    struct Attempt {
        id: String,
        peer: String,
        incoming: bool,
        at: u64,
        connected: Option<Instant>,
    }

    // One active call per core. Replayed state on Activity resume must not restart the timer.
    fn update(slot: &mut Option<Attempt>, peer: &str, id: &str, state: &str) -> Option<Entry> {
        if id.is_empty() || peer.is_empty() {
            return None;
        }
        if matches!(state, "incoming" | "ringing") {
            if !slot.as_ref().is_some_and(|a| a.id == id && a.peer == peer) {
                *slot = Some(Attempt {
                    id: id.into(),
                    peer: peer.into(),
                    incoming: state == "incoming",
                    at: SystemTime::now()
                        .duration_since(UNIX_EPOCH)
                        .ok()?
                        .as_millis() as u64,
                    connected: None,
                });
            }
            return None;
        }
        let call = slot.as_mut().filter(|a| a.id == id && a.peer == peer)?;
        if state == "active" {
            call.connected.get_or_insert_with(Instant::now);
        }
        if !matches!(state, "ended" | "failed" | "declined" | "busy" | "timeout") {
            return None;
        }
        let call = slot.take()?;
        let kind = match (call.connected.is_some(), call.incoming, state) {
            (true, true, _) => "incoming",
            (true, false, _) => "outgoing",
            (_, _, "failed") => "failed",
            (_, _, "busy") => "busy",
            (_, _, "declined") => "declined",
            (_, true, _) => "missed",
            (_, false, _) => "unanswered",
        };
        Some(Entry {
            at: call.at,
            kind: kind.into(),
            seconds: call.connected.map_or(0, |time| time.elapsed().as_secs()),
        })
    }

    pub(crate) fn observe(
        sink: EventSink,
        commands: tokio::sync::mpsc::WeakUnboundedSender<Command>,
    ) -> EventSink {
        let slot = Mutex::new(None);
        Arc::new(move |event| {
            if let Event::CallStatus {
                peer_device,
                call_id,
                status,
            } = &event
            {
                if let Ok(mut current) = slot.lock() {
                    if let Some(entry) = update(&mut current, peer_device, call_id, status) {
                        if let Some(tx) = commands.upgrade() {
                            let _ = tx.send(Command::RecordCall {
                                peer: peer_device.clone(),
                                entry,
                            });
                        }
                    }
                }
            }
            sink(event);
        })
    }

    #[test]
    fn records_once_even_after_resume_and_ignores_foreign_events() {
        let (tx, mut rx) = tokio::sync::mpsc::unbounded_channel();
        let sink = observe(Arc::new(|_| {}), tx.downgrade());
        for (peer, status) in [
            ("a", "incoming"),
            ("a", "active"),
            ("a", "active"),
            ("b", "ended"),
            ("a", "ended"),
            ("a", "ended"),
        ] {
            sink(Event::CallStatus {
                peer_device: peer.into(),
                call_id: "1".into(),
                status: status.into(),
            });
        }
        let Command::RecordCall { entry, .. } = rx.try_recv().unwrap() else {
            panic!()
        };
        assert_eq!(entry.kind, "incoming");
        assert!(rx.try_recv().is_err());
    }

    #[test]
    fn unanswered_calls_preserve_direction() {
        for (status, expected) in [("incoming", "missed"), ("ringing", "unanswered")] {
            let mut slot = None;
            update(&mut slot, "peer", "call", status);
            assert_eq!(
                update(&mut slot, "peer", "call", "timeout").unwrap().kind,
                expected
            );
        }
    }
}

#[cfg(target_os = "android")]
pub(crate) use runtime::observe;
