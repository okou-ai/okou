//! The cursor identifies the directory structure and last key consumed.
//! Within an unstamped Android window it also pins the scan used for paging.
use std::{
    collections::BTreeMap,
    sync::{Arc, Mutex},
    time::{Duration, Instant},
};

use base64::{Engine, engine::general_purpose::URL_SAFE_NO_PAD};
use serde::{Deserialize, Serialize};
use serde_json::{Value, json};
use sha2::{Digest, Sha256};
use uuid::Uuid;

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
    #[cfg(not(target_os = "android"))]
    pub(super) directory: Option<(u64, u64)>,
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

#[derive(PartialEq)]
pub enum ListingKey {
    /// Evidence that the directory and its set of children haven't changed.
    Stamp(String),
    /// Identifies the directory and access mode, regardless of its contents.
    Directory(String),
}

struct Snapshot {
    path: String,
    key: ListingKey,
    id: Option<Uuid>,
    created: Instant,
    window: Window,
}

#[derive(Default)]
struct Windows {
    generation: u64,
    // Only the Android mounts spared by the latest change can keep earlier scans.
    retained_since: BTreeMap<String, u64>,
    snapshots: Vec<Arc<Snapshot>>,
}

impl Windows {
    fn earliest_generation(&self, mount: Option<&str>) -> u64 {
        mount
            .and_then(|id| self.retained_since.get(id))
            .copied()
            .unwrap_or(self.generation)
    }
}

#[derive(Default)]
pub struct DirectoryPages(Mutex<Windows>);

impl DirectoryPages {
    #[cfg(not(target_os = "android"))]
    pub fn invalidate(&self) {
        self.retain(&[], |_| false);
    }

    #[cfg(not(target_os = "android"))]
    pub(super) fn invalidate_upload(&self, parent: (u64, u64)) {
        self.retain(&[], |s| s.window.directory.is_some_and(|id| id != parent));
    }

    pub fn retain_mounts(&self, independent: &[String]) {
        self.retain(independent, |s| {
            super::in_mounts(s.path.as_ref(), independent)
        });
    }

    fn retain(&self, independent: &[String], keep: impl Fn(&Snapshot) -> bool) {
        // Drop potentially large windows after releasing the lock.
        let _old: Vec<_> = {
            let mut state = self.0.lock().unwrap_or_else(|e| e.into_inner());
            // Keep a scan only if every change since it began spared its mount.
            state.retained_since = independent
                .iter()
                .map(|id| (id.clone(), state.earliest_generation(Some(id))))
                .collect();
            state.generation += 1;
            state.snapshots.extract_if(.., |s| !keep(s)).collect()
        };
    }

    fn get(&self, path: &str) -> (u64, Option<Arc<Snapshot>>) {
        let state = self.0.lock().unwrap_or_else(|e| e.into_inner());
        let snapshot = state
            .snapshots
            .iter()
            .find(|s| s.path == path && s.created.elapsed() < CACHE_TTL)
            .cloned();
        (state.generation, snapshot)
    }

    fn remember(&self, generation: u64, snapshot: Snapshot) {
        let mut state = self.0.lock().unwrap_or_else(|e| e.into_inner());
        let mount = super::mount_id(snapshot.path.as_ref());
        if generation < state.earliest_generation(mount) {
            return;
        }
        // Prefer the newest scans. A single large directory can still use the full budget.
        let snapshots = &mut state.snapshots;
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
    snapshot: Option<Uuid>,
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
                snapshot: None,
                after: String::new(),
                incomplete: false,
            });
        };
        let invalid = || Error::BadRequest("Invalid cursor");
        let (snapshot, encoded) = match encoded.split_once('.') {
            Some((id, cursor)) => (Some(Uuid::parse_str(id).map_err(|_| invalid())?), cursor),
            None => (None, encoded.as_str()),
        };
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
            snapshot,
            after,
            incomplete: flag == 1,
        })
    }

    /// A snapshot needs only a live identity check, even after eviction.
    pub fn is_snapshot(&self) -> bool {
        self.snapshot.is_some()
    }

    // The backend must reauthorize every page before reporting a matching
    // key. Neither a cursor nor a cached listing conveys access.
    pub fn read(
        &self,
        path: &str,
        cache: &DirectoryPages,
        scan: impl FnOnce(Option<&str>, &mut Window) -> Result<Option<ListingKey>>,
    ) -> Result<Value> {
        let mut window = Window::default();
        if let Some(id) = self.snapshot {
            // Authorization may block. Look up the window afterwards so a
            // concurrent replacement or expiry cannot revive the old scan.
            let key = scan(None, &mut window)?;
            let cached = cache
                .get(path)
                .1
                .filter(|s| s.id == Some(id) && key.as_ref() == Some(&s.key))
                .ok_or(Error::Conflict(Conflict::StaleCursor))?;
            return Ok(self
                .select(path, &cached.window, key.as_ref())?
                .into_json(cached.id));
        }
        let (generation, cached) = cache.get(path);
        let candidate = self.cursor.and(cached).filter(|s| {
            s.id.is_none()
                && s.window.rows.contains_key(&self.after)
                && s.window
                    .rows
                    .last_key_value()
                    .is_some_and(|(last, _)| last > &self.after)
        });
        let stamp = candidate.as_ref().and_then(|s| match &s.key {
            ListingKey::Stamp(stamp) => Some(stamp.as_str()),
            ListingKey::Directory(_) => None,
        });
        let key = scan(stamp, &mut window)?;
        if let Some(cached) = candidate
            && key.as_ref() == Some(&cached.key)
        {
            return Ok(self
                .select(path, &cached.window, key.as_ref())?
                .into_json(None));
        }
        // Duplicate names occupy keys but cannot supply a subsequent page.
        let page = self.select(path, &window, key.as_ref())?;
        if let Some(key) = key
            && page.more_in_window
        {
            let id = matches!(key, ListingKey::Directory(_)).then(Uuid::new_v4);
            let result = page.into_json(id);
            cache.remember(
                generation,
                Snapshot {
                    path: path.to_owned(),
                    key,
                    id,
                    created: Instant::now(),
                    window,
                },
            );
            return Ok(result);
        }
        Ok(page.into_json(None))
    }

    fn select<'a>(
        &self,
        path: &str,
        window: &'a Window,
        key: Option<&ListingKey>,
    ) -> Result<Selection<'a>> {
        use std::ops::Bound::{Excluded, Unbounded};
        let mut digest = Sha256::new();
        digest.update(path);
        digest.update([0]);
        // A rescan at the window boundary must still refer to the same
        // directory, even if its replacement has exactly the same names.
        if let Some(ListingKey::Directory(directory)) = key {
            digest.update(directory);
            digest.update([0]);
        }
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
        let mut more_in_window = false;
        for (key, row) in window
            .rows
            .range::<String, _>((Excluded(&self.after), Unbounded))
        {
            if entries.len() == self.limit && row.is_some() {
                more_in_window = true;
                break;
            }
            last = Some(key);
            if let Some(row) = row {
                entries.push(row);
            }
        }
        let next = last
            .filter(|_| more_in_window || window.first_omitted.is_some())
            .map(|name| {
                let hash = token(name, incomplete);
                URL_SAFE_NO_PAD
                    .encode([hash.as_slice(), &[u8::from(incomplete)], name.as_bytes()].concat())
            });
        Ok(Selection {
            entries,
            incomplete,
            next,
            more_in_window,
        })
    }
}

struct Selection<'a> {
    entries: Vec<&'a Entry>,
    incomplete: bool,
    next: Option<String>,
    more_in_window: bool,
}

impl Selection<'_> {
    fn into_json(self, id: Option<Uuid>) -> Value {
        // At a window boundary the next page must rescan the directory.
        let next = match (self.next, id) {
            (Some(next), Some(id)) if self.more_in_window => Some(format!("{id}.{next}")),
            (next, _) => next,
        };
        json!({
            "entries": self.entries,
            "nextCursor": next,
            "incomplete": self.incomplete,
        })
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    fn file(path: &str, name: String) -> Entry {
        Entry {
            path: format!("{path}/{name}"),
            name,
            kind: Kind::File,
            size: None,
            modified_at: None,
            read_only: false,
        }
    }

    #[test]
    fn unstamped_pages_scan_once_per_window_and_return_every_key_in_order() {
        for (count, limit, expected_scans) in [
            (10_000, 100, 1),
            (10_000, 200, 1),
            (WINDOW_ROWS + 401, 200, 2),
        ] {
            let cache = DirectoryPages::default();
            let mut cursor = String::new();
            let mut scans = 0;
            let mut returned = 0;
            loop {
                let uri = format!("/v1/fs/entries?limit={limit}{cursor}")
                    .parse()
                    .unwrap();
                let page = Page::parse(&uri).unwrap();
                let reply = page
                    .read("/phone", &cache, |cached, window| {
                        if !page.is_snapshot() {
                            assert!(cached.is_none());
                            scans += 1;
                            for i in (0..count).rev() {
                                window.push(&page, file("/phone", format!("{i:05}")));
                            }
                        }
                        Ok(Some(ListingKey::Directory("phone".into())))
                    })
                    .unwrap();
                assert_eq!(reply["incomplete"], false);
                for row in reply["entries"].as_array().unwrap() {
                    assert_eq!(row["name"], format!("{returned:05}"));
                    returned += 1;
                }
                let Some(next) = reply["nextCursor"].as_str() else {
                    break;
                };
                cursor = format!("&cursor={next}");
            }
            assert_eq!((returned, scans), (count, expected_scans));
        }
    }

    #[test]
    fn next_window_rechecks_directory_identity_and_already_returned_rows() {
        let cache = DirectoryPages::default();
        let read = |cursor: &str, directory: &str, first_kind: Kind| {
            let uri = format!("/v1/fs/entries?limit=200{cursor}").parse().unwrap();
            let page = Page::parse(&uri).unwrap();
            page.read("/phone", &cache, |_, window| {
                if !page.is_snapshot() {
                    let mut first = file("/phone", "00000".into());
                    first.kind = first_kind;
                    window.push(&page, first);
                    for i in 1..=WINDOW_ROWS {
                        window.push(&page, file("/phone", format!("{i:05}")));
                    }
                }
                Ok(Some(ListingKey::Directory(directory.into())))
            })
        };
        let mut cursor = String::new();
        for _ in (0..WINDOW_ROWS).step_by(200) {
            let page = read(&cursor, "original", Kind::File).unwrap();
            cursor = format!("&cursor={}", page["nextCursor"].as_str().unwrap());
        }
        for (directory, kind) in [("replacement", Kind::File), ("original", Kind::Directory)] {
            assert!(matches!(
                read(&cursor, directory, kind),
                Err(Error::Conflict(Conflict::StaleCursor))
            ));
        }
        let last = read(&cursor, "original", Kind::File).unwrap();
        assert_eq!(last["entries"][0]["name"], format!("{WINDOW_ROWS:05}"));
        assert_eq!(last["nextCursor"], Value::Null);
    }

    #[test]
    fn a_final_page_with_duplicate_names_does_not_evict_a_live_snapshot() {
        let cache = DirectoryPages::default();
        let page = Page::parse(&"/v1/fs/entries?limit=1".parse().unwrap()).unwrap();
        let first = |path: &str, names: &[&str]| {
            page.read(path, &cache, |_, window| {
                for &name in names {
                    window.push(&page, file(path, name.to_owned()));
                }
                Ok(Some(ListingKey::Directory(path.to_owned())))
            })
            .unwrap()
        };
        let live = first("/phone", &["a", "b"]);
        for i in 1..CACHE_DIRECTORIES {
            first(&format!("/other-{i}"), &["a", "b"]);
        }
        let last = first("/done", &["a", "b", "b"]);
        assert_eq!(last["incomplete"], true);
        assert_eq!(last["nextCursor"], Value::Null);
        let cursor = live["nextCursor"].as_str().unwrap();
        let next =
            Page::parse(&format!("/v1/fs/entries?cursor={cursor}").parse().unwrap()).unwrap();
        let reply = next
            .read("/phone", &cache, |_, _| {
                Ok(Some(ListingKey::Directory("/phone".into())))
            })
            .unwrap();
        assert_eq!(reply["entries"][0]["path"], "/phone/b");
    }

    #[test]
    #[cfg(not(target_os = "android"))]
    fn uploads_retire_alias_windows_but_preserve_other_stamped_directories() {
        let cache = DirectoryPages::default();
        let first = Page::parse(&"/v1/fs/entries?limit=1".parse().unwrap()).unwrap();
        let read = |page: &Page, path: &str, id, hit: bool| {
            page.read(path, &cache, |stamp, window| {
                assert_eq!(stamp, hit.then_some("stamp"));
                if stamp.is_none() {
                    window.directory = Some(id);
                    for name in ["a", "b"] {
                        window.push(page, file(path, name.into()));
                    }
                }
                Ok(Some(ListingKey::Stamp("stamp".into())))
            })
            .unwrap()
        };
        let pages = [("/alias", (1, 10)), ("/other", (2, 10))].map(|(path, id)| {
            let reply = read(&first, path, id, false);
            let cursor = reply["nextCursor"].as_str().unwrap();
            let uri = format!("/v1/fs/entries?cursor={cursor}");
            (path, id, Page::parse(&uri.parse().unwrap()).unwrap())
        });
        cache.invalidate_upload((1, 10));
        for (path, id, next) in pages {
            let reply = read(&next, path, id, path == "/other");
            assert_eq!(reply["entries"][0]["name"], "b");
        }
    }

    #[test]
    fn an_unstamped_scan_survives_changes_to_other_mounts() {
        let cache = DirectoryPages::default();
        let path = "~/b/sub";
        let first = Page::parse(&"/v1/fs/entries?limit=1".parse().unwrap()).unwrap();
        let listing = || Ok(Some(ListingKey::Directory("sub".into())));
        let reply = first
            .read(path, &cache, |_, window| {
                window.push(&first, file(path, "one".into()));
                // Two uploads finish while the provider is fetching the next batch.
                cache.retain_mounts(&["b".into(), "c".into()]);
                cache.retain_mounts(&["a".into(), "b".into()]);
                window.push(&first, file(path, "two".into()));
                listing()
            })
            .unwrap();
        let cursor = reply["nextCursor"].as_str().unwrap();
        let uri = format!("/v1/fs/entries?cursor={cursor}").parse().unwrap();
        let next = Page::parse(&uri).unwrap();
        assert!(next.is_snapshot());
        let reply = next.read(path, &cache, |_, _| listing()).unwrap();
        assert_eq!(reply["entries"][0]["name"], "two");
    }

    #[test]
    fn a_late_scan_cannot_replace_the_window_created_after_a_change() {
        let cache = DirectoryPages::default();
        let path = "/a";
        let first = Page::parse(&"/v1/fs/entries?limit=1".parse().unwrap()).unwrap();
        let fill = |window: &mut Window, name: &str| {
            for key in ["a", name] {
                window.push(&first, file(path, key.into()));
            }
            Ok(Some(ListingKey::Directory(path.into())))
        };
        let mut fresh = Value::Null;
        first
            .read(path, &cache, |_, old| {
                cache.retain_mounts(&["b".into()]);
                fresh = first.read(path, &cache, |_, window| fill(window, "new"))?;
                // Keeping A on a later change cannot reinstate its earlier scan.
                cache.retain_mounts(&["a".into()]);
                fill(old, "old")
            })
            .unwrap();
        let uri = format!(
            "/v1/fs/entries?cursor={}",
            fresh["nextCursor"].as_str().unwrap()
        );
        let next = Page::parse(&uri.parse().unwrap()).unwrap();
        let reply = next
            .read(path, &cache, |_, _| {
                Ok(Some(ListingKey::Directory(path.into())))
            })
            .unwrap();
        assert_eq!(reply["entries"][0]["name"], "new");
    }

    #[test]
    fn interleaved_pages_share_a_budget_and_recheck_each_directory() {
        let cache = DirectoryPages::default();
        let read = |path: &str, cursor: &str, hit: bool| {
            let uri = format!("/v1/fs/entries?limit=1{cursor}").parse().unwrap();
            let page = Page::parse(&uri).unwrap();
            page.read(path, &cache, |cached, window| {
                assert_eq!(cached, (hit && path != "/phone").then_some(path));
                if !page.is_snapshot() && cached.is_none() {
                    for name in ["a", "b"] {
                        window.push(&page, file(path, name.to_owned()));
                    }
                }
                Ok(Some(if path == "/phone" {
                    ListingKey::Directory(path.to_owned())
                } else {
                    ListingKey::Stamp(path.to_owned())
                }))
            })
        };
        let first = |path| {
            format!(
                "&cursor={}",
                read(path, "", false).unwrap()["nextCursor"]
                    .as_str()
                    .unwrap()
            )
        };
        let left = first("/left");
        let phone = first("/phone");
        let right = first("/right");
        for (path, token) in [("/left", &left), ("/phone", &phone), ("/right", &right)] {
            assert_eq!(
                read(path, token, true).unwrap()["entries"][0]["path"],
                format!("{path}/b")
            );
        }
        // Advance only this window's age without sleeping.
        {
            let mut state = cache.0.lock().unwrap();
            let saved = state
                .snapshots
                .iter_mut()
                .find(|s| s.path == "/phone")
                .unwrap();
            Arc::get_mut(saved).unwrap().created -= CACHE_TTL;
        }
        assert!(matches!(
            read("/phone", &phone, false),
            Err(Error::Conflict(Conflict::StaleCursor))
        ));
        let phone = first("/phone");
        cache.remember(
            0,
            Snapshot {
                path: "/large".into(),
                key: ListingKey::Stamp("full".into()),
                id: None,
                created: Instant::now(),
                window: Window {
                    bytes: CACHE_BYTES,
                    ..Default::default()
                },
            },
        );
        assert!(matches!(
            read("/phone", &phone, false),
            Err(Error::Conflict(Conflict::StaleCursor))
        ));
        assert_eq!(
            read("/left", &left, false).unwrap()["entries"][0]["path"],
            "/left/b"
        );
    }
}
