//! V3 remote-screen video over QUIC Datagrams + Adaptive GF(2^8) Cauchy Reed-Solomon FEC.
//!
//! Replaces WebRTC (`RTCPeerConnection` / DTLS-SRTP) on Tunnel v3 native connections:
//! - Uses QUIC datagrams on **both** direct UDP and relayed (`iroh-relay`) paths, falling back
//!   to the encrypted `OKS2` stream ONLY when `conn.max_datagram_size() < DATAGRAM_LEAST` (1024 B)
//!   or when the client negotiates stream mode (browser `token == 0`, WebCodecs over QUIC stream).
//! - Each video access unit (`KEY` / `DELTA`) is authenticated & encrypted under an HKDF-derived
//!   AES-256-GCM key bound to the `svc:screen` pairing secret (`okou-screen-dgram-v1`), then
//!   sharded into blocks of at most `MAX_K = 48` data shards + up to `MAX_M = 24` systematic
//!   Cauchy Reed-Solomon parity shards (`SHARD_MOST = 1120` B).
//! - Adaptive parity is driven by both `iroh::Connection` path loss counters and receiver
//!   `KIND_REPORT` loss feedback datagrams (authenticated with HMAC-SHA256).
//! - Micro-pacing spreads large frames smoothly across a bounded deadline without blocking input;
//!   receiver uses adaptive `gap_wait()` (`12..=45 ms`), drops unrecoverable frames together with
//!   dependent P-frames, and requests keyframes reliably over the `OKS2` stream (`STREAM_CMD_KEYFRAME`
//!   = `6`, rate-limited to `KEYFRAME_EVERY = 300 ms`, retried after `KEYFRAME_RETRY = 500 ms`;
//!   authenticated `KIND_KEYFRAME` datagram requests are also supported).

use std::collections::{BTreeMap, VecDeque};
use std::io;
use std::sync::{Arc, Mutex as StdMutex, OnceLock};
use std::time::Duration;

use aws_lc_rs::aead::{AES_256_GCM, Aad, LessSafeKey, Nonce, UnboundKey};
use aws_lc_rs::{hkdf, hmac};
use bytes::Bytes;
use iroh::endpoint::{Connection, SendDatagramError};
use tokio::io::{AsyncWrite, AsyncWriteExt};
use tokio::sync::mpsc;
use tokio::task::JoinHandle;
use tokio::time::Instant;

/// First byte identifying Okou V3 screen datagrams on a QUIC connection.
pub const MAGIC: u8 = 0x53;
/// Fixed datagram header length in bytes.
pub const HEADER_LEN: usize = 16;
/// Maximum data shards per RS-FEC block.
pub const MAX_K: usize = 48;
/// Maximum parity shards per RS-FEC block.
pub const MAX_M: usize = 24;
/// Maximum frame bytes carried per shard (fits safely beneath both direct and relay MTUs).
pub const SHARD_MOST: usize = 1120;
/// Minimum QUIC `max_datagram_size()` required for datagram video; smaller paths fall back to stream.
pub const DATAGRAM_LEAST: usize = 1024;

/// `OKS2` access unit kind for keyframe.
pub const FRAME_KEY: u8 = 1;
/// `OKS2` access unit kind for delta/inter frame.
pub const FRAME_DELTA: u8 = 2;

const KIND_VIDEO: u8 = 2;
/// Receiver -> sender loss feedback datagram kind.
pub const KIND_REPORT: u8 = 7;
/// Receiver -> sender keyframe refresh request datagram kind.
pub const KIND_KEYFRAME: u8 = 8;
/// Reliable `OKS2` upstream control-stream opcode requesting an immediate keyframe (`I\n`).
pub const STREAM_CMD_KEYFRAME: u8 = 6;

const CONTROL_BODY_LEN: usize = 16;
const CONTROL_TAG_LEN: usize = 16;
/// Total length of HMAC-authenticated `KIND_REPORT` and `KIND_KEYFRAME` control datagrams.
pub const CONTROL_LEN: usize = CONTROL_BODY_LEN + CONTROL_TAG_LEN;

const FLAG_KEY: u8 = 0x08;
const AEAD_TAG_LEN: usize = 16;

/// Maximum buffered incomplete frames in the receiver reassembly window.
const WINDOW: usize = 16;
/// Adaptive reorder/gap wait bounds (`12 ms` clean -> up to `45 ms` under jitter).
const GAP_WAIT_MIN: Duration = Duration::from_millis(12);
const GAP_WAIT_MAX: Duration = Duration::from_millis(45);
/// Idle timeout for an incomplete frame with no newer frame behind it.
const STALE: Duration = Duration::from_millis(80);
/// Hard upper bound for an incomplete P-frame.
const STALE_MAX: Duration = Duration::from_millis(120);
/// Hard upper bound for an actively-arriving large keyframe.
const STALE_MAX_KEY: Duration = Duration::from_millis(400);
/// Minimum interval between keyframe refresh requests.
const KEYFRAME_EVERY: Duration = Duration::from_millis(300);
/// Retry interval if a requested keyframe never completes on a static screen.
const KEYFRAME_RETRY: Duration = Duration::from_millis(500);

/// Micro-pacing constants matching the reference adaptive RS-FEC sender.
const PACE_SMALL: usize = 8;
const PACE_BATCH: usize = 6;
const PACE_US_PER_SHARD: u64 = 75;
const PACE_MOST: Duration = Duration::from_millis(6);
const PACE_MOST_KEY: Duration = Duration::from_millis(10);
const PACE_LARGE_KEY_SHARDS: usize = 160;
const PACE_MOST_KEY_LARGE: Duration = Duration::from_millis(30);
const PACE_EVERY: usize = 32;

const LOSS_EVERY: Duration = Duration::from_millis(200);
const REPORT_EVERY: Duration = Duration::from_millis(250);
const REPORT_LEAST: u64 = 32;
const REPORT_LONGEST: Duration = Duration::from_secs(1);
const REPORT_FRESH: Duration = Duration::from_secs(2);
const SETTLED: Duration = Duration::from_millis(10);

// ---- GF(2^8), irreducible polynomial 0x11d ----

#[allow(clippy::indexing_slicing)]
const fn gf_tables() -> ([u8; 512], [u8; 256]) {
    let mut exp = [0u8; 512];
    let mut log = [0u8; 256];
    let mut x: u16 = 1;
    let mut i = 0;
    while i < 255 {
        exp[i] = x as u8;
        log[x as usize] = i as u8;
        x <<= 1;
        if x & 0x100 != 0 {
            x ^= 0x11d;
        }
        i += 1;
    }
    while i < 512 {
        exp[i] = exp[i - 255];
        i += 1;
    }
    (exp, log)
}

static GF: ([u8; 512], [u8; 256]) = gf_tables();

#[inline]
fn gf_log(a: u8) -> usize {
    usize::from(GF.1.get(usize::from(a)).copied().unwrap_or(0))
}

#[inline]
fn gf_exp(idx: usize) -> u8 {
    GF.0.get(idx).copied().unwrap_or(0)
}

#[inline]
fn gf_mul(a: u8, b: u8) -> u8 {
    if a == 0 || b == 0 {
        return 0;
    }
    gf_exp(gf_log(a) + gf_log(b))
}

#[inline]
fn gf_inv(a: u8) -> u8 {
    if a == 0 {
        return 0;
    }
    gf_exp(255 - gf_log(a))
}

fn mul_table() -> &'static [[u8; 256]; 256] {
    static TABLE: OnceLock<Box<[[u8; 256]; 256]>> = OnceLock::new();
    TABLE.get_or_init(|| {
        let mut t = Box::new([[0u8; 256]; 256]);
        for (a, row) in t.iter_mut().enumerate() {
            for (b, slot) in row.iter_mut().enumerate() {
                *slot = gf_mul(a as u8, b as u8);
            }
        }
        t
    })
}

fn mul_acc(dst: &mut [u8], src: &[u8], c: u8) {
    match c {
        0 => {}
        1 => {
            for (d, s) in dst.iter_mut().zip(src.iter()) {
                *d ^= *s;
            }
        }
        _ => {
            let Some(row) = mul_table().get(usize::from(c)) else {
                return;
            };
            for (d, s) in dst.iter_mut().zip(src.iter()) {
                *d ^= row.get(usize::from(*s)).copied().unwrap_or(0);
            }
        }
    }
}

#[inline]
fn cauchy(i: usize, j: usize, k: usize) -> u8 {
    gf_inv(((k + i) as u8) ^ (j as u8))
}

/// Encodes `m` systematic Cauchy Reed-Solomon parity shards for equal-length `data` shards.
pub fn rs_encode(data: &[Vec<u8>], m: usize) -> Vec<Vec<u8>> {
    let k = data.len();
    let len = data.first().map_or(0, Vec::len);
    (0..m)
        .map(|i| {
            let mut p = vec![0u8; len];
            for (j, d) in data.iter().enumerate() {
                mul_acc(&mut p, d, cauchy(i, j, k));
            }
            p
        })
        .collect()
}

/// Recovers all `k` data shards from any `k` received data/parity shards of length `len`.
pub fn rs_decode(k: usize, shards: &[Option<Vec<u8>>], len: usize) -> Option<Vec<Vec<u8>>> {
    if k == 0 || shards.len() < k {
        return None;
    }
    if shards.iter().take(k).all(Option::is_some) {
        let mut fast = Vec::with_capacity(k);
        for slot in shards.iter().take(k) {
            fast.push(slot.clone()?);
        }
        return Some(fast);
    }

    let chosen: Vec<usize> = shards
        .iter()
        .enumerate()
        .filter_map(|(i, s)| s.is_some().then_some(i))
        .take(k)
        .collect();
    if chosen.len() < k {
        return None;
    }

    let mut a: Vec<Vec<u8>> = chosen
        .iter()
        .map(|&i| {
            (0..k)
                .map(|j| {
                    if i < k {
                        u8::from(i == j)
                    } else {
                        cauchy(i - k, j, k)
                    }
                })
                .collect()
        })
        .collect();
    let mut inv: Vec<Vec<u8>> = (0..k)
        .map(|i| (0..k).map(|j| u8::from(i == j)).collect())
        .collect();

    for col in 0..k {
        let pivot =
            (col..k).find(|&r| a.get(r).and_then(|row| row.get(col)).copied() != Some(0))?;
        a.swap(col, pivot);
        inv.swap(col, pivot);
        let diag = a.get(col).and_then(|row| row.get(col)).copied()?;
        let scale = gf_inv(diag);
        if let Some(a_col) = a.get_mut(col) {
            for cell in a_col.iter_mut() {
                *cell = gf_mul(*cell, scale);
            }
        }
        if let Some(inv_col) = inv.get_mut(col) {
            for cell in inv_col.iter_mut() {
                *cell = gf_mul(*cell, scale);
            }
        }
        let a_pivot = a.get(col)?.clone();
        let inv_pivot = inv.get(col)?.clone();
        for r in 0..k {
            if r == col {
                continue;
            }
            let f = a.get(r).and_then(|row| row.get(col)).copied().unwrap_or(0);
            if f == 0 {
                continue;
            }
            if let Some(a_row) = a.get_mut(r) {
                for (cell, &pv) in a_row.iter_mut().zip(a_pivot.iter()) {
                    *cell ^= gf_mul(f, pv);
                }
            }
            if let Some(inv_row) = inv.get_mut(r) {
                for (cell, &pv) in inv_row.iter_mut().zip(inv_pivot.iter()) {
                    *cell ^= gf_mul(f, pv);
                }
            }
        }
    }

    let mut out = Vec::with_capacity(k);
    for j in 0..k {
        if let Some(Some(existing)) = shards.get(j) {
            out.push(existing.clone());
        } else {
            let mut d = vec![0u8; len];
            let inv_row = inv.get(j)?;
            for (c, &idx) in chosen.iter().enumerate() {
                let factor = inv_row.get(c).copied().unwrap_or(0);
                let src = shards.get(idx).and_then(Option::as_ref)?;
                mul_acc(&mut d, src, factor);
            }
            out.push(d);
        }
    }
    Some(out)
}

// ---- Pairing-secret AEAD + HMAC keys ----

struct KeyMaterial64;

impl hkdf::KeyType for KeyMaterial64 {
    fn len(&self) -> usize {
        64
    }
}

/// Cryptographic keys derived from the `svc:screen` pairing secret + negotiated `token`.
pub struct ScreenDgramKeys {
    aead: LessSafeKey,
    mac: hmac::Key,
    token: u32,
}

impl ScreenDgramKeys {
    /// Derives independent AES-256-GCM (frame encryption) and HMAC-SHA256 (control auth) keys.
    pub fn derive(secret: [u8; 32], token: u32) -> io::Result<Self> {
        let prk = hkdf::Salt::new(hkdf::HKDF_SHA256, &secret).extract(&token.to_be_bytes());
        let mut material = [0u8; 64];
        prk.expand(&[b"okou-screen-dgram-v1"], KeyMaterial64)
            .and_then(|okm| okm.fill(&mut material))
            .map_err(|_| io::Error::from(io::ErrorKind::InvalidData))?;
        let aead_slice = material
            .get(..32)
            .ok_or_else(|| io::Error::from(io::ErrorKind::InvalidData))?;
        let mac_slice = material
            .get(32..64)
            .ok_or_else(|| io::Error::from(io::ErrorKind::InvalidData))?;
        let unbound = UnboundKey::new(&AES_256_GCM, aead_slice)
            .map_err(|_| io::Error::from(io::ErrorKind::InvalidData))?;
        Ok(Self {
            aead: LessSafeKey::new(unbound),
            mac: hmac::Key::new(hmac::HMAC_SHA256, mac_slice),
            token,
        })
    }

    fn frame_nonce(&self, seq: u32, key: bool) -> Nonce {
        let mut bytes = [0u8; 12];
        let tok = self.token.to_be_bytes();
        let seq_b = seq.to_be_bytes();
        bytes[0] = tok[0];
        bytes[1] = tok[1];
        bytes[2] = tok[2];
        bytes[3] = tok[3];
        bytes[7] = u8::from(key);
        bytes[8] = seq_b[0];
        bytes[9] = seq_b[1];
        bytes[10] = seq_b[2];
        bytes[11] = seq_b[3];
        Nonce::assume_unique_for_key(bytes)
    }

    fn frame_aad(&self, seq: u32, key: bool) -> [u8; 10] {
        let tok = self.token.to_be_bytes();
        let seq_b = seq.to_be_bytes();
        [
            MAGIC,
            u8::from(key),
            tok[0],
            tok[1],
            tok[2],
            tok[3],
            seq_b[0],
            seq_b[1],
            seq_b[2],
            seq_b[3],
        ]
    }

    fn encrypt_frame(&self, seq: u32, kind: u8, payload: &[u8]) -> io::Result<Vec<u8>> {
        let key = kind == FRAME_KEY;
        let mut out = Vec::with_capacity(1 + payload.len() + AEAD_TAG_LEN);
        out.push(kind);
        out.extend_from_slice(payload);
        let nonce = self.frame_nonce(seq, key);
        let aad = self.frame_aad(seq, key);
        let tag = self
            .aead
            .seal_in_place_separate_tag(nonce, Aad::from(&aad), &mut out)
            .map_err(|_| io::Error::from(io::ErrorKind::InvalidData))?;
        out.extend_from_slice(tag.as_ref());
        Ok(out)
    }

    fn decrypt_frame(&self, seq: u32, key: bool, mut ciphertext: Vec<u8>) -> Option<(u8, Vec<u8>)> {
        if ciphertext.len() < 1 + AEAD_TAG_LEN {
            return None;
        }
        let nonce = self.frame_nonce(seq, key);
        let aad = self.frame_aad(seq, key);
        let plaintext = self
            .aead
            .open_in_place(nonce, Aad::from(&aad), &mut ciphertext)
            .ok()?;
        let (&kind, rest) = plaintext.split_first()?;
        if !matches!(kind, FRAME_KEY | FRAME_DELTA) {
            return None;
        }
        Some((kind, rest.to_vec()))
    }

    fn sign_control(&self, body: [u8; CONTROL_BODY_LEN]) -> Vec<u8> {
        let tag = hmac::sign(&self.mac, &body);
        let mut out = Vec::with_capacity(CONTROL_LEN);
        out.extend_from_slice(&body);
        if let Some(prefix) = tag.as_ref().get(..CONTROL_TAG_LEN) {
            out.extend_from_slice(prefix);
        }
        out
    }

    fn verify_control(&self, d: &[u8]) -> Option<[u8; CONTROL_BODY_LEN]> {
        if d.len() != CONTROL_LEN {
            return None;
        }
        let body_slice = d.get(..CONTROL_BODY_LEN)?;
        let tag_slice = d.get(CONTROL_BODY_LEN..CONTROL_LEN)?;
        let expected = hmac::sign(&self.mac, body_slice);
        let expected_prefix = expected.as_ref().get(..CONTROL_TAG_LEN)?;
        if !constant_time_eq(tag_slice, expected_prefix) {
            return None;
        }
        let body: [u8; CONTROL_BODY_LEN] = body_slice.try_into().ok()?;
        Some(body)
    }

    /// Builds an HMAC-authenticated `KIND_REPORT` loss feedback datagram.
    pub fn build_report(&self, ppm: u32, shards: u32) -> Vec<u8> {
        let mut body = [0u8; CONTROL_BODY_LEN];
        body[0] = MAGIC;
        body[1] = KIND_REPORT;
        let tok = self.token.to_be_bytes();
        let ppm_b = ppm.min(1_000_000).to_be_bytes();
        let sh_b = shards.to_be_bytes();
        body[2..6].copy_from_slice(&tok);
        body[6..10].copy_from_slice(&ppm_b);
        body[10..14].copy_from_slice(&sh_b);
        self.sign_control(body)
    }

    /// Parses and authenticates a `KIND_REPORT` datagram into `(ppm, shards)`.
    pub fn parse_report(&self, d: &[u8]) -> Option<(u32, u32)> {
        let body = self.verify_control(d)?;
        if body[0] != MAGIC || body[1] != KIND_REPORT {
            return None;
        }
        let token = u32::from_be_bytes([body[2], body[3], body[4], body[5]]);
        if token != self.token {
            return None;
        }
        let ppm = u32::from_be_bytes([body[6], body[7], body[8], body[9]]);
        let shards = u32::from_be_bytes([body[10], body[11], body[12], body[13]]);
        (ppm <= 1_000_000).then_some((ppm, shards))
    }

    /// Builds an HMAC-authenticated `KIND_KEYFRAME` refresh request datagram.
    pub fn build_keyframe_request(&self, last_seq: u32) -> Vec<u8> {
        let mut body = [0u8; CONTROL_BODY_LEN];
        body[0] = MAGIC;
        body[1] = KIND_KEYFRAME;
        body[2..6].copy_from_slice(&self.token.to_be_bytes());
        body[6..10].copy_from_slice(&last_seq.to_be_bytes());
        self.sign_control(body)
    }

    /// Verifies a `KIND_KEYFRAME` datagram for this view's `token`.
    pub fn parse_keyframe_request(&self, d: &[u8]) -> Option<u32> {
        let body = self.verify_control(d)?;
        if body[0] != MAGIC || body[1] != KIND_KEYFRAME {
            return None;
        }
        let token = u32::from_be_bytes([body[2], body[3], body[4], body[5]]);
        if token != self.token {
            return None;
        }
        Some(u32::from_be_bytes([body[6], body[7], body[8], body[9]]))
    }
}

fn constant_time_eq(a: &[u8], b: &[u8]) -> bool {
    if a.len() != b.len() {
        return false;
    }
    let mut diff = 0u8;
    for (&x, &y) in a.iter().zip(b.iter()) {
        diff |= x ^ y;
    }
    diff == 0
}

// ---- Wire Header & Parity / Pacing Policy ----

/// 16-byte header carried at the start of every video shard datagram.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub struct Head {
    pub kind: u8,
    pub key: bool,
    pub token: u32,
    pub epoch: u8,
    pub seq: u32,
    pub block: u8,
    pub blocks: u8,
    pub k: u8,
    pub m: u8,
    pub shard: u8,
}

impl Head {
    fn put(&self, out: &mut Vec<u8>) {
        out.push(MAGIC);
        out.push((self.kind & 7) | if self.key { FLAG_KEY } else { 0 });
        out.extend_from_slice(&self.token.to_be_bytes());
        out.push(self.epoch);
        out.extend_from_slice(&self.seq.to_be_bytes());
        out.extend_from_slice(&[self.block, self.blocks, self.k, self.m, self.shard]);
    }

    /// Parses and validates a 16-byte video shard header.
    pub fn of(d: &[u8]) -> Option<Self> {
        if d.len() <= HEADER_LEN || d.first().copied() != Some(MAGIC) {
            return None;
        }
        let b1 = *d.get(1)?;
        let h = Self {
            kind: b1 & 7,
            key: b1 & FLAG_KEY != 0,
            token: u32::from_be_bytes([*d.get(2)?, *d.get(3)?, *d.get(4)?, *d.get(5)?]),
            epoch: *d.get(6)?,
            seq: u32::from_be_bytes([*d.get(7)?, *d.get(8)?, *d.get(9)?, *d.get(10)?]),
            block: *d.get(11)?,
            blocks: *d.get(12)?,
            k: *d.get(13)?,
            m: *d.get(14)?,
            shard: *d.get(15)?,
        };
        let valid = h.kind == KIND_VIDEO
            && h.token != 0
            && h.seq != 0
            && h.blocks >= 1
            && h.block < h.blocks
            && (1..=MAX_K as u8).contains(&h.k)
            && h.m <= MAX_M as u8
            && h.shard < h.k.saturating_add(h.m);
        valid.then_some(h)
    }
}

/// Adaptive RS-FEC parity shard count for a block of `k` data shards under observed loss rate `loss`.
pub fn parity_for(k: usize, key: bool, loss: f64) -> usize {
    let least = if k <= 1 {
        usize::from(key || loss > 0.0)
    } else if key {
        ((k as f64 * 0.15).ceil() as usize).max(2)
    } else {
        k.div_ceil(10)
    };
    let m = if loss > 0.005 {
        let m = ((k as f64) * (loss * 3.0 + 0.14).clamp(0.16, 0.42)).ceil() as usize;
        let bursts = if loss >= 0.04 && k >= 12 {
            6
        } else if loss >= 0.02 && k >= 4 {
            4.min(k)
        } else {
            0
        };
        m.max(least).max(bursts).max(if key { 2 } else { 1 })
    } else {
        least
    };
    m.min(MAX_M)
}

/// Target send deadline for shard `index` of a `total`-shard frame started at `start`.
pub fn pace_deadline(start: Instant, index: usize, total: usize, key: bool) -> Option<Instant> {
    if total <= PACE_SMALL || index == 0 || !index.is_multiple_of(PACE_BATCH) {
        return None;
    }
    let batches = total.div_ceil(PACE_BATCH);
    if batches <= 1 {
        return None;
    }
    let intervals = (batches - 1) as u64;
    let batch_idx = ((index / PACE_BATCH) as u64).min(intervals);
    let cap = if key {
        if total > PACE_LARGE_KEY_SHARDS {
            PACE_MOST_KEY_LARGE
        } else {
            PACE_MOST_KEY
        }
    } else {
        PACE_MOST
    };
    let budget_us = (total as u64)
        .saturating_mul(PACE_US_PER_SHARD)
        .min(cap.as_micros() as u64);
    let offset_us = budget_us.saturating_mul(batch_idx) / intervals;
    Some(start + Duration::from_micros(offset_us))
}

/// Shards an encrypted frame body into RS-FEC protected QUIC datagrams sized for `max_datagram`.
///
/// Returns `(datagrams, last_block_parity)` or `None` if the frame exceeds 255 blocks or MTU is tiny.
pub fn datagrams_of(
    token: u32,
    key: bool,
    seq: u32,
    body: &[u8],
    max_datagram: usize,
    loss: f64,
) -> Option<(Vec<Vec<u8>>, usize)> {
    let cap = max_datagram.saturating_sub(HEADER_LEN + 2).min(SHARD_MOST);
    if cap == 0 || token == 0 || seq == 0 {
        return None;
    }
    let n = body.len().div_ceil(cap).max(1);
    let blocks = n.div_ceil(MAX_K);
    if blocks > 255 {
        return None;
    }
    let (base, extra) = (n / blocks, n % blocks);
    let mut out = Vec::new();
    let mut shard_at = 0usize;
    let mut last_parity = 0usize;

    for b in 0..blocks {
        let k = base + usize::from(b < extra);
        let m = parity_for(k, key, loss);
        last_parity = m;
        let mut pieces = Vec::with_capacity(k);
        for s in shard_at..(shard_at + k) {
            let start = s.saturating_mul(cap).min(body.len());
            let end = (s + 1).saturating_mul(cap).min(body.len());
            pieces.push(body.get(start..end).unwrap_or_default());
        }
        shard_at += k;

        let len = 2 + pieces.iter().map(|p| p.len()).max().unwrap_or(0);
        let data: Vec<Vec<u8>> = pieces
            .iter()
            .map(|p| {
                let mut d = Vec::with_capacity(len);
                d.extend_from_slice(&(p.len() as u16).to_be_bytes());
                d.extend_from_slice(p);
                d.resize(len, 0);
                d
            })
            .collect();
        let parity = rs_encode(&data, m);
        for (i, shard) in data.iter().chain(parity.iter()).enumerate() {
            let mut d = Vec::with_capacity(HEADER_LEN + shard.len());
            Head {
                kind: KIND_VIDEO,
                key,
                token,
                epoch: 0,
                seq,
                block: b as u8,
                blocks: blocks as u8,
                k: k as u8,
                m: m as u8,
                shard: i as u8,
            }
            .put(&mut d);
            let used = if i < k {
                2 + pieces.get(i).map_or(0, |p| p.len())
            } else {
                shard.len()
            };
            d.extend_from_slice(shard.get(..used).unwrap_or_default());
            out.push(d);
        }
    }
    Some((out, last_parity))
}

// ---- Loss Tracking ----

#[derive(Default)]
struct PeerLoss(StdMutex<Option<(f64, Instant)>>);

impl PeerLoss {
    fn heard(&self, ppm: u32, now: Instant) {
        *self.0.lock().unwrap_or_else(|e| e.into_inner()) =
            Some((f64::from(ppm) / 1_000_000.0, now));
    }

    fn at(&self, now: Instant) -> f64 {
        match *self.0.lock().unwrap_or_else(|e| e.into_inner()) {
            Some((loss, at)) if now.saturating_duration_since(at) < REPORT_FRESH => loss,
            _ => 0.0,
        }
    }
}

#[derive(Default)]
struct LossMeter {
    last: Option<(Instant, u64, u64)>,
    rate: f64,
}

impl LossMeter {
    fn update(&mut self, now: Instant, lost: u64, sent: u64) -> f64 {
        match self.last {
            Some((at, _, _)) if now.saturating_duration_since(at) < LOSS_EVERY => {}
            Some((_, l, s)) => {
                let dl = lost.saturating_sub(l);
                let ds = sent.saturating_sub(s);
                if ds > 0 {
                    self.rate = (dl as f64 / ds as f64).min(1.0);
                }
                self.last = Some((now, lost, sent));
            }
            None => self.last = Some((now, lost, sent)),
        }
        self.rate
    }

    fn of(&mut self, conn: &Connection) -> f64 {
        let now = Instant::now();
        if matches!(self.last, Some((at, _, _)) if now.saturating_duration_since(at) < LOSS_EVERY) {
            return self.rate;
        }
        let (mut lost, mut sent) = (0u64, 0u64);
        for p in conn.paths().iter() {
            let s = p.stats();
            lost = lost.saturating_add(s.lost_packets);
            sent = sent.saturating_add(s.udp_tx.datagrams);
        }
        self.update(now, lost, sent)
    }
}

/// Sender-side V3 QUIC datagram + adaptive RS-FEC video transport (zero WebRTC).
pub struct ScreenDgramSender {
    token: u32,
    conn: Connection,
    keys: Arc<ScreenDgramKeys>,
    seq: u32,
    fell_back: bool,
    loss: LossMeter,
    peer_loss: Arc<PeerLoss>,
    last_parity: usize,
    feedback_task: JoinHandle<()>,
}

impl Drop for ScreenDgramSender {
    fn drop(&mut self) {
        self.feedback_task.abort();
    }
}

impl ScreenDgramSender {
    /// Creates a V3 datagram video sender if `conn.max_datagram_size() >= DATAGRAM_LEAST`.
    ///
    /// Works identically on **direct UDP** and **relayed (`iroh-relay`)** paths; returns `None`
    /// only when the negotiated QUIC connection does not support `>= 1024`-byte datagrams.
    pub fn new(
        conn: Connection,
        token: u32,
        secret: [u8; 32],
        refresh: mpsc::Sender<()>,
    ) -> io::Result<Option<Self>> {
        if token == 0 || conn.max_datagram_size().is_none_or(|n| n < DATAGRAM_LEAST) {
            return Ok(None);
        }
        let keys = Arc::new(ScreenDgramKeys::derive(secret, token)?);
        let peer_loss = Arc::new(PeerLoss::default());

        let rx_conn = conn.clone();
        let rx_keys = keys.clone();
        let rx_loss = peer_loss.clone();
        let feedback_task = tokio::spawn(async move {
            while let Ok(dgram) = rx_conn.read_datagram().await {
                if let Some((ppm, _shards)) = rx_keys.parse_report(&dgram) {
                    rx_loss.heard(ppm, Instant::now());
                    continue;
                }
                if rx_keys.parse_keyframe_request(&dgram).is_some() {
                    let _ = refresh.try_send(());
                }
            }
        });

        Ok(Some(Self {
            token,
            conn,
            keys,
            seq: 0,
            fell_back: false,
            loss: LossMeter::default(),
            peer_loss,
            last_parity: 0,
            feedback_task,
        }))
    }

    /// Returns the currently observed loss rate (max of connection stats and receiver `KIND_REPORT`).
    pub fn current_loss(&mut self) -> f64 {
        self.loss
            .of(&self.conn)
            .max(self.peer_loss.at(Instant::now()))
    }

    /// Returns the parity shard count used on the most recent sent block.
    pub fn last_parity(&self) -> usize {
        self.last_parity
    }

    /// Encrypts, RS-FEC shards, micro-paces, and transmits one `OKS2` video frame as QUIC datagrams.
    ///
    /// Returns `Ok(true)` if sent over datagrams, `Ok(false)` if the sender fell back to the
    /// reliable stream (e.g. MTU dropped below `DATAGRAM_LEAST`), or `Err` if the connection died.
    pub async fn send_frame(&mut self, kind: u8, payload: &[u8]) -> io::Result<bool> {
        if self.fell_back || !matches!(kind, FRAME_KEY | FRAME_DELTA) {
            return Ok(false);
        }
        let Some(max_dgram) = self
            .conn
            .max_datagram_size()
            .filter(|&n| n >= DATAGRAM_LEAST)
        else {
            self.fell_back = true;
            return Ok(false);
        };
        let Some(next_seq) = self.seq.checked_add(1) else {
            // Never reuse a 32-bit sequence nonce under the same key.
            self.fell_back = true;
            return Ok(false);
        };
        self.seq = next_seq;
        let key = kind == FRAME_KEY;
        let loss = self.current_loss();
        let ciphertext = self.keys.encrypt_frame(next_seq, kind, payload)?;
        let Some((datagrams, parity)) =
            datagrams_of(self.token, key, next_seq, &ciphertext, max_dgram, loss)
        else {
            self.fell_back = true;
            return Ok(false);
        };
        self.last_parity = parity;

        let start = Instant::now();
        let total = datagrams.len();
        for (idx, dgram) in datagrams.into_iter().enumerate() {
            if let Some(deadline) = pace_deadline(start, idx, total, key) {
                if Instant::now() < deadline {
                    tokio::time::sleep_until(deadline).await;
                } else if idx.is_multiple_of(PACE_EVERY) {
                    tokio::task::yield_now().await;
                }
            }
            match self.conn.send_datagram_wait(Bytes::from(dgram)).await {
                Ok(()) => {}
                Err(SendDatagramError::ConnectionLost(err)) => {
                    return Err(io::Error::new(io::ErrorKind::ConnectionReset, err));
                }
                Err(_) => {
                    self.fell_back = true;
                    return Ok(false);
                }
            }
        }
        Ok(true)
    }
}

// ---- Receiver Reassembly + RS-FEC + Adaptive Gap Wait + Feedback ----

/// Shard loss accumulator for periodic `KIND_REPORT` feedback.
#[derive(Default, Debug, Clone, Copy, PartialEq, Eq)]
pub struct LossCount {
    pub missing: u64,
    pub shards: u64,
    since: Option<Instant>,
}

impl LossCount {
    fn had(&mut self, got: usize, top: usize, now: Instant) {
        self.since.get_or_insert(now);
        self.shards = self.shards.saturating_add(top as u64);
        self.missing = self.missing.saturating_add(top.saturating_sub(got) as u64);
    }

    fn let_go(&mut self, p: &Pending, now: Instant) {
        self.since.get_or_insert(now);
        let settled = now.saturating_duration_since(p.first) >= SETTLED;
        for b in p.blocks.iter().flatten().filter(|b| b.data.is_none()) {
            let all = if settled { b.k + b.m } else { b.top };
            self.shards = self.shards.saturating_add(all as u64);
            self.missing = self
                .missing
                .saturating_add(all.saturating_sub(b.got) as u64);
        }
    }

    fn report(&mut self, now: Instant) -> Option<(u32, u32)> {
        let since = *self.since.get_or_insert(now);
        if self.shards == 0 {
            self.since = Some(now);
            return None;
        }
        let gone = now.saturating_duration_since(since);
        if gone < REPORT_EVERY || (self.shards < REPORT_LEAST && gone < REPORT_LONGEST) {
            return None;
        }
        let ppm = (self.missing.min(self.shards).saturating_mul(1_000_000) / self.shards) as u32;
        let count = self.shards.min(u64::from(u32::MAX)) as u32;
        *self = Self {
            since: Some(now),
            ..Self::default()
        };
        Some((ppm, count))
    }
}

struct Block {
    k: usize,
    m: usize,
    shards: Vec<Option<Vec<u8>>>,
    have: usize,
    len: usize,
    data: Option<Vec<u8>>,
    got: usize,
    top: usize,
    recovered_via_fec: bool,
}

struct Pending {
    key: bool,
    blocks: Vec<Option<Block>>,
    done: usize,
    first: Instant,
    last_activity: Instant,
    multi_shard: bool,
    whole: Option<(Vec<u8>, Instant, bool)>,
}

impl Pending {
    fn new(h: &Head, now: Instant) -> Self {
        Self {
            key: h.key,
            blocks: (0..usize::from(h.blocks)).map(|_| None).collect(),
            done: 0,
            first: now,
            last_activity: now,
            multi_shard: h.blocks > 1 || h.k > 1,
            whole: None,
        }
    }

    fn take(&mut self, h: &Head, shard: &[u8], now: Instant, count: &mut LossCount) -> bool {
        if self.whole.is_some()
            || usize::from(h.blocks) != self.blocks.len()
            || h.key != self.key
            || shard.len() < 2
        {
            return false;
        }
        let k = usize::from(h.k);
        let m = usize::from(h.m);
        let b_idx = usize::from(h.block);
        let s_idx = usize::from(h.shard);
        let Some(slot) = self.blocks.get_mut(b_idx) else {
            return false;
        };
        let block = slot.get_or_insert_with(|| Block {
            k,
            m,
            shards: vec![None; k + m],
            have: 0,
            len: 0,
            data: None,
            got: 0,
            top: 0,
            recovered_via_fec: false,
        });
        if block.k != k
            || block.m != m
            || block.data.is_some()
            || block.shards.get(s_idx).is_none_or(Option::is_some)
        {
            return false;
        }
        self.last_activity = now;
        block.got += 1;
        block.top = block.top.max(s_idx + 1);
        if s_idx >= k {
            if block.len != 0 && block.len != shard.len() {
                return false;
            }
            block.len = shard.len();
        }
        if let Some(cell) = block.shards.get_mut(s_idx) {
            *cell = Some(shard.to_vec());
        }
        block.have += 1;
        self.try_complete_block(b_idx, now, count)
    }

    fn try_complete_block(&mut self, b_idx: usize, now: Instant, count: &mut LossCount) -> bool {
        let Some(Some(block)) = self.blocks.get_mut(b_idx) else {
            return false;
        };
        if block.have < block.k {
            return false;
        }
        let all_data = block.shards.iter().take(block.k).all(Option::is_some);
        let decoded = if all_data {
            let mut out = Vec::with_capacity(block.k);
            for slot in block.shards.iter().take(block.k) {
                let Some(bytes) = slot.as_ref() else {
                    return false;
                };
                out.push(bytes.clone());
            }
            out
        } else {
            if block.len == 0 {
                return false;
            }
            let len = block.len;
            let padded: Vec<Option<Vec<u8>>> = block
                .shards
                .iter()
                .enumerate()
                .map(|(i, s)| {
                    s.as_ref().map(|bytes| {
                        let mut v = bytes.clone();
                        if i < block.k {
                            v.resize(len, 0);
                        }
                        v
                    })
                })
                .collect();
            let Some(d) = rs_decode(block.k, &padded, len) else {
                return false;
            };
            d
        };

        let mut data = Vec::new();
        for shard in &decoded {
            let (Some(&hi), Some(&lo)) = (shard.first(), shard.get(1)) else {
                block.shards.iter_mut().for_each(|s| *s = None);
                block.have = 0;
                return false;
            };
            let n = usize::from(u16::from_be_bytes([hi, lo]));
            let Some(chunk) = shard.get(2..2 + n) else {
                block.shards.iter_mut().for_each(|s| *s = None);
                block.have = 0;
                return false;
            };
            data.extend_from_slice(chunk);
        }

        block.recovered_via_fec = !all_data;
        block.data = Some(data);
        block.shards.clear();
        count.had(block.got, block.top, now);
        self.done += 1;
        if self.done < self.blocks.len() {
            return false;
        }

        let mut frame = Vec::new();
        let mut recovered = false;
        for blk in &mut self.blocks {
            if let Some(b) = blk.as_mut() {
                recovered |= b.recovered_via_fec;
                if let Some(bytes) = b.data.as_mut() {
                    frame.append(bytes);
                }
            }
        }
        self.whole = Some((frame, now, recovered));
        true
    }
}

/// Counters exposed by [`ScreenDgramReassembler`] for diagnostics and acceptance verification.
#[derive(Default, Debug, Clone, Copy, PartialEq, Eq)]
pub struct ReceiverStats {
    pub frames_delivered: u64,
    pub frames_recovered_fec: u64,
    pub frames_given_up: u64,
    pub keyframe_requests: u64,
    pub reports_sent: u64,
    pub decrypt_failures: u64,
}

fn retain_counted(
    pending: &mut BTreeMap<u32, Pending>,
    count: &mut LossCount,
    now: Instant,
    mut keep: impl FnMut(u32, &Pending) -> bool,
) {
    pending.retain(|&seq, p| {
        let kept = keep(seq, p);
        if !kept {
            count.let_go(p, now);
        }
        kept
    });
}

/// Receiver-side V3 QUIC datagram RS-FEC reassembler, AEAD decryptor, and loss/keyframe reporter.
pub struct ScreenDgramReassembler {
    token: u32,
    keys: ScreenDgramKeys,
    pending: BTreeMap<u32, Pending>,
    last_seq: u32,
    broken: bool,
    ready: VecDeque<(u8, Vec<u8>)>,
    want_keyframe: bool,
    asked_keyframe: Option<Instant>,
    wait_from: Option<Instant>,
    clock: Option<Instant>,
    jitter_us: f64,
    pub loss: LossCount,
    pub stats: ReceiverStats,
}

impl ScreenDgramReassembler {
    /// Creates a reassembler authenticated with the `svc:screen` pairing `secret` and `token`.
    pub fn new(token: u32, secret: [u8; 32]) -> io::Result<Self> {
        Ok(Self {
            token,
            keys: ScreenDgramKeys::derive(secret, token)?,
            pending: BTreeMap::new(),
            last_seq: 0,
            broken: false,
            ready: VecDeque::new(),
            want_keyframe: false,
            asked_keyframe: None,
            wait_from: None,
            clock: None,
            jitter_us: 0.0,
            loss: LossCount::default(),
            stats: ReceiverStats::default(),
        })
    }

    /// Adaptive reorder/gap wait: `12 ms` on a clean link, expanding up to `45 ms` under jitter.
    pub fn gap_wait(&self) -> Duration {
        let target_us = (self.jitter_us * 2.0).round() as u64;
        Duration::from_micros(target_us).clamp(GAP_WAIT_MIN, GAP_WAIT_MAX)
    }

    fn record_jitter(&mut self, sample: Duration) {
        let sample_us = sample.as_micros() as f64;
        let alpha = if sample_us > self.jitter_us {
            0.35
        } else {
            0.03
        };
        self.jitter_us += alpha * (sample_us - self.jitter_us);
    }

    /// Ingests one incoming QUIC datagram shard.
    pub fn push_datagram(&mut self, d: &[u8], now: Instant) {
        let Some(h) = Head::of(d) else {
            return;
        };
        if h.token != self.token || h.seq <= self.last_seq {
            return;
        }
        let Some(shard) = d.get(HEADER_LEN..) else {
            return;
        };
        self.clock = Some(now);
        let whole = self
            .pending
            .entry(h.seq)
            .or_insert_with(|| Pending::new(&h, now))
            .take(&h, shard, now, &mut self.loss);

        let jitter_sample = if whole {
            let p = self.pending.get(&h.seq);
            let span = p
                .map(|p| now.saturating_duration_since(p.first))
                .unwrap_or(Duration::ZERO);
            let multi = p.is_some_and(|p| p.multi_shard);
            let reorder = if h.seq == self.last_seq.wrapping_add(1) {
                self.wait_from
                    .map(|wf| now.saturating_duration_since(wf))
                    .unwrap_or(Duration::ZERO)
            } else {
                Duration::ZERO
            };
            let sample = span.max(reorder);
            (multi || !sample.is_zero()).then_some(sample)
        } else {
            None
        };

        let mut lost_next = false;
        while self.pending.len() > WINDOW {
            if let Some((oldest, p)) = self.pending.pop_first() {
                self.loss.let_go(&p, now);
                lost_next |= oldest == self.last_seq.wrapping_add(1) && !self.broken;
            }
        }
        if let Some(sample) = jitter_sample {
            self.record_jitter(sample);
        }
        if lost_next {
            self.give_up();
        }
        if whole {
            self.advance(now);
            if self.broken {
                self.want_keyframe = true;
            }
        }
    }

    fn advance(&mut self, now: Instant) {
        loop {
            let next = self.last_seq.wrapping_add(1);
            if !self.broken
                && self.pending.get(&next).is_some_and(|p| p.whole.is_some())
                && let Some(p) = self.pending.remove(&next)
            {
                self.deliver_frame(next, p);
                continue;
            }
            let next_key = self
                .pending
                .iter()
                .find(|(s, p)| p.key && p.whole.is_some() && **s > self.last_seq)
                .map(|(s, _)| *s);
            if let Some(s) = next_key
                && let Some(p) = self.pending.remove(&s)
            {
                retain_counted(&mut self.pending, &mut self.loss, now, |q, _| q > s);
                self.broken = false;
                self.want_keyframe = false;
                self.deliver_frame(s, p);
                continue;
            }
            break;
        }

        if self.broken {
            return;
        }
        let next = self.last_seq.wrapping_add(1);
        let gap_wait = self.gap_wait();
        let next_p = self.pending.get(&next);
        let stale_max = |p: &Pending| if p.key { STALE_MAX_KEY } else { STALE_MAX };
        let next_active = next_p.is_some_and(|p| {
            now.saturating_duration_since(p.last_activity) < gap_wait
                && now.saturating_duration_since(p.first) < stale_max(p)
        });
        let after = self
            .pending
            .iter()
            .filter_map(|(s, p)| {
                (*s > next)
                    .then(|| p.whole.as_ref().map(|(_, at, _)| (*s, *at)))
                    .flatten()
            })
            .next_back();

        match after {
            Some((s, _)) if s > next.wrapping_add(4) => self.give_up(),
            Some((s, at)) if s >= next.wrapping_add(2) => {
                if !next_active {
                    self.give_up();
                } else {
                    let from = *self.wait_from.get_or_insert(at);
                    if now.saturating_duration_since(from) >= gap_wait {
                        self.give_up();
                    }
                }
            }
            Some((_, at)) => {
                let from = *self.wait_from.get_or_insert(at);
                if now.saturating_duration_since(from) >= gap_wait
                    || next_p
                        .is_some_and(|p| now.saturating_duration_since(p.first) >= stale_max(p))
                {
                    self.give_up();
                }
            }
            None => {
                self.wait_from = None;
                if next_p.is_some_and(|p| {
                    now.saturating_duration_since(p.last_activity) >= STALE
                        || now.saturating_duration_since(p.first) >= stale_max(p)
                }) {
                    self.give_up();
                }
            }
        }
    }

    fn deliver_frame(&mut self, seq: u32, mut p: Pending) {
        let Some((ciphertext, _, recovered)) = p.whole.take() else {
            return;
        };
        let Some((kind, plaintext)) = self.keys.decrypt_frame(seq, p.key, ciphertext) else {
            self.stats.decrypt_failures = self.stats.decrypt_failures.saturating_add(1);
            self.give_up();
            return;
        };
        self.last_seq = seq;
        self.wait_from = None;
        self.stats.frames_delivered = self.stats.frames_delivered.saturating_add(1);
        if recovered {
            self.stats.frames_recovered_fec = self.stats.frames_recovered_fec.saturating_add(1);
        }
        self.ready.push_back((kind, plaintext));
    }

    fn give_up(&mut self) {
        self.broken = true;
        let now = self.clock.unwrap_or_else(Instant::now);
        retain_counted(&mut self.pending, &mut self.loss, now, |_, p| p.key);
        self.wait_from = None;
        self.want_keyframe = true;
        self.stats.frames_given_up = self.stats.frames_given_up.saturating_add(1);
    }

    /// Next timer deadline at which [`Self::tick`] should be called.
    pub fn deadline(&self) -> Option<Instant> {
        if self.broken {
            return if self.want_keyframe {
                self.asked_keyframe
                    .map(|at| at + KEYFRAME_EVERY)
                    .filter(|at| self.clock.is_some_and(|now| now < *at))
            } else {
                self.asked_keyframe.map(|at| at + KEYFRAME_RETRY)
            };
        }
        let gap_wait = self.gap_wait();
        let wait = self.wait_from.map(|w| w + gap_wait);
        let next = self.last_seq.wrapping_add(1);
        let next_p = self.pending.get(&next).filter(|p| p.whole.is_none());
        let active_expire = if self.wait_from.is_some()
            && self
                .pending
                .iter()
                .any(|(s, p)| *s >= next.wrapping_add(2) && p.whole.is_some())
        {
            next_p.map(|p| p.last_activity + gap_wait)
        } else {
            None
        };
        let stale = next_p.map(|p| {
            (p.last_activity + STALE).min(p.first + if p.key { STALE_MAX_KEY } else { STALE_MAX })
        });
        [wait, active_expire, stale].into_iter().flatten().min()
    }

    /// Advances gap/stale timers and keyframe retry state.
    pub fn tick(&mut self, now: Instant) {
        self.clock = Some(now);
        if self.broken {
            if !self.want_keyframe
                && self
                    .asked_keyframe
                    .is_some_and(|at| now.saturating_duration_since(at) >= KEYFRAME_RETRY)
            {
                self.want_keyframe = true;
            }
            return;
        }
        self.advance(now);
    }

    /// Pops the next decrypted, in-order `(kind, payload)` video access unit.
    pub fn pop_frame(&mut self) -> Option<(u8, Vec<u8>)> {
        self.ready.pop_front()
    }

    /// Emits an authenticated `KIND_KEYFRAME` control datagram when recovery requires an I-frame.
    pub fn take_keyframe_request(&mut self, now: Instant) -> Option<Vec<u8>> {
        if !self.want_keyframe {
            return None;
        }
        if self
            .asked_keyframe
            .is_some_and(|at| now.saturating_duration_since(at) < KEYFRAME_EVERY)
        {
            return None;
        }
        self.want_keyframe = false;
        self.asked_keyframe = Some(now);
        self.stats.keyframe_requests = self.stats.keyframe_requests.saturating_add(1);
        Some(self.keys.build_keyframe_request(self.last_seq))
    }

    /// Emits an authenticated `KIND_REPORT` loss feedback datagram when the reporting interval elapses.
    pub fn take_report(&mut self, now: Instant) -> Option<Vec<u8>> {
        let (ppm, shards) = self.loss.report(now)?;
        self.stats.reports_sent = self.stats.reports_sent.saturating_add(1);
        Some(self.keys.build_report(ppm, shards))
    }

    /// Returns a snapshot of receiver counters.
    pub fn stats(&self) -> ReceiverStats {
        self.stats
    }
}

/// High-level async receiver for native V3 QUIC datagram video clients.
pub struct ScreenDgramReceiver {
    conn: Connection,
    reassembler: ScreenDgramReassembler,
}

impl ScreenDgramReceiver {
    /// Creates a receiver bound to `conn`, `token`, and the `svc:screen` pairing `secret`.
    pub fn new(conn: Connection, token: u32, secret: [u8; 32]) -> io::Result<Self> {
        Ok(Self {
            conn,
            reassembler: ScreenDgramReassembler::new(token, secret)?,
        })
    }

    /// Receives the next decrypted `(kind, frame_payload)` video access unit, automatically
    /// sending `KIND_REPORT` loss feedback and `KIND_KEYFRAME` refresh requests on `conn`.
    pub async fn recv_frame(&mut self) -> io::Result<(u8, Vec<u8>)> {
        loop {
            if let Some(frame) = self.reassembler.pop_frame() {
                self.flush_feedback(Instant::now());
                return Ok(frame);
            }
            let deadline = self.reassembler.deadline();
            tokio::select! {
                res = self.conn.read_datagram() => {
                    let dgram = res.map_err(|err| io::Error::new(io::ErrorKind::ConnectionReset, err))?;
                    let now = Instant::now();
                    self.reassembler.push_datagram(&dgram, now);
                    self.flush_feedback(now);
                }
                () = async {
                    if let Some(at) = deadline {
                        tokio::time::sleep_until(at).await;
                    } else {
                        std::future::pending::<()>().await;
                    }
                } => {
                    let now = Instant::now();
                    self.reassembler.tick(now);
                    self.flush_feedback(now);
                }
            }
        }
    }

    /// Receives the next decrypted `(kind, frame_payload)` video access unit, sending
    /// `KIND_REPORT` loss feedback over datagrams and keyframe refresh requests reliably over
    /// the `OKS2` control stream (`STREAM_CMD_KEYFRAME` = `6`).
    pub async fn recv_frame_with_stream<W: AsyncWrite + Unpin>(
        &mut self,
        ctrl: &mut W,
    ) -> io::Result<(u8, Vec<u8>)> {
        loop {
            if let Some(frame) = self.reassembler.pop_frame() {
                self.flush_feedback_with_stream(Instant::now(), ctrl)
                    .await?;
                return Ok(frame);
            }
            let deadline = self.reassembler.deadline();
            tokio::select! {
                res = self.conn.read_datagram() => {
                    let dgram = res.map_err(|err| io::Error::new(io::ErrorKind::ConnectionReset, err))?;
                    let now = Instant::now();
                    self.reassembler.push_datagram(&dgram, now);
                    self.flush_feedback_with_stream(now, ctrl).await?;
                }
                () = async {
                    if let Some(at) = deadline {
                        tokio::time::sleep_until(at).await;
                    } else {
                        std::future::pending::<()>().await;
                    }
                } => {
                    let now = Instant::now();
                    self.reassembler.tick(now);
                    self.flush_feedback_with_stream(now, ctrl).await?;
                }
            }
        }
    }

    async fn flush_feedback_with_stream<W: AsyncWrite + Unpin>(
        &mut self,
        now: Instant,
        ctrl: &mut W,
    ) -> io::Result<()> {
        if let Some(report) = self.reassembler.take_report(now) {
            let _ = self.conn.send_datagram(Bytes::from(report));
        }
        if self.reassembler.take_keyframe_request(now).is_some() {
            ctrl.write_all(&[STREAM_CMD_KEYFRAME]).await?;
            ctrl.flush().await?;
        }
        Ok(())
    }

    fn flush_feedback(&mut self, now: Instant) {
        if let Some(report) = self.reassembler.take_report(now) {
            let _ = self.conn.send_datagram(Bytes::from(report));
        }
        if let Some(kf) = self.reassembler.take_keyframe_request(now) {
            let _ = self.conn.send_datagram(Bytes::from(kf));
        }
    }

    /// Returns receiver statistics (delivered, FEC recovered, given up, reports, keyframe requests).
    pub fn stats(&self) -> ReceiverStats {
        self.reassembler.stats()
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn rs_fec_recovers_missing_data_shards_from_cauchy_parity() {
        let data: Vec<Vec<u8>> = (0..12)
            .map(|i| (0..128).map(|j| ((i * 37 + j * 13) % 251) as u8).collect())
            .collect();
        let parity = rs_encode(&data, 4);
        let mut received: Vec<Option<Vec<u8>>> = data
            .iter()
            .chain(parity.iter())
            .cloned()
            .map(Some)
            .collect();
        // Drop 4 data shards (exact recovery ceiling).
        for drop_idx in [0, 3, 7, 11] {
            received[drop_idx] = None;
        }
        let recovered = rs_decode(12, &received, 128).unwrap();
        assert_eq!(recovered, data);
    }

    #[test]
    fn adaptive_parity_scales_with_loss_and_bursts() {
        assert_eq!(parity_for(20, false, 0.0), 2);
        assert_eq!(parity_for(20, true, 0.0), 3);
        assert!(parity_for(20, false, 0.03) > parity_for(20, false, 0.0));
        assert!(parity_for(20, false, 0.08) <= MAX_M);
    }

    #[test]
    fn encrypted_reassembler_recovers_loss_and_emits_report_and_keyframe() {
        let secret = [0x5Au8; 32];
        let token = 0x1122_3344;
        let keys = ScreenDgramKeys::derive(secret, token).unwrap();
        let mut rx = ScreenDgramReassembler::new(token, secret).unwrap();

        let payload: Vec<u8> = (0..24_000).map(|i| ((i * 29 + 7) % 251) as u8).collect();
        let ct = keys.encrypt_frame(1, FRAME_KEY, &payload).unwrap();
        let (dgrams, parity) = datagrams_of(token, true, 1, &ct, 1200, 0.05).unwrap();
        assert!(parity >= 4);

        let now = Instant::now();
        // Drop the first 3 shards — Cauchy RS-FEC must still recover the entire encrypted frame.
        for d in dgrams.iter().skip(3) {
            rx.push_datagram(d, now);
        }
        let (kind, decoded) = rx.pop_frame().expect("RS-FEC must recover frame");
        assert_eq!(kind, FRAME_KEY);
        assert_eq!(decoded, payload);
        assert_eq!(rx.stats().frames_delivered, 1);
        assert_eq!(rx.stats().frames_recovered_fec, 1);

        // Loss feedback report after REPORT_EVERY + enough shards.
        let report_bytes = rx
            .take_report(now + Duration::from_secs(2))
            .expect("loss report should fire");
        let (ppm, shards) = keys
            .parse_report(&report_bytes)
            .expect("HMAC-authenticated report must verify");
        assert!(ppm > 0 && shards > 0, "ppm={ppm} shards={shards}");

        // Exceed FEC capacity on frame 2 -> frame 3 arrives -> after gap_wait(), give up & request keyframe.
        let ct2 = keys.encrypt_frame(2, FRAME_DELTA, &payload).unwrap();
        let (dgrams2, _) = datagrams_of(token, false, 2, &ct2, 1200, 0.0).unwrap();
        // Deliver only 1 shard of frame 2 (unrecoverable).
        rx.push_datagram(&dgrams2[0], now + Duration::from_millis(20));

        let ct3 = keys.encrypt_frame(3, FRAME_DELTA, b"small-delta").unwrap();
        let (dgrams3, _) = datagrams_of(token, false, 3, &ct3, 1200, 0.0).unwrap();
        for d in &dgrams3 {
            rx.push_datagram(d, now + Duration::from_millis(30));
        }
        rx.tick(now + Duration::from_millis(120));
        let kf_bytes = rx
            .take_keyframe_request(now + Duration::from_millis(120))
            .expect("keyframe request must fire when frame 2 cannot be recovered");
        assert_eq!(keys.parse_keyframe_request(&kf_bytes), Some(1));
        assert_eq!(rx.stats().frames_given_up, 1);

        // Tampered ciphertext must be rejected by AES-GCM even if RS-FEC succeeds.
        let mut tampered_ct = keys.encrypt_frame(4, FRAME_KEY, b"secret-frame").unwrap();
        tampered_ct[0] ^= 0xFF;
        let (bad_dgrams, _) = datagrams_of(token, true, 4, &tampered_ct, 1200, 0.0).unwrap();
        for d in &bad_dgrams {
            rx.push_datagram(d, now + Duration::from_millis(150));
        }
        assert!(rx.pop_frame().is_none());
        assert!(rx.stats().decrypt_failures >= 1);
    }

    #[test]
    fn reassembler_drops_dependent_p_frames_and_rate_limits_and_retries_keyframes() {
        let secret = [0x6Bu8; 32];
        let token = 0x2233_4455;
        let keys = ScreenDgramKeys::derive(secret, token).unwrap();
        let mut rx = ScreenDgramReassembler::new(token, secret).unwrap();

        let now = Instant::now();
        // Frame 1: keyframe delivered cleanly.
        let ct1 = keys.encrypt_frame(1, FRAME_KEY, b"key-1").unwrap();
        let (d1, _) = datagrams_of(token, true, 1, &ct1, 1200, 0.0).unwrap();
        for d in &d1 {
            rx.push_datagram(d, now);
        }
        assert_eq!(rx.pop_frame(), Some((FRAME_KEY, b"key-1".to_vec())));

        // Frame 2: unrecoverable delta (only 1 of many shards arrives).
        let big = vec![0x42u8; 16_000];
        let ct2 = keys.encrypt_frame(2, FRAME_DELTA, &big).unwrap();
        let (d2, _) = datagrams_of(token, false, 2, &ct2, 1200, 0.0).unwrap();
        rx.push_datagram(&d2[0], now + Duration::from_millis(10));

        // Frame 3: complete delta that depends on frame 2 MUST NOT be delivered out of order.
        let ct3 = keys.encrypt_frame(3, FRAME_DELTA, b"delta-3").unwrap();
        let (d3, _) = datagrams_of(token, false, 3, &ct3, 1200, 0.0).unwrap();
        for d in &d3 {
            rx.push_datagram(d, now + Duration::from_millis(15));
        }
        assert!(rx.pop_frame().is_none(), "dependent P-frame must wait");

        // After STALE_MAX (120 ms), receiver gives up on frame 2, drops dependent frame 3,
        // and emits a keyframe request.
        let t_give_up = now + Duration::from_millis(140);
        rx.tick(t_give_up);
        assert!(
            rx.pop_frame().is_none(),
            "dependent P-frame must be dropped"
        );
        assert!(rx.take_keyframe_request(t_give_up).is_some());

        // Subsequent P-frame while broken is dropped, and keyframe requests are rate-limited
        // to at most once every KEYFRAME_EVERY (300 ms).
        let ct4 = keys.encrypt_frame(4, FRAME_DELTA, b"delta-4").unwrap();
        let (d4, _) = datagrams_of(token, false, 4, &ct4, 1200, 0.0).unwrap();
        for d in &d4 {
            rx.push_datagram(d, t_give_up + Duration::from_millis(100));
        }
        assert!(rx.pop_frame().is_none());
        assert!(
            rx.take_keyframe_request(t_give_up + Duration::from_millis(200))
                .is_none(),
            "keyframe request must be rate-limited beneath KEYFRAME_EVERY (300 ms)"
        );
        assert!(
            rx.take_keyframe_request(t_give_up + Duration::from_millis(310))
                .is_some(),
            "keyframe request must be allowed after KEYFRAME_EVERY (300 ms)"
        );

        // Static screen (no incoming frames): retry fires after KEYFRAME_RETRY (500 ms).
        let t_retry_base = t_give_up + Duration::from_millis(310);
        rx.tick(t_retry_base + Duration::from_millis(400));
        assert!(
            rx.take_keyframe_request(t_retry_base + Duration::from_millis(400))
                .is_none(),
            "retry must not fire before KEYFRAME_RETRY (500 ms)"
        );
        rx.tick(t_retry_base + Duration::from_millis(510));
        assert!(
            rx.take_keyframe_request(t_retry_base + Duration::from_millis(510))
                .is_some(),
            "static screen must retry keyframe after KEYFRAME_RETRY (500 ms)"
        );

        // Fresh keyframe recovers the stream and clears broken state.
        let ct5 = keys.encrypt_frame(5, FRAME_KEY, b"key-5").unwrap();
        let (d5, _) = datagrams_of(token, true, 5, &ct5, 1200, 0.0).unwrap();
        for d in &d5 {
            rx.push_datagram(d, t_retry_base + Duration::from_millis(550));
        }
        assert_eq!(rx.pop_frame(), Some((FRAME_KEY, b"key-5".to_vec())));
    }
}
