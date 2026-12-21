//! Persistent per-peer cursors. The journal stores only opaque row IDs; bodies
//! stay in the normal sealed history. A snapshot sets the initial lower bound.
use super::*;
use crate::error::CoreError;
use serde::{Deserialize, Serialize};
use sha2::{Digest, Sha256};
use zeroize::Zeroizing;

#[derive(Serialize, Deserialize)]
struct Change {
    seq: i64,
    id: String,
    message: Option<Row>,
}
#[derive(Serialize, Deserialize)]
struct Row {
    thread: String,
    peer: Option<String>,
    group: Option<(String, String)>,
    outgoing: bool,
    at: i64,
    body: String,
}

fn logical(thread: &[u8], outgoing: bool, body: &[u8]) -> Option<Vec<u8>> {
    let json = std::str::from_utf8(body)
        .ok()?
        .strip_prefix("\u{2063}OBS1:")?;
    let value: serde_json::Value = serde_json::from_str(json).ok()?;
    let id = value["id"].as_str()?;
    if id.is_empty() || id.len() > 128 {
        return None;
    }
    Some(
        Sha256::new()
            .chain_update(thread)
            .chain_update([outgoing as u8])
            .chain_update(id.as_bytes())
            .finalize()
            .to_vec(),
    )
}

impl Store {
    pub(crate) fn lan_journal(&self) -> Result<i64> {
        self.connection.execute_batch("
        CREATE TABLE IF NOT EXISTS lan_delta(seq INTEGER PRIMARY KEY AUTOINCREMENT, id BLOB UNIQUE NOT NULL, origin BLOB);
        CREATE TABLE IF NOT EXISTS lan_seen(tag BLOB PRIMARY KEY, id BLOB NOT NULL);
        CREATE INDEX IF NOT EXISTS lan_seen_id ON lan_seen(id);
        CREATE TABLE IF NOT EXISTS lan_alias(peer BLOB NOT NULL, remote BLOB NOT NULL, local BLOB NOT NULL, PRIMARY KEY(peer,remote));
        CREATE TABLE IF NOT EXISTS lan_cursor(peer BLOB PRIMARY KEY, received INTEGER NOT NULL);
        CREATE TRIGGER IF NOT EXISTS lan_added AFTER INSERT ON messages BEGIN
          INSERT OR REPLACE INTO lan_delta(id) VALUES(NEW.id); END;
        CREATE TRIGGER IF NOT EXISTS lan_changed AFTER UPDATE OF sealed ON messages BEGIN
          INSERT OR REPLACE INTO lan_delta(id) VALUES(NEW.id); END;
        CREATE TRIGGER IF NOT EXISTS lan_deleted AFTER DELETE ON messages BEGIN
          DELETE FROM lan_seen WHERE id=OLD.id;
          INSERT OR REPLACE INTO lan_delta(id) VALUES(OLD.id); END;")?;
        Ok(self
            .connection
            .query_row("SELECT COALESCE(MAX(seq),0) FROM lan_delta", [], |r| {
                r.get(0)
            })?)
    }
    pub(crate) fn lan_cursor(&self, peer: &[u8]) -> Result<i64> {
        Ok(self
            .connection
            .query_row(
                "SELECT received FROM lan_cursor WHERE peer=?1",
                [peer],
                |r| r.get(0),
            )
            .optional()?
            .unwrap_or(0))
    }
    pub(crate) fn lan_set_cursor(&self, peer: &[u8], seq: i64) -> Result<()> {
        self.connection.execute(
            "INSERT OR REPLACE INTO lan_cursor(peer,received) VALUES(?1,?2)",
            params![peer, seq],
        )?;
        Ok(())
    }
    pub(crate) fn lan_next(&self, peer: &[u8], after: i64) -> Result<Zeroizing<Vec<u8>>> {
        let row:Option<(i64,Vec<u8>)>=self.connection.query_row(
            "SELECT seq,id FROM lan_delta WHERE seq>?1 AND (origin IS NULL OR origin<>?2) ORDER BY seq LIMIT 1",
            params![after,peer],|r|Ok((r.get(0)?,r.get(1)?))).optional()?;
        let Some((seq, id)) = row else {
            return Ok(Zeroizing::new(Vec::new()));
        };
        let detail: Option<(Vec<u8>, bool, i64, Vec<u8>)> = self
            .connection
            .query_row(
                "SELECT conversation,outgoing,created_at,sealed FROM messages WHERE id=?1",
                [&id],
                |r| Ok((r.get(0)?, r.get(1)?, r.get(2)?, r.get(3)?)),
            )
            .optional()?;
        let message = if let Some((thread, outgoing, at, sealed)) = detail {
            let body = Zeroizing::new(self.key.open(&id, &sealed)?);
            let peer=self.connection.query_row("SELECT c.device_pub FROM conversations c LEFT JOIN threads t ON t.group_id=c.group_id WHERE COALESCE(t.thread,c.group_id)=?1 ORDER BY c.rowid LIMIT 1",[&thread],|r|r.get::<_,Vec<u8>>(0)).optional()?.map(hex::encode);
            let group = self.group(&thread)?.map(|(k, m)| (k, hex::encode(m)));
            Some(Row {
                thread: hex::encode(thread),
                peer,
                group,
                outgoing,
                at,
                body: hex::encode(&*body),
            })
        } else {
            None
        };
        Ok(Zeroizing::new(serde_json::to_vec(&Change {
            seq,
            id: hex::encode(id),
            message,
        })?))
    }
    pub(crate) fn lan_tag(
        &self,
        thread: &[u8],
        outgoing: bool,
        body: &[u8],
    ) -> Result<Option<Vec<u8>>> {
        if !self.connection.query_row(
            "SELECT EXISTS(SELECT 1 FROM sqlite_master WHERE type='table' AND name='lan_seen')",
            [],
            |r| r.get::<_, bool>(0),
        )? {
            return Ok(None);
        }
        Ok(logical(thread, outgoing, body))
    }
    pub(crate) fn lan_known(&self, tag: &[u8]) -> Result<Option<Vec<u8>>> {
        Ok(self
            .connection
            .query_row("SELECT id FROM lan_seen WHERE tag=?1", [tag], |r| r.get(0))
            .optional()?)
    }
    pub(crate) fn lan_apply(&self, peer: &[u8], wire: &[u8]) -> Result<Option<(String, bool)>> {
        let change: Change = serde_json::from_slice(wire)?;
        let decode = |s: &str| hex::decode(s).map_err(|_| CoreError::BadFrame);
        let id = decode(&change.id)?;
        if id.is_empty() || id.len() > 256 || change.seq <= 0 {
            return Err(CoreError::BadFrame);
        }
        self.atomic(|| {
            if change.seq <= self.lan_cursor(peer)? {
                return Ok(None);
            }
            // Fan-out over MLS can give the same visible message distinct envelope IDs.
            let alias:Option<Vec<u8>>=self.connection.query_row(
                "SELECT local FROM lan_alias WHERE peer=?1 AND remote=?2",params![peer,id],|r|r.get(0)
            ).optional()?;
            let id=alias.unwrap_or(id);
            let old: Option<(Vec<u8>, bool, Vec<u8>)> = self
                .connection
                .query_row(
                    "SELECT conversation,outgoing,sealed FROM messages WHERE id=?1",
                    [&id],
                    |r| Ok((r.get(0)?, r.get(1)?, r.get(2)?)),
                )
                .optional()?;
            self.lan_set_cursor(peer, change.seq)?;
            let changed = if let Some(row) = change.message {
                let mut thread = decode(&row.thread)?;
                if thread.is_empty() || thread.len() > 256 {
                    return Err(CoreError::BadFrame);
                }
                if let Some((kind, meta)) = row.group {
                    if self.group(&thread)?.is_none() {
                        self.save_group(&thread, &kind, &decode(&meta)?, row.at)?;
                        self.save_setting(&format!("history-only-group:{}", row.thread), b"true")?;
                    }
                } else if let Some(device) = row.peer {
                    let device = decode(&device)?;
                    if device.len() != 32 {
                        return Err(CoreError::BadFrame);
                    }
                    if let Some(group) = self.conversation_with(&device)? {
                        thread = self.thread_of(&group)?;
                    } else {
                        self.set_conversation(&device, &thread)?;
                    }
                }
                let body = Zeroizing::new(decode(&row.body)?);
                if let Some((existing, direction, sealed)) = old {
                    if existing != thread || direction != row.outgoing {
                        return Err(CoreError::BadFrame);
                    }
                    if self.key.open(&id, &sealed)? == *body {
                        return Ok(None);
                    }
                    self.connection.execute(
                        "UPDATE messages SET sealed=?1 WHERE id=?2",
                        params![self.key.seal(&id, &body)?, id],
                    )?;
                } else {
                    if let Some(tag) = logical(&thread, row.outgoing, &body) {
                        if let Some(local)=self.lan_known(&tag)? {
                            self.connection.execute("INSERT OR REPLACE INTO lan_alias(peer,remote,local) VALUES(?1,?2,?3)",params![peer,id,local])?;
                            return Ok(None);
                        }
                    }
                    self.insert_message(&id, &thread, row.outgoing, row.at, &body)?;
                }
                (hex::encode(thread), false)
            } else if let Some((thread, _, _)) = old {
                self.connection
                    .execute("DELETE FROM messages WHERE id=?1", [&id])?;
                (hex::encode(thread), true)
            } else {
                return Ok(None);
            };
            self.connection.execute(
                "UPDATE lan_delta SET origin=?1 WHERE id=?2",
                params![peer, id],
            )?;
            Ok(Some(changed))
        })
    }
}

#[cfg(test)]
mod tests {
    use super::*;
    #[test]
    fn lan_merge_survives_replay_edits_deletes_and_independent_envelopes() {
        let a = Store::open(":memory:", b"a").unwrap();
        let b = Store::open(":memory:", b"b").unwrap();
        let peer = [7; 32];
        let msg = |text: &str| {
            format!("\u{2063}OBS1:{{\"type\":\"text\",\"id\":\"stable\",\"text\":\"{text}\"}}")
        };
        for (db, thread, id) in [(&a, b"first", &[1; 16]), (&b, b"other", &[2; 16])] {
            db.lan_journal().unwrap();
            db.set_conversation(&peer, thread).unwrap();
            db.insert_message(id, thread, false, 5, msg("before").as_bytes())
                .unwrap();
        }
        let sync = || {
            let bytes = a.lan_next(b"B", b.lan_cursor(b"A").unwrap()).unwrap();
            let result = b.lan_apply(b"A", &bytes).unwrap();
            assert!(b.lan_apply(b"A", &bytes).unwrap().is_none());
            result
        };
        assert_eq!(sync(), None);
        a.update_message_by_id(b"first", "stable", msg("after").as_bytes())
            .unwrap();
        assert_eq!(sync(), Some((hex::encode("other"), false)));
        let rows = b.list_messages(b"other", 5, None).unwrap();
        assert_eq!(rows.len(), 1);
        assert_eq!(rows[0].body, msg("after").as_bytes());
        a.delete_message_by_id(b"first", "stable").unwrap();
        assert_eq!(sync(), Some((hex::encode("other"), true)));
        assert!(b.list_messages(b"other", 5, None).unwrap().is_empty());
        assert!(b.lan_next(b"A", 0).unwrap().is_empty());
        let seq = b.lan_cursor(b"A").unwrap();
        assert!(b.lan_apply(b"A", b"malformed").is_err());
        assert_eq!(seq, b.lan_cursor(b"A").unwrap());
    }
}
