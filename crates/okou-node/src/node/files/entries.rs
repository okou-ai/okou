//! A cursor identifies the directory structure and the last key consumed.
//! Recent directories share a cache budget. Rescanning after eviction or
//! on storage without a reliable change stamp must produce the same page.
use std::{
    collections::BTreeMap,
    sync::{Arc, Mutex},
    time::{Duration, Instant},
};

use base64::{Engine, engine::general_purpose::URL_SAFE_NO_PAD};
use serde::{Deserialize, Serialize};
use serde_json::{Value, json};
use sha2::{Digest, Sha256};

use super::{Conflict, Error, Result, option};

const WINDOW_ROWS: usize = 16_384;
const CACHE_BYTES: usize = 8 * 1024 * 1024;
const CACHE_DIRECTORIES: usize = 4;
const CACHE_TTL: Duration = Duration::from_secs(15);

#[derive(Deserialize, Serialize)]
#[serde(rename_all = "camelCase")]
pub struct Entry {
    pub path: String,
    pub name: String,
    pub kind: Kind,
    pub size: Option<u64>,
    pub modified_at: Option<i64>,
    pub read_only: bool,
}

#[derive(Clone, Copy, Deserialize, Serialize)]
#[serde(rename_all = "lowercase")]
pub enum Kind {
    File,
    Directory,
    Symlink,
    Other,
}

#[derive(Default)]
pub struct Window {
    rows: BTreeMap<String, Option<Entry>>,
    bytes: usize,
    structure: u128,
    first_omitted: Option<String>,
    pub incomplete: bool,
}

impl Window {
    pub fn push(&mut self, page: &Page, row: Entry) {
        // Provider order is unspecified. Fold a multiset of (wire name, kind)
        // so reordering and metadata-only changes don't disturb pagination.
        let key = row.path.rsplit('/').next().unwrap_or_default();
        let hash = Sha256::new()
            .chain_update(key)
            .chain_update([0])
            .chain_update(&row.name)
            .chain_update([row.kind as u8])
            .finalize();
        let mut bytes = [0; 16];
        bytes.copy_from_slice(hash.split_at(16).0);
        self.structure = self.structure.wrapping_add(u128::from_be_bytes(bytes));
        if key <= page.after.as_str() || self.first_omitted.as_deref().is_some_and(|end| key >= end)
        {
            return;
        }
        if let Some(slot) = self.rows.get_mut(key) {
            // A duplicate may occur in the last provider batch.
            if let Some(duplicate) = slot.take() {
                self.bytes -= duplicate.path.len() + duplicate.name.len();
            }
            self.incomplete = true;
            return;
        }
        self.bytes += cost(key, Some(&row));
        self.rows.insert(key.to_owned(), Some(row));
        while self.rows.len() > WINDOW_ROWS || self.bytes > CACHE_BYTES && self.rows.len() > 1 {
            if let Some((end, evicted)) = self.rows.pop_last() {
                self.bytes -= cost(&end, evicted.as_ref());
                // Reclaiming a duplicate later must not let us skip this key.
                self.first_omitted = Some(end);
            }
        }
    }
}

fn cost(key: &str, row: Option<&Entry>) -> usize {
    key.len() + std::mem::size_of::<Entry>() + row.map_or(0, |row| row.path.len() + row.name.len())
}

struct Snapshot {
    path: String,
    stamp: String,
    created: Instant,
    window: Window,
}

#[derive(Default)]
pub struct DirectoryPages(Mutex<Vec<Arc<Snapshot>>>);

impl DirectoryPages {
    pub fn invalidate(&self) {
        // Drop potentially large windows after releasing the lock.
        let _old = std::mem::take(&mut *self.0.lock().unwrap_or_else(|e| e.into_inner()));
    }

    fn get(&self, path: &str) -> Option<Arc<Snapshot>> {
        self.0
            .lock()
            .unwrap_or_else(|e| e.into_inner())
            .iter()
            .find(|s| s.path == path && s.created.elapsed() < CACHE_TTL)
            .cloned()
    }

    fn remember(&self, snapshot: Snapshot) {
        // Prefer the newest scans. A single large directory can still use the full budget.
        let mut snapshots = self.0.lock().unwrap_or_else(|e| e.into_inner());
        let mut remaining = CACHE_BYTES - snapshot.window.bytes;
        snapshots.retain(|old| {
            if old.path == snapshot.path
                || old.created.elapsed() >= CACHE_TTL
                || old.window.bytes > remaining
            {
                return false;
            }
            remaining -= old.window.bytes;
            true
        });
        snapshots.truncate(CACHE_DIRECTORIES - 1);
        snapshots.insert(0, Arc::new(snapshot));
    }
}

pub struct Page {
    limit: usize,
    after: String,
    cursor: Option<[u8; 32]>,
    incomplete: bool,
}

impl Page {
    pub fn parse(uri: &hyper::Uri) -> Result<Self> {
        let limit = match option(uri, "limit")? {
            None => 100,
            Some(value) => value
                .parse::<usize>()
                .ok()
                .filter(|n| (1..=200).contains(n))
                .ok_or(Error::BadRequest("Expected a limit from 1 to 200"))?,
        };
        let Some(encoded) = option(uri, "cursor")? else {
            return Ok(Self {
                limit,
                cursor: None,
                after: String::new(),
                incomplete: false,
            });
        };
        let invalid = || Error::BadRequest("Invalid cursor");
        let bytes = URL_SAFE_NO_PAD.decode(encoded).map_err(|_| invalid())?;
        let (digest, suffix) = bytes.split_first_chunk::<32>().ok_or_else(invalid)?;
        let (&flag, key) = suffix.split_first().ok_or_else(invalid)?;
        if flag > 1 || key.is_empty() {
            return Err(invalid());
        }
        let after = std::str::from_utf8(key).map_err(|_| invalid())?.to_owned();
        Ok(Self {
            limit,
            cursor: Some(*digest),
            after,
            incomplete: flag == 1,
        })
    }

    // The backend must reauthorize every page before reporting a matching
    // stamp. Neither a cursor nor a cached listing conveys access.
    pub fn read(
        &self,
        path: &str,
        cache: &DirectoryPages,
        scan: impl FnOnce(Option<&str>, &mut Window) -> Result<Option<String>>,
    ) -> Result<Value> {
        let candidate = self.cursor.and_then(|_| cache.get(path)).filter(|s| {
            s.window.rows.contains_key(&self.after)
                && s.window
                    .rows
                    .last_key_value()
                    .is_some_and(|(last, _)| last > &self.after)
        });
        let mut window = Window::default();
        let stamp = scan(candidate.as_ref().map(|s| s.stamp.as_str()), &mut window)?;
        if let Some(cached) = candidate
            && stamp.as_ref() == Some(&cached.stamp)
        {
            return self.select(path, &cached.window);
        }
        let page = self.select(path, &window)?;
        if let Some(stamp) = stamp
            && window.rows.len() > self.limit
        {
            cache.remember(Snapshot {
                path: path.to_owned(),
                stamp,
                created: Instant::now(),
                window,
            });
        }
        Ok(page)
    }

    fn select(&self, path: &str, window: &Window) -> Result<Value> {
        use std::ops::Bound::{Excluded, Unbounded};
        let mut digest = Sha256::new();
        digest.update(path);
        digest.update([0]);
        digest.update(window.structure.to_be_bytes());
        let token = |key: &str, partial: bool| -> [u8; 32] {
            digest
                .clone()
                .chain_update([u8::from(partial)])
                .chain_update(key)
                .finalize()
                .into()
        };
        if let Some(expected) = self.cursor
            && expected != token(&self.after, self.incomplete)
        {
            return Err(Error::Conflict(Conflict::StaleCursor));
        }
        let incomplete = self.incomplete || window.incomplete;
        let mut entries = Vec::with_capacity(self.limit);
        let mut last = None;
        let mut more = window.first_omitted.is_some();
        for (key, row) in window
            .rows
            .range::<String, _>((Excluded(&self.after), Unbounded))
        {
            if entries.len() == self.limit && row.is_some() {
                more = true;
                break;
            }
            last = Some(key);
            if let Some(row) = row {
                entries.push(row);
            }
        }
        let next = last.filter(|_| more).map(|name| {
            let hash = token(name, incomplete);
            URL_SAFE_NO_PAD
                .encode([hash.as_slice(), &[u8::from(incomplete)], name.as_bytes()].concat())
        });
        Ok(json!({
            "entries": entries,
            "nextCursor": next,
            "incomplete": incomplete,
        }))
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn interleaved_pages_share_a_budget_and_recheck_each_directory() {
        let cache = DirectoryPages::default();
        let read = |path: &str, cursor: &str, hit: bool| {
            let uri = format!("/v1/fs/entries?limit=1{cursor}").parse().unwrap();
            let page = Page::parse(&uri).unwrap();
            page.read(path, &cache, |cached, window| {
                assert_eq!(cached, hit.then_some(path));
                if !hit {
                    for name in ["a", "b"] {
                        window.push(
                            &page,
                            Entry {
                                path: format!("{path}/{name}"),
                                name: name.to_owned(),
                                kind: Kind::File,
                                size: None,
                                modified_at: None,
                                read_only: false,
                            },
                        );
                    }
                }
                Ok(Some(path.to_owned()))
            })
            .unwrap()
        };
        let first = |path| {
            format!(
                "&cursor={}",
                read(path, "", false)["nextCursor"].as_str().unwrap()
            )
        };
        let left = first("/left");
        let right = first("/right");
        assert_eq!(read("/left", &left, true)["entries"][0]["path"], "/left/b");
        assert_eq!(
            read("/right", &right, true)["entries"][0]["path"],
            "/right/b"
        );
        cache.remember(Snapshot {
            path: "/large".into(),
            stamp: "full".into(),
            created: Instant::now(),
            window: Window {
                bytes: CACHE_BYTES,
                ..Default::default()
            },
        });
        assert_eq!(read("/left", &left, false)["entries"][0]["path"], "/left/b");
    }
}
