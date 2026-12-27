//! A page is derived from a fresh, authorized one-level listing. No directory
//! handles, grants or provider IDs survive between requests.
use base64::{Engine, engine::general_purpose::URL_SAFE_NO_PAD};
use serde::{Deserialize, Serialize};
use serde_json::{Value, json};
use sha2::{Digest, Sha256};

use super::{Error, Result, option};

pub const SCAN_LIMIT: usize = 8192;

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

#[derive(Deserialize, Serialize)]
#[serde(rename_all = "lowercase")]
pub enum Kind {
    File,
    Directory,
    Symlink,
    Other,
}

#[derive(Default, Deserialize, Serialize)]
pub struct Listing {
    pub entries: Vec<Entry>,
    pub incomplete: bool,
}

pub(super) struct Page {
    limit: usize,
    cursor: Option<Vec<u8>>,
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
        let cursor = option(uri, "cursor")?
            .map(|value| {
                URL_SAFE_NO_PAD
                    .decode(value)
                    .ok()
                    .filter(|bytes| bytes.len() == 36)
                    .ok_or(Error::BadRequest("Invalid cursor"))
            })
            .transpose()?;
        Ok(Self { limit, cursor })
    }

    pub fn select(self, path: &str, mut listing: Listing) -> Result<Value> {
        listing.entries.sort_unstable_by(|a, b| a.path.cmp(&b.path));
        let total = listing.entries.len();
        let mut digest = Sha256::new();
        if self.cursor.is_some() || total > self.limit {
            digest.update(path);
            digest.update([0]);
            digest
                .update(serde_json::to_vec(&listing).map_err(|e| Error::Internal(e.to_string()))?);
        }
        let token = |offset: u32| {
            let bytes = offset.to_be_bytes();
            let hash = digest.clone().chain_update(bytes).finalize();
            [bytes.as_slice(), hash.as_slice()].concat()
        };
        let start = if let Some(cursor) = self.cursor {
            let offset = u32::from_be_bytes(
                *cursor
                    .first_chunk()
                    .ok_or(Error::BadRequest("Invalid cursor"))?,
            );
            if offset == 0 || offset as usize >= total || token(offset) != cursor {
                return Err(Error::Conflict(
                    "Cursor does not match the current directory",
                ));
            }
            offset as usize
        } else {
            0
        };
        let end = (start + self.limit).min(total);
        let next = (end < total).then(|| URL_SAFE_NO_PAD.encode(token(end as u32)));
        let entries = listing
            .entries
            .get(start..end)
            .ok_or(Error::BadRequest("Invalid cursor"))?;
        Ok(json!({
            "entries": entries,
            "nextCursor": next,
            "incomplete": listing.incomplete,
        }))
    }
}
