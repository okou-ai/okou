//! Tree wire format shared by native files and sequential document providers.
pub use super::block::{Decoder, MAX_BYTES, packed};
pub use super::stream::{
    CHUNK, COMMIT, COMMITTED, Receipt, commit, final_receipt, scan_while_connected, send_chunks,
};
use super::{Error, ExistingFile, Offer, Plan, TransferError, block};
use crate::node::{
    files,
    frame::{self, MAX_HEADER_BYTES},
};
use serde::{Deserialize, Serialize};
use std::{collections::HashSet, io};
use tokio::io::{AsyncRead, AsyncWrite, AsyncWriteExt};

pub const ROUTE: &str = "/v1/fs/tree";
pub const PROTOCOL: &str = "okou-tree/1";
pub const MAX_ENTRIES: usize = 256;
pub(super) const MAX_WINDOW: usize = 32 * MAX_ENTRIES;
pub(super) const MAX_DEPTH: usize = 64;

// A short array (including a split at 64 KiB), the end of the tree, or
// MAX_WINDOW ends a window. No extra round trip or delimiter.
pub(super) fn more_frames(frame_len: usize, total: usize, open: bool) -> bool {
    frame_len == MAX_ENTRIES && total < MAX_WINDOW && open
}

#[derive(Clone, Copy, Debug, Serialize, Deserialize, clap::ValueEnum)]
#[serde(rename_all = "lowercase")]
pub enum Direction {
    Upload,
    Download,
}

#[derive(Serialize, Deserialize)]
#[serde(deny_unknown_fields)]
pub struct Open {
    pub direction: Direction,
    pub path: String,
}

#[derive(Serialize, Deserialize)]
#[serde(rename_all = "camelCase", deny_unknown_fields)]
pub enum Entry {
    File(String, #[serde(with = "attributes")] Offer),
    Directory(String, #[serde(with = "attributes")] Offer),
    Link(String, String),
    Leave,
}

#[cfg(not(target_os = "android"))]
#[derive(Serialize)]
#[serde(rename_all = "camelCase")]
pub(super) enum EntryRef<'a> {
    File(&'a str, #[serde(with = "attributes")] Offer),
    Directory(&'a str, #[serde(with = "attributes")] Offer),
    Link(&'a str, &'a str),
}

// Keep one copy of the validation rules in Offer. Tree frames repeat these
// fields thousands of times, so only the tree wire format omits their names.
mod attributes {
    use super::super::{Offer, Stamp};
    use serde::{Deserialize, Deserializer, Serialize, Serializer};

    pub(super) fn serialize<S: Serializer>(
        offer: &Offer,
        serializer: S,
    ) -> Result<S::Ok, S::Error> {
        let Stamp {
            size,
            mtime,
            mtime_ns,
        } = offer.stamp;
        (size, mtime, mtime_ns, offer.mode).serialize(serializer)
    }

    pub(super) fn deserialize<'de, D: Deserializer<'de>>(
        deserializer: D,
    ) -> Result<Offer, D::Error> {
        let (size, mtime, mtime_ns, mode) = Deserialize::deserialize(deserializer)?;
        Ok(Offer {
            stamp: Stamp {
                size,
                mtime,
                mtime_ns,
            },
            mode,
        })
    }
}

// The header limit applies to the decoded JSON. Allow Zstd's worst-case
// expansion on the wire, including tiny offers and scan errors.
#[cfg(not(target_os = "android"))]
pub(super) struct ManifestEncoder {
    compressor: zstd::bulk::Compressor<'static>,
    wire: Vec<u8>,
}

#[cfg(not(target_os = "android"))]
impl ManifestEncoder {
    pub(super) fn new() -> io::Result<Self> {
        Ok(Self {
            compressor: zstd::bulk::Compressor::new(-1)?,
            wire: Vec::with_capacity(zstd::compress_bound(MAX_HEADER_BYTES)),
        })
    }

    pub(super) fn append_framed(&mut self, json: &[u8], out: &mut Vec<u8>) -> io::Result<()> {
        self.wire.clear();
        let bound = zstd::compress_bound(json.len());
        if self.wire.capacity() < bound {
            self.wire.reserve(bound);
        }
        self.compressor.compress_to_buffer(json, &mut self.wire)?;
        if self.wire.len() > zstd::compress_bound(MAX_HEADER_BYTES) {
            return Err(io::Error::new(
                io::ErrorKind::InvalidInput,
                "Tunnel header too large",
            ));
        }
        out.extend_from_slice(&(self.wire.len() as u32).to_be_bytes());
        out.extend_from_slice(&self.wire);
        Ok(())
    }
}

pub struct ManifestDecoder {
    decompressor: zstd::bulk::Decompressor<'static>,
    wire: Vec<u8>,
    decoded: Box<[u8]>,
}

impl ManifestDecoder {
    pub fn new() -> io::Result<Self> {
        Ok(Self {
            decompressor: zstd::bulk::Decompressor::new()?,
            wire: Vec::with_capacity(8 * 1024),
            decoded: vec![0u8; MAX_HEADER_BYTES].into_boxed_slice(),
        })
    }

    async fn read(
        &mut self,
        reader: &mut (impl tokio::io::AsyncRead + Unpin),
    ) -> Result<Vec<Entry>, TransferError> {
        use tokio::io::AsyncReadExt;

        #[derive(Deserialize)]
        #[serde(rename_all = "camelCase")]
        struct Failure {
            scan_error: String,
        }

        let len = reader.read_u32().await? as usize;
        if len > zstd::compress_bound(MAX_HEADER_BYTES) {
            return Err(
                io::Error::new(io::ErrorKind::InvalidData, "Tunnel header too large").into(),
            );
        }
        self.wire.resize(len, 0);
        reader.read_exact(&mut self.wire).await?;
        let decoded_len = self
            .decompressor
            .decompress_to_buffer(&self.wire, &mut *self.decoded)?;
        let json = self
            .decoded
            .get(..decoded_len)
            .ok_or_else(|| io::Error::other("Decoded manifest exceeded buffer"))?;
        if json.trim_ascii_start().starts_with(b"{") {
            let failure: Failure = serde_json::from_slice(json).map_err(io::Error::from)?;
            return Err(TransferError::Rejected(failure.scan_error));
        }
        Ok(serde_json::from_slice(json).map_err(io::Error::from)?)
    }
}

pub async fn write_manifest(
    writer: &mut (impl tokio::io::AsyncWrite + Unpin),
    json: &[u8],
) -> io::Result<()> {
    if json.len() > MAX_HEADER_BYTES {
        return Err(io::Error::new(
            io::ErrorKind::InvalidInput,
            "Tunnel header too large",
        ));
    }
    let wire = zstd::bulk::compress(json, -1)?;
    frame::write_bytes(writer, &wire, zstd::compress_bound(MAX_HEADER_BYTES)).await
}

#[cfg(test)]
pub(super) async fn read_manifest(
    reader: &mut (impl tokio::io::AsyncRead + Unpin),
) -> Result<Vec<Entry>, TransferError> {
    ManifestDecoder::new()?.read(reader).await
}

#[derive(Default, Serialize, Deserialize)]
#[serde(deny_unknown_fields)]
pub struct Requests {
    pub copy: Vec<usize>,
    pub compare: Vec<usize>,
    #[serde(default, skip_serializing_if = "Vec::is_empty")]
    pub reuse: Vec<usize>,
}

#[derive(Deserialize)]
#[serde(untagged, deny_unknown_fields)]
enum ResponseFrame {
    Requests(Requests),
    Failure { failed: serde_json::Value },
}

// Both endpoints split the same ordered set of requested files. A single
// large file can stream on its own. Even an all-skip window needs a commit.
pub fn data_batches<T>(copies: Vec<T>, size: impl Fn(&T) -> u64) -> Vec<Vec<T>> {
    let mut batches = Vec::new();
    let mut current = Vec::new();
    let mut bytes = 0u64;
    for copy in copies {
        let len = size(&copy);
        if !current.is_empty() && bytes.saturating_add(len) > MAX_BYTES {
            batches.push(std::mem::take(&mut current));
            bytes = 0;
        }
        bytes += len;
        current.push(copy);
    }
    batches.push(current);
    batches
}

impl Requests {
    pub fn from_plans(
        files: impl Iterator<Item = (usize, Plan, Option<ExistingFile>)>,
    ) -> files::Result<Self> {
        let mut requests = Self::default();
        let mut linked = HashSet::new();
        for (index, plan, existing) in files {
            // A comparison can still become a skip. Only confirmed replacements need
            // write access and invalidate the ctime of another name for the same inode.
            if matches!(plan, Plan::Copy | Plan::Reuse)
                && let Some(old) = existing
            {
                if !old.writable {
                    return Err(Error::PermissionDenied);
                }
                if !old.single_link && !linked.insert(old.version.identity()) {
                    return Err(Error::Conflict(files::Conflict::InvalidReplacement));
                }
            }
            match plan {
                Plan::Copy => requests.copy.push(index),
                Plan::Compare => requests.compare.push(index),
                Plan::Reuse => requests.reuse.push(index),
                Plan::Skip => {}
            }
        }
        Ok(requests)
    }

    pub fn after_comparison(
        self,
        previous: &[Plan],
        reuse_enabled: bool,
    ) -> files::Result<Vec<Plan>> {
        let checked = self.decisions(previous.len(), reuse_enabled)?;
        if checked
            .iter()
            .zip(previous)
            .any(|(new, old)| *new == Plan::Compare || (*old != Plan::Compare && old != new))
        {
            return Err(Error::BadRequest("Invalid tree comparison response"));
        }
        Ok(checked)
    }

    pub fn decisions(self, count: usize, reuse_enabled: bool) -> files::Result<Vec<Plan>> {
        if !reuse_enabled && !self.reuse.is_empty() {
            return Err(Error::BadRequest("Unexpected reuse request"));
        }
        let mut decisions = vec![Plan::Skip; count];
        for (indices, plan) in [
            (self.copy, Plan::Copy),
            (self.compare, Plan::Compare),
            (self.reuse, Plan::Reuse),
        ] {
            let mut previous = None;
            for index in indices {
                let Some(slot) = decisions.get_mut(index) else {
                    return Err(Error::BadRequest("Invalid tree file index"));
                };
                if *slot != Plan::Skip || previous.is_some_and(|last| last >= index) {
                    return Err(Error::BadRequest("Overlapping or unordered tree requests"));
                }
                *slot = plan;
                previous = Some(index);
            }
        }
        Ok(decisions)
    }
}

pub async fn read_requests(io: &mut (impl AsyncRead + Unpin)) -> Result<Requests, TransferError> {
    match frame::read_json(io).await? {
        ResponseFrame::Requests(requests) => Ok(requests),
        ResponseFrame::Failure { failed } => Err(TransferError::Rejected(failed.to_string())),
    }
}

impl ManifestDecoder {
    /// A short frame or a closed root ends the window without a delimiter.
    pub async fn window(
        &mut self,
        io: &mut (impl AsyncRead + Unpin),
        depth: &mut usize,
    ) -> Result<Vec<Vec<Entry>>, TransferError> {
        let mut total = 0;
        let mut frames = Vec::with_capacity(MAX_WINDOW / MAX_ENTRIES);
        let mut root = *depth == 0;
        loop {
            let frame = self.read(io).await?;
            let len = frame.len();
            if len == 0 || len > MAX_ENTRIES || total + len > MAX_WINDOW {
                return Err(Error::BadRequest("Invalid tree batch size").into());
            }
            for entry in &frame {
                if let Entry::Leave = entry {
                    *depth = depth
                        .checked_sub(1)
                        .ok_or(Error::BadRequest("Unexpected directory end"))?;
                    continue;
                }
                if !root && *depth == 0 {
                    return Err(Error::BadRequest("Unexpected second root").into());
                }
                root = false;
                if matches!(entry, Entry::Directory(..)) {
                    if *depth >= MAX_DEPTH {
                        return Err(Error::BadRequest("Directory tree exceeds depth limit").into());
                    }
                    *depth += 1;
                }
            }
            total += len;
            frames.push(frame);
            if !more_frames(len, total, *depth > 0) {
                return Ok(frames);
            }
        }
    }
}

pub async fn write_block(
    writer: &mut (impl AsyncWrite + Unpin),
    raw: Vec<u8>,
    reuse: bool,
) -> io::Result<()> {
    if reuse {
        writer.write_u32(raw.len() as u32).await?;
    }
    if !packed(raw.len() as u64) {
        if reuse {
            writer.write_u32(raw.len() as u32).await?;
        }
        return writer.write_all(&raw).await;
    }
    let data = tokio::task::spawn_blocking(move || {
        let mut encoder = zstd::bulk::Compressor::new(1)?;
        let mut compressed = Vec::new();
        if let Some(sample) = raw.get(..16 * 1024)
            && block::compress_to_scratch(&mut encoder, sample, &mut compressed)?.is_none()
        {
            return Ok::<_, io::Error>(raw);
        }
        if block::compress_to_scratch(&mut encoder, &raw, &mut compressed)?.is_some() {
            Ok(compressed)
        } else {
            Ok(raw)
        }
    })
    .await
    .map_err(io::Error::other)??;
    writer.write_u32(data.len() as u32).await?;
    writer.write_all(&data).await
}
