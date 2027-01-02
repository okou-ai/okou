//! Bounded-memory streaming rolling block matching for adaptive file reuse.
use std::{
    fs,
    io::{self, Read, Seek, SeekFrom},
};

use tokio::io::{AsyncRead, AsyncReadExt, AsyncWrite, AsyncWriteExt};
use tokio_util::sync::CancellationToken;

use super::{TransferError, block, frame, stream, stream::Receipt};
use crate::node::files::{self, Error};

/// Files smaller than 4 KiB use whole-file BLAKE3 reuse when `source_size == basis_size`;
/// files at least 4 KiB use rolling block signatures (plus whole-file BLAKE3 on same size).
pub const MIN_DELTA_BYTES: u64 = 4096;
const MIN_BLOCK_SIZE: usize = 1024;
const MAX_NORMAL_BLOCK_SIZE: usize = 128 * 1024;
const MAX_BLOCK_SIZE: usize = 4 * 1024 * 1024;
const MAX_BLOCKS: usize = 65_536;
const ENTRY_BYTES: usize = 12; // u32 weak + [u8; 8] XXH64 block digest
const SIG_TAG_BYTES: usize = 1;
const SIG_HEADER_BYTES: usize = 16; // u64 basis_size + u32 block_size + u32 block_count
/// Upper bound for a single signature frame: fits `MAX_WINDOW` (8192) `WholeHash`
/// entries (~287 KiB) plus `< 2 MiB` of `Blocks`/`BlocksWithDigest` entries for a
/// `<= 8 MiB` packed batch. `0x0028_0000` keeps the first big-endian byte `0x00`,
/// disjoint from `Receipt::Failure` (`b'{'`) and `"committed"` (`b'"'`) JSON frames.
pub(super) const MAX_SIG_FRAME: usize = 2 * 1024 * 1024 + 512 * 1024;
/// Upper bound for the uncompressed payload of a packed `<= 8 MiB` reuse batch.
pub(super) const MAX_PACKED_REUSE_RAW: usize = block::MAX_BYTES as usize + 1024 * 1024;
const TARGET_DELTA_CHUNK: usize = 1024 * 1024;
const MAX_DELTA_RAW_CHUNK: usize = TARGET_DELTA_CHUNK + 64 * 1024;
const MAX_LITERAL_OP: usize = TARGET_DELTA_CHUNK;
const COPY_BUFFER: usize = 256 * 1024;
const STRONG_LEN: usize = 8;
pub(super) const DIGEST_LEN: usize = 32;

const SIG_MISSING: u8 = 0x00;
const SIG_WHOLE_HASH: u8 = 0x01;
const SIG_BLOCKS: u8 = 0x02;
const SIG_BLOCKS_WITH_DIGEST: u8 = 0x03;

pub(super) const PACKED_UNCHANGED: u8 = 0x00;
pub(super) const PACKED_DELTA: u8 = 0x01;
pub(super) const PACKED_LITERAL: u8 = 0x02;

const EMPTY_DIGEST: [u8; DIGEST_LEN] = [
    0xaf, 0x13, 0x49, 0xb9, 0xf5, 0xf9, 0xa1, 0xa6, 0xa0, 0x40, 0x4d, 0xea, 0x36, 0xdc, 0xc9, 0x49,
    0x9b, 0xcb, 0x25, 0xc9, 0xad, 0xc1, 0x12, 0xb7, 0xcc, 0x9a, 0x93, 0xca, 0xe4, 0x1f, 0x32, 0x62,
];

const OP_COPY_BLOCKS: u8 = 0x01;
const OP_LITERAL: u8 = 0x02;

/// Deterministic power-of-two block size (~2*sqrt(basis_size)) bounded so every
/// file's signature stays within `MAX_BLOCKS` entries (`<= 768 KiB` raw).
pub(super) fn block_size(basis_size: u64) -> Option<usize> {
    if basis_size == 0 {
        return Some(0);
    }
    let root = basis_size.isqrt().saturating_mul(2);
    let mut bs = MIN_BLOCK_SIZE as u64;
    while bs < root && bs < MAX_NORMAL_BLOCK_SIZE as u64 {
        bs <<= 1;
    }
    while basis_size.div_ceil(bs) > MAX_BLOCKS as u64 {
        if bs >= MAX_BLOCK_SIZE as u64 {
            return None;
        }
        bs <<= 1;
    }
    usize::try_from(bs).ok()
}

fn blocks_sig_raw_size(basis_size: u64, with_digest: bool) -> Option<u64> {
    let bs = block_size(basis_size)? as u64;
    if bs == 0 {
        return None;
    }
    let count = basis_size.div_ceil(bs);
    let fixed = SIG_TAG_BYTES + SIG_HEADER_BYTES + if with_digest { DIGEST_LEN } else { 0 };
    fixed
        .checked_add(usize::try_from(count).ok()?.checked_mul(ENTRY_BYTES)?)
        .map(|n| n as u64)
}

/// Adaptive cost gate:
/// - `< MIN_DELTA_BYTES`: allow whole-file hash reuse when `source_size == basis_size` (including `0 B`).
/// - `>= MIN_DELTA_BYTES`: require `basis_size >= MIN_DELTA_BYTES` and signature overhead below 25% of source.
pub fn eligible(source_size: u64, basis_size: u64) -> bool {
    if source_size < MIN_DELTA_BYTES {
        return source_size == basis_size;
    }
    basis_size >= MIN_DELTA_BYTES
        && blocks_sig_raw_size(basis_size, source_size == basis_size)
            .is_some_and(|sig| sig.saturating_mul(4) < source_size)
}

#[derive(Clone, Copy)]
struct RollingHash {
    s1: u32,
    s2: u32,
    len: u32,
}

impl RollingHash {
    fn compute(block: &[u8]) -> Self {
        #[cfg(target_arch = "x86_64")]
        {
            if std::arch::is_x86_feature_detected!("avx2") {
                // SAFETY: `is_x86_feature_detected!("avx2")` guarantees AVX2 support.
                return unsafe { Self::compute_avx2(block) };
            }
            // SAFETY: SSE2 is part of the baseline x86_64 ISA.
            unsafe { Self::compute_sse2(block) }
        }
        #[cfg(all(target_arch = "aarch64", target_feature = "neon"))]
        {
            // SAFETY: this branch is compiled only for targets with NEON.
            unsafe { Self::compute_neon(block) }
        }
        #[cfg(not(any(
            target_arch = "x86_64",
            all(target_arch = "aarch64", target_feature = "neon")
        )))]
        {
            Self::compute_scalar(block)
        }
    }

    #[cfg(any(
        test,
        not(any(
            target_arch = "x86_64",
            all(target_arch = "aarch64", target_feature = "neon")
        ))
    ))]
    fn compute_scalar(block: &[u8]) -> Self {
        Self::finish(0, 0, block, block.len())
    }

    fn finish(mut s1: u32, mut s2: u32, tail: &[u8], len: usize) -> Self {
        for &b in tail {
            s1 = s1.wrapping_add(u32::from(b));
            s2 = s2.wrapping_add(s1);
        }
        Self {
            s1: s1 & 0xffff,
            s2: s2 & 0xffff,
            len: len as u32,
        }
    }

    #[cfg(all(target_arch = "aarch64", target_feature = "neon"))]
    #[target_feature(enable = "neon")]
    unsafe fn compute_neon(block: &[u8]) -> Self {
        use std::arch::aarch64::{
            vaddq_u32, vaddvq_u32, vdupq_n_u32, vget_low_u8, vld1q_u8, vmlal_high_u8, vmull_u8,
            vpadalq_u16, vpaddlq_u8, vshlq_n_u32,
        };
        // Each byte contributes to all subsequent prefix sums in its group.
        // SAFETY: the weights are exactly 16 readable bytes.
        let weights =
            unsafe { vld1q_u8([16, 15, 14, 13, 12, 11, 10, 9, 8, 7, 6, 5, 4, 3, 2, 1].as_ptr()) };
        let mut sums = vdupq_n_u32(0);
        let mut weighted = vdupq_n_u32(0);
        let (chunks, tail) = block.as_chunks::<16>();
        for chunk in chunks {
            // SAFETY: each chunk contains 16 bytes and vld1q_u8 permits unaligned loads.
            let bytes = unsafe { vld1q_u8(chunk.as_ptr()) };
            weighted = vaddq_u32(weighted, vshlq_n_u32::<4>(sums));
            let low = vmull_u8(vget_low_u8(bytes), vget_low_u8(weights));
            weighted = vpadalq_u16(weighted, vmlal_high_u8(low, bytes, weights));
            sums = vpadalq_u16(sums, vpaddlq_u8(bytes));
        }
        Self::finish(vaddvq_u32(sums), vaddvq_u32(weighted), tail, block.len())
    }

    #[cfg(target_arch = "x86_64")]
    #[target_feature(enable = "avx2")]
    unsafe fn compute_avx2(block: &[u8]) -> Self {
        use std::arch::x86_64::{
            __m256i, _mm256_add_epi32, _mm256_loadu_si256, _mm256_madd_epi16, _mm256_maddubs_epi16,
            _mm256_sad_epu8, _mm256_set1_epi16, _mm256_setr_epi8, _mm256_setzero_si256,
            _mm256_slli_epi32, _mm256_storeu_si256,
        };
        let zero = _mm256_setzero_si256();
        let weights = _mm256_setr_epi8(
            32, 31, 30, 29, 28, 27, 26, 25, 24, 23, 22, 21, 20, 19, 18, 17, 16, 15, 14, 13, 12, 11,
            10, 9, 8, 7, 6, 5, 4, 3, 2, 1,
        );
        let ones = _mm256_set1_epi16(1);
        let mut vs1 = zero;
        let mut vs2 = zero;
        let (chunks, tail) = block.as_chunks::<32>();
        for chunk in chunks {
            // SAFETY: `chunk` is 32 readable bytes and `_mm256_loadu_si256` permits unaligned loads.
            let v = unsafe { _mm256_loadu_si256(chunk.as_ptr().cast::<__m256i>()) };
            vs2 = _mm256_add_epi32(vs2, _mm256_slli_epi32(vs1, 5));
            let pairs = _mm256_maddubs_epi16(v, weights);
            let prod = _mm256_madd_epi16(pairs, ones);
            vs2 = _mm256_add_epi32(vs2, prod);
            vs1 = _mm256_add_epi32(vs1, _mm256_sad_epu8(v, zero));
        }
        let mut a1 = [0u32; 8];
        let mut a2 = [0u32; 8];
        // SAFETY: `a1` and `a2` are 32 writable bytes and `_mm256_storeu_si256` permits unaligned stores.
        unsafe {
            _mm256_storeu_si256(a1.as_mut_ptr().cast::<__m256i>(), vs1);
            _mm256_storeu_si256(a2.as_mut_ptr().cast::<__m256i>(), vs2);
        }
        let [s1_0, _, s1_2, _, s1_4, _, s1_6, _] = a1;
        let [s2_0, s2_1, s2_2, s2_3, s2_4, s2_5, s2_6, s2_7] = a2;
        let s1 = s1_0
            .wrapping_add(s1_2)
            .wrapping_add(s1_4)
            .wrapping_add(s1_6);
        let s2 = s2_0
            .wrapping_add(s2_1)
            .wrapping_add(s2_2)
            .wrapping_add(s2_3)
            .wrapping_add(s2_4)
            .wrapping_add(s2_5)
            .wrapping_add(s2_6)
            .wrapping_add(s2_7);
        Self::finish(s1, s2, tail, block.len())
    }

    #[cfg(target_arch = "x86_64")]
    #[target_feature(enable = "sse2")]
    unsafe fn compute_sse2(block: &[u8]) -> Self {
        use std::arch::x86_64::{
            __m128i, _mm_add_epi32, _mm_loadu_si128, _mm_madd_epi16, _mm_sad_epu8, _mm_setr_epi16,
            _mm_setzero_si128, _mm_slli_epi32, _mm_storeu_si128, _mm_unpackhi_epi8,
            _mm_unpacklo_epi8,
        };
        let zero = _mm_setzero_si128();
        let w_lo = _mm_setr_epi16(16, 15, 14, 13, 12, 11, 10, 9);
        let w_hi = _mm_setr_epi16(8, 7, 6, 5, 4, 3, 2, 1);
        let mut vs1 = zero;
        let mut vs2 = zero;
        let (chunks, tail) = block.as_chunks::<16>();
        for chunk in chunks {
            // SAFETY: `chunk` is 16 readable bytes and `_mm_loadu_si128` permits unaligned loads.
            let v = unsafe { _mm_loadu_si128(chunk.as_ptr().cast::<__m128i>()) };
            vs2 = _mm_add_epi32(vs2, _mm_slli_epi32(vs1, 4));
            let lo = _mm_unpacklo_epi8(v, zero);
            let hi = _mm_unpackhi_epi8(v, zero);
            let prod = _mm_add_epi32(_mm_madd_epi16(lo, w_lo), _mm_madd_epi16(hi, w_hi));
            vs2 = _mm_add_epi32(vs2, prod);
            vs1 = _mm_add_epi32(vs1, _mm_sad_epu8(v, zero));
        }
        let mut a1 = [0u32; 4];
        let mut a2 = [0u32; 4];
        // SAFETY: `a1` and `a2` are 16 writable bytes and `_mm_storeu_si128` permits unaligned stores.
        unsafe {
            _mm_storeu_si128(a1.as_mut_ptr().cast::<__m128i>(), vs1);
            _mm_storeu_si128(a2.as_mut_ptr().cast::<__m128i>(), vs2);
        }
        let [s1_0, _, s1_2, _] = a1;
        let [s2_0, s2_1, s2_2, s2_3] = a2;
        let s1 = s1_0.wrapping_add(s1_2);
        let s2 = s2_0
            .wrapping_add(s2_1)
            .wrapping_add(s2_2)
            .wrapping_add(s2_3);
        Self::finish(s1, s2, tail, block.len())
    }

    #[inline(always)]
    fn roll(&mut self, out_byte: u8, in_byte: u8) {
        let out_b = u32::from(out_byte);
        let in_b = u32::from(in_byte);
        self.s1 = self.s1.wrapping_sub(out_b).wrapping_add(in_b) & 0xffff;
        self.s2 = self
            .s2
            .wrapping_sub(self.len.wrapping_mul(out_b))
            .wrapping_add(self.s1)
            & 0xffff;
    }

    #[inline(always)]
    fn value(self) -> u32 {
        (self.s2 << 16) | self.s1
    }
}

#[inline(always)]
fn mix_weak(weak: u32) -> usize {
    (weak.wrapping_mul(0x9E37_79B1) >> 12) as usize
}

fn xxh64_round(acc: u64, input: u64) -> u64 {
    const P1: u64 = 11_400_714_785_074_694_791;
    const P2: u64 = 14_029_467_366_897_019_727;
    acc.wrapping_add(input.wrapping_mul(P2))
        .rotate_left(31)
        .wrapping_mul(P1)
}

fn xxh64_merge_round(acc: u64, val: u64) -> u64 {
    const P1: u64 = 11_400_714_785_074_694_791;
    const P4: u64 = 9_650_029_242_287_828_579;
    (acc ^ xxh64_round(0, val))
        .wrapping_mul(P1)
        .wrapping_add(P4)
}

/// 64-bit XXH64 (seed 0, big-endian) block matching digest. End-to-end file
/// integrity is always verified with a full 32-byte BLAKE3 digest over reconstructed bytes.
fn strong_hash(block: &[u8]) -> [u8; STRONG_LEN] {
    const P1: u64 = 11_400_714_785_074_694_791;
    const P2: u64 = 14_029_467_366_897_019_727;
    const P3: u64 = 1_609_587_929_392_839_161;
    const P4: u64 = 9_650_029_242_287_828_579;
    const P5: u64 = 2_870_177_450_012_600_261;

    let (stripes, rest) = block.as_chunks::<32>();
    let mut h = if !stripes.is_empty() {
        let mut v1 = P1.wrapping_add(P2);
        let mut v2 = P2;
        let mut v3 = 0u64;
        let mut v4 = 0u64.wrapping_sub(P1);
        for stripe in stripes {
            let (lanes, _) = stripe.as_chunks::<8>();
            let [l0, l1, l2, l3] = lanes else {
                continue;
            };
            v1 = xxh64_round(v1, u64::from_le_bytes(*l0));
            v2 = xxh64_round(v2, u64::from_le_bytes(*l1));
            v3 = xxh64_round(v3, u64::from_le_bytes(*l2));
            v4 = xxh64_round(v4, u64::from_le_bytes(*l3));
        }
        let h = v1
            .rotate_left(1)
            .wrapping_add(v2.rotate_left(7))
            .wrapping_add(v3.rotate_left(12))
            .wrapping_add(v4.rotate_left(18));
        let h = xxh64_merge_round(h, v1);
        let h = xxh64_merge_round(h, v2);
        let h = xxh64_merge_round(h, v3);
        xxh64_merge_round(h, v4)
    } else {
        P5
    };
    h = h.wrapping_add(block.len() as u64);

    let (words, tail) = rest.as_chunks::<8>();
    for word in words {
        h ^= xxh64_round(0, u64::from_le_bytes(*word));
        h = h.rotate_left(27).wrapping_mul(P1).wrapping_add(P4);
    }
    let (dwords, tail) = tail.as_chunks::<4>();
    for dword in dwords {
        h ^= u64::from(u32::from_le_bytes(*dword)).wrapping_mul(P1);
        h = h.rotate_left(23).wrapping_mul(P2).wrapping_add(P3);
    }
    for &b in tail {
        h ^= u64::from(b).wrapping_mul(P5);
        h = h.rotate_left(11).wrapping_mul(P1);
    }

    h ^= h >> 33;
    h = h.wrapping_mul(P2);
    h ^= h >> 29;
    h = h.wrapping_mul(P3);
    h ^= h >> 32;
    h.to_be_bytes()
}

pub(super) fn digest_bytes(data: &[u8]) -> [u8; DIGEST_LEN] {
    if data.is_empty() {
        return EMPTY_DIGEST;
    }
    *blake3::hash(data).as_bytes()
}

fn finish_digest(hasher: blake3::Hasher) -> [u8; DIGEST_LEN] {
    *hasher.finalize().as_bytes()
}

#[derive(Clone, Copy)]
struct BlockSig {
    weak: u32,
    strong: [u8; STRONG_LEN],
}

#[derive(Clone)]
pub struct BlockTable {
    basis_size: u64,
    block_size: usize,
    full_blocks: usize,
    tail_len: usize,
    blocks: Vec<BlockSig>,
    whole_digest: Option<[u8; DIGEST_LEN]>,
}

impl BlockTable {
    fn block_range(&self, start: u32, count: u32) -> files::Result<(u64, u64)> {
        if count == 0 || self.block_size == 0 {
            return Err(Error::BadRequest("Invalid delta block reference"));
        }
        let end = start
            .checked_add(count)
            .ok_or(Error::BadRequest("Delta block reference overflow"))?;
        if (end as usize) > self.blocks.len() {
            return Err(Error::BadRequest("Delta block reference out of bounds"));
        }
        let bs = self.block_size as u64;
        let offset = u64::from(start)
            .checked_mul(bs)
            .ok_or(Error::BadRequest("Delta block offset overflow"))?;
        let len = if (end as usize) == self.blocks.len() && self.tail_len > 0 {
            u64::from(count - 1)
                .checked_mul(bs)
                .and_then(|n| n.checked_add(self.tail_len as u64))
                .ok_or(Error::BadRequest("Delta block length overflow"))?
        } else {
            u64::from(count)
                .checked_mul(bs)
                .ok_or(Error::BadRequest("Delta block length overflow"))?
        };
        Ok((offset, len))
    }
}

#[derive(Clone)]
pub enum Signature {
    Missing,
    WholeHash {
        basis_size: u16,
        whole_digest: [u8; DIGEST_LEN],
    },
    Blocks(BlockTable),
}

impl Signature {
    pub fn missing() -> Self {
        Self::Missing
    }

    pub(super) fn is_blocks(&self) -> bool {
        matches!(self, Self::Blocks(_))
    }

    pub(super) fn basis_size(&self) -> u64 {
        match self {
            Self::Missing => 0,
            Self::WholeHash { basis_size, .. } => u64::from(*basis_size),
            Self::Blocks(table) => table.basis_size,
        }
    }

    pub(super) fn whole_digest(&self) -> Option<&[u8; DIGEST_LEN]> {
        match self {
            Self::Missing => None,
            Self::WholeHash { whole_digest, .. } => Some(whole_digest),
            Self::Blocks(table) => table.whole_digest.as_ref(),
        }
    }

    pub(super) fn matches_whole(&self, source_size: u64, source_digest: &[u8; DIGEST_LEN]) -> bool {
        match self {
            Self::Missing => false,
            Self::WholeHash {
                basis_size,
                whole_digest,
            } => u64::from(*basis_size) == source_size && whole_digest == source_digest,
            Self::Blocks(table) => {
                table.basis_size == source_size
                    && table.whole_digest.as_ref() == Some(source_digest)
            }
        }
    }

    pub fn is_eligible_for(&self, source_size: u64) -> bool {
        match self {
            Self::Missing => true,
            Self::WholeHash { basis_size, .. } => {
                source_size < MIN_DELTA_BYTES && u64::from(*basis_size) == source_size
            }
            Self::Blocks(table) => {
                (table.whole_digest.is_none() || source_size == table.basis_size)
                    && eligible(source_size, table.basis_size)
            }
        }
    }

    pub fn from_slice(
        data: &[u8],
        include_whole_digest: bool,
        cancelled: &CancellationToken,
    ) -> files::Result<Self> {
        let basis_size = data.len() as u64;
        if basis_size == 0 {
            return Ok(Self::WholeHash {
                basis_size: 0,
                whole_digest: EMPTY_DIGEST,
            });
        }
        if basis_size < MIN_DELTA_BYTES {
            files::check_active(cancelled)?;
            let size = u16::try_from(basis_size)
                .map_err(|_| Error::Internal("Whole-hash signature size overflow".into()))?;
            return Ok(Self::WholeHash {
                basis_size: size,
                whole_digest: digest_bytes(data),
            });
        }
        let bs = block_size(basis_size)
            .ok_or(Error::BadRequest("Basis file too large for block reuse"))?;
        let full_blocks = data.len() / bs;
        let tail_len = data.len() % bs;
        let total = full_blocks + usize::from(tail_len > 0);
        let mut blocks = Vec::with_capacity(total);
        // `bs` is a power of two >= 1 KiB, so `bs.max(64 KiB)` is an exact multiple
        // of `bs` that keeps each region hot in L2 across BLAKE3 and block hashing
        // while preserving wide BLAKE3 SIMD lanes.
        let region_len = bs.max(64 * 1024);
        let mut whole_hasher = include_whole_digest.then(blake3::Hasher::new);
        for region in data.chunks(region_len) {
            files::check_active(cancelled)?;
            if let Some(hasher) = &mut whole_hasher {
                hasher.update(region);
            }
            for chunk in region.chunks(bs) {
                blocks.push(BlockSig {
                    weak: RollingHash::compute(chunk).value(),
                    strong: strong_hash(chunk),
                });
            }
        }
        Ok(Self::Blocks(BlockTable {
            basis_size,
            block_size: bs,
            full_blocks,
            tail_len,
            blocks,
            whole_digest: whole_hasher.map(finish_digest),
        }))
    }

    pub fn from_reader(
        reader: &mut impl Read,
        basis_size: u64,
        include_whole_digest: bool,
        cancelled: &CancellationToken,
    ) -> files::Result<Self> {
        if basis_size == 0 {
            return Ok(Self::WholeHash {
                basis_size: 0,
                whole_digest: EMPTY_DIGEST,
            });
        }
        if basis_size < MIN_DELTA_BYTES {
            files::check_active(cancelled)?;
            let size = u16::try_from(basis_size)
                .map_err(|_| Error::Internal("Whole-hash signature size overflow".into()))?;
            let mut buf = [0u8; MIN_DELTA_BYTES as usize];
            let slice = buf
                .get_mut(..usize::from(size))
                .ok_or_else(|| Error::Internal("Whole-hash signature buffer unavailable".into()))?;
            reader.read_exact(slice)?;
            return Ok(Self::WholeHash {
                basis_size: size,
                whole_digest: digest_bytes(slice),
            });
        }
        let bs = block_size(basis_size)
            .ok_or(Error::BadRequest("Basis file too large for block reuse"))?;
        let full_blocks = usize::try_from(basis_size / bs as u64)
            .map_err(|_| Error::BadRequest("Basis block count overflow"))?;
        let tail_len = (basis_size % bs as u64) as usize;
        let total = full_blocks + usize::from(tail_len > 0);
        let mut blocks = Vec::with_capacity(total);
        // `bs` is a power of two >= 1 KiB, so `bs.max(64 KiB)` is an exact multiple of `bs`
        // that cuts read syscalls and keeps BLAKE3 updates wide enough for SIMD.
        let read_chunk = bs.max(64 * 1024);
        let mut buf = vec![0u8; read_chunk];
        let mut whole_hasher = include_whole_digest.then(blake3::Hasher::new);
        let mut remaining = basis_size;
        while remaining > 0 {
            files::check_active(cancelled)?;
            let step = remaining.min(read_chunk as u64) as usize;
            let chunk = buf
                .get_mut(..step)
                .ok_or_else(|| Error::Internal("Signature read buffer unavailable".into()))?;
            reader.read_exact(chunk)?;
            if let Some(hasher) = &mut whole_hasher {
                hasher.update(chunk);
            }
            for block in chunk.chunks(bs) {
                blocks.push(BlockSig {
                    weak: RollingHash::compute(block).value(),
                    strong: strong_hash(block),
                });
            }
            remaining -= step as u64;
        }
        Ok(Self::Blocks(BlockTable {
            basis_size,
            block_size: bs,
            full_blocks,
            tail_len,
            blocks,
            whole_digest: whole_hasher.map(finish_digest),
        }))
    }

    pub fn encode_into(&self, out: &mut Vec<u8>) {
        match self {
            Self::Missing => {
                out.push(SIG_MISSING);
            }
            Self::WholeHash {
                basis_size,
                whole_digest,
            } => {
                out.push(SIG_WHOLE_HASH);
                out.extend_from_slice(&basis_size.to_be_bytes());
                out.extend_from_slice(whole_digest);
            }
            Self::Blocks(table) => {
                let tag = if table.whole_digest.is_some() {
                    SIG_BLOCKS_WITH_DIGEST
                } else {
                    SIG_BLOCKS
                };
                out.push(tag);
                out.extend_from_slice(&table.basis_size.to_be_bytes());
                out.extend_from_slice(&(table.block_size as u32).to_be_bytes());
                out.extend_from_slice(&(table.blocks.len() as u32).to_be_bytes());
                if let Some(digest) = &table.whole_digest {
                    out.extend_from_slice(digest);
                }
                for sig in &table.blocks {
                    out.extend_from_slice(&sig.weak.to_be_bytes());
                    out.extend_from_slice(&sig.strong);
                }
            }
        }
    }

    pub fn decode_from(input: &mut &[u8]) -> files::Result<Self> {
        let tag = take_bytes(input, SIG_TAG_BYTES)?
            .first()
            .copied()
            .ok_or(Error::BadRequest("Truncated signature tag"))?;
        match tag {
            SIG_MISSING => Ok(Self::Missing),
            SIG_WHOLE_HASH => {
                let size_bytes = take_bytes(input, 2)?;
                let basis_size = u16::from_be_bytes([
                    *size_bytes
                        .first()
                        .ok_or(Error::BadRequest("Truncated whole-hash size"))?,
                    *size_bytes
                        .get(1)
                        .ok_or(Error::BadRequest("Truncated whole-hash size"))?,
                ]);
                if u64::from(basis_size) >= MIN_DELTA_BYTES {
                    return Err(Error::BadRequest("Invalid whole-hash signature size"));
                }
                let digest_slice = take_bytes(input, DIGEST_LEN)?;
                let whole_digest: [u8; DIGEST_LEN] = digest_slice
                    .try_into()
                    .map_err(|_| Error::BadRequest("Truncated whole-hash digest"))?;
                if basis_size == 0 && whole_digest != EMPTY_DIGEST {
                    return Err(Error::BadRequest("Invalid empty whole-hash digest"));
                }
                Ok(Self::WholeHash {
                    basis_size,
                    whole_digest,
                })
            }
            SIG_BLOCKS | SIG_BLOCKS_WITH_DIGEST => {
                let header = take_bytes(input, SIG_HEADER_BYTES)?;
                let basis_size = read_u64_be(header, 0)?;
                let bs = read_u32_be(header, 8)? as usize;
                let count = read_u32_be(header, 12)? as usize;
                if basis_size < MIN_DELTA_BYTES {
                    return Err(Error::BadRequest("Invalid block signature basis size"));
                }
                let expected_bs =
                    block_size(basis_size).ok_or(Error::BadRequest("Unsupported basis size"))?;
                let expected_count = basis_size.div_ceil(expected_bs as u64);
                if bs != expected_bs || count > MAX_BLOCKS || count as u64 != expected_count {
                    return Err(Error::BadRequest("Invalid block signature geometry"));
                }
                let whole_digest = if tag == SIG_BLOCKS_WITH_DIGEST {
                    let digest_slice = take_bytes(input, DIGEST_LEN)?;
                    let arr: [u8; DIGEST_LEN] = digest_slice
                        .try_into()
                        .map_err(|_| Error::BadRequest("Truncated block signature digest"))?;
                    Some(arr)
                } else {
                    None
                };
                let full_blocks = usize::try_from(basis_size / bs as u64)
                    .map_err(|_| Error::BadRequest("Invalid block signature geometry"))?;
                let tail_len = (basis_size % bs as u64) as usize;
                let body = take_bytes(input, count * ENTRY_BYTES)?;
                let mut blocks = Vec::with_capacity(count);
                for chunk in body.as_chunks::<ENTRY_BYTES>().0 {
                    let weak = read_u32_be(chunk, 0)?;
                    let mut strong = [0u8; STRONG_LEN];
                    let strong_slice = chunk
                        .get(4..ENTRY_BYTES)
                        .ok_or(Error::BadRequest("Truncated block signature"))?;
                    strong.copy_from_slice(strong_slice);
                    blocks.push(BlockSig { weak, strong });
                }
                Ok(Self::Blocks(BlockTable {
                    basis_size,
                    block_size: bs,
                    full_blocks,
                    tail_len,
                    blocks,
                    whole_digest,
                }))
            }
            _ => Err(Error::BadRequest("Unknown delta signature tag")),
        }
    }

    fn block_range(&self, start: u32, count: u32) -> files::Result<(u64, u64)> {
        match self {
            Self::Blocks(table) => table.block_range(start, count),
            Self::Missing | Self::WholeHash { .. } => {
                Err(Error::BadRequest("Invalid delta block reference"))
            }
        }
    }
}

pub fn take_bytes<'a>(input: &mut &'a [u8], len: usize) -> files::Result<&'a [u8]> {
    let (head, rest) = input
        .split_at_checked(len)
        .ok_or(Error::BadRequest("Truncated delta frame"))?;
    *input = rest;
    Ok(head)
}

pub(super) fn read_u32_be(slice: &[u8], offset: usize) -> files::Result<u32> {
    let bytes = slice
        .get(offset..offset + 4)
        .ok_or(Error::BadRequest("Truncated u32 in delta frame"))?;
    let arr: [u8; 4] = bytes
        .try_into()
        .map_err(|_| Error::BadRequest("Truncated u32 in delta frame"))?;
    Ok(u32::from_be_bytes(arr))
}

fn read_u64_be(slice: &[u8], offset: usize) -> files::Result<u64> {
    let bytes = slice
        .get(offset..offset + 8)
        .ok_or(Error::BadRequest("Truncated u64 in delta frame"))?;
    let arr: [u8; 8] = bytes
        .try_into()
        .map_err(|_| Error::BadRequest("Truncated u64 in delta frame"))?;
    Ok(u64::from_be_bytes(arr))
}

const SIG_PROBE_BYTES: usize = 4 * 1024;

#[derive(Default)]
pub struct SignatureEncoder {
    compressor: Option<zstd::bulk::Compressor<'static>>,
    scratch: Vec<u8>,
    probe: Vec<u8>,
    first_buf: Vec<u8>,
    backoff: block::ProbeBackoff,
}

/// Write one length-prefixed signature frame (`[frame_len: u32][raw_len: u32][wire]`).
/// Because `raw_len <= MAX_SIG_FRAME (0x0028_0000)`, the body's first byte is
/// always `0x00`, keeping it disjoint from JSON frames (`b'{'` and `b'"'`).
pub async fn write_signature_frame(
    writer: &mut (impl AsyncWrite + Unpin),
    raw: Vec<u8>,
    encoder: &mut SignatureEncoder,
) -> files::Result<()> {
    let raw_len = raw.len();
    if raw_len == 0 || raw_len > MAX_SIG_FRAME {
        return Err(Error::BadRequest("Invalid delta signature frame length"));
    }
    let (raw, compressed_len) = if raw_len >= 1024 && encoder.backoff.should_probe() {
        let mut compressor = match encoder.compressor.take() {
            Some(enc) => enc,
            None => zstd::bulk::Compressor::new(-1)?,
        };
        let (raw, written) = if raw_len <= SIG_PROBE_BYTES {
            let written = block::compress_to_scratch(&mut compressor, &raw, &mut encoder.scratch)?;
            encoder.compressor = Some(compressor);
            (raw, written)
        } else if let Some(sample) = raw.get(..SIG_PROBE_BYTES)
            && block::compress_to_scratch(&mut compressor, sample, &mut encoder.probe)?.is_none()
        {
            encoder.compressor = Some(compressor);
            (raw, None)
        } else {
            let mut scratch = std::mem::take(&mut encoder.scratch);
            let (raw, written, compressor, scratch) = tokio::task::spawn_blocking(move || {
                let written = block::compress_to_scratch(&mut compressor, &raw, &mut scratch)?;
                Ok::<_, io::Error>((raw, written, compressor, scratch))
            })
            .await
            .map_err(io::Error::other)??;
            encoder.compressor = Some(compressor);
            encoder.scratch = scratch;
            (raw, written)
        };
        encoder.backoff.record(written.is_some());
        (raw, written)
    } else {
        (raw, None)
    };
    let wire = match compressed_len {
        Some(len) => encoder
            .scratch
            .get(..len)
            .ok_or_else(|| io::Error::other("Compressed signature buffer unavailable"))?,
        None => raw.as_slice(),
    };
    let mut prefix = [0u8; 8];
    if let Some(slot) = prefix.get_mut(0..4) {
        slot.copy_from_slice(&((4 + wire.len()) as u32).to_be_bytes());
    }
    if let Some(slot) = prefix.get_mut(4..8) {
        slot.copy_from_slice(&(raw_len as u32).to_be_bytes());
    }
    stream::write_prefixed_chunked(writer, &prefix, wire, &mut encoder.first_buf).await?;
    writer.flush().await?;
    Ok(())
}

pub(super) enum SignatureOrReceipt {
    Signature(Vec<u8>),
    Committed,
    Failure(String),
}

/// Read a packed signature, the previous batch's receipt if it finished
/// first, or a failure from the receiver.
pub(super) async fn read_signature_frame_or_receipt(
    reader: &mut (impl AsyncRead + Unpin),
    decompressor: &mut Option<zstd::bulk::Decompressor<'static>>,
) -> Result<SignatureOrReceipt, TransferError> {
    let body = frame::read_bytes(reader, 4 + MAX_SIG_FRAME).await?;
    if body.first() == Some(&b'{') {
        if body.len() > frame::MAX_HEADER_BYTES {
            return Err(Error::BadRequest("Invalid delta failure frame").into());
        }
        return match serde_json::from_slice::<Receipt>(&body) {
            Ok(Receipt::Failure { failed })
                if failed.get("code").is_some_and(serde_json::Value::is_string)
                    && failed
                        .get("message")
                        .is_some_and(serde_json::Value::is_string) =>
            {
                Ok(SignatureOrReceipt::Failure(failed.to_string()))
            }
            _ => Err(Error::BadRequest("Invalid delta failure frame").into()),
        };
    }
    if body.first() == Some(&b'"') {
        if body.len() > frame::MAX_HEADER_BYTES {
            return Err(Error::BadRequest("Invalid delta receipt frame").into());
        }
        return match serde_json::from_slice::<Receipt>(&body) {
            Ok(Receipt::Status(status)) if status == super::stream::COMMITTED => {
                Ok(SignatureOrReceipt::Committed)
            }
            _ => Err(Error::BadRequest("Invalid delta receipt frame").into()),
        };
    }
    if body.len() < 4 {
        return Err(Error::BadRequest("Invalid delta signature frame length").into());
    }
    let raw_len = read_u32_be(&body, 0)? as usize;
    let wire = body
        .get(4..)
        .ok_or(Error::BadRequest("Invalid delta signature frame length"))?;
    let wire_len = wire.len();
    if raw_len == 0 || raw_len > MAX_SIG_FRAME || wire_len == 0 || wire_len > raw_len {
        return Err(Error::BadRequest("Invalid delta signature frame length").into());
    }
    if wire_len == raw_len {
        return Ok(SignatureOrReceipt::Signature(wire.to_vec()));
    }
    let wire = wire.to_vec();
    let mut dec = decompressor.take();
    let (decoded, returned) = tokio::task::spawn_blocking(move || {
        let d = match &mut dec {
            Some(d) => d,
            None => dec.insert(zstd::bulk::Decompressor::new()?),
        };
        let decoded = d.decompress(&wire, raw_len)?;
        Ok::<_, io::Error>((decoded, dec))
    })
    .await
    .map_err(io::Error::other)??;
    *decompressor = returned;
    if decoded.len() != raw_len {
        return Err(Error::BadRequest("Incorrect delta signature length").into());
    }
    Ok(SignatureOrReceipt::Signature(decoded))
}

/// Read one signature frame or a `Receipt::Failure` JSON frame sent by the receiver.
pub async fn read_signature_frame(
    reader: &mut (impl AsyncRead + Unpin),
    decompressor: &mut Option<zstd::bulk::Decompressor<'static>>,
) -> Result<Vec<u8>, TransferError> {
    match read_signature_frame_or_receipt(reader, decompressor).await? {
        SignatureOrReceipt::Signature(decoded) => Ok(decoded),
        SignatureOrReceipt::Failure(msg) => Err(TransferError::Rejected(msg)),
        SignatureOrReceipt::Committed => {
            Err(Error::BadRequest("Unexpected commit receipt before signature").into())
        }
    }
}

pub async fn read_packed_reuse_wire(
    reader: &mut (impl AsyncRead + Unpin),
    decoder: &mut block::Decoder,
) -> Result<(usize, usize), TransferError> {
    let raw_len = reader.read_u32().await? as usize;
    let wire_len = reader.read_u32().await? as usize;
    if raw_len == 0 || raw_len > MAX_PACKED_REUSE_RAW || wire_len == 0 || wire_len > raw_len {
        return Err(Error::BadRequest("Invalid packed reuse batch length").into());
    }
    decoder
        .read_wire(reader, wire_len, MAX_PACKED_REUSE_RAW)
        .await?;
    Ok((raw_len, wire_len))
}

pub enum Packed<'a> {
    Unchanged,
    Delta {
        ops: &'a [u8],
        digest: [u8; DIGEST_LEN],
    },
    Literal(&'a [u8]),
}

pub fn parse_packed<'a>(
    cursor: &mut &'a [u8],
    sig: &Signature,
    size: u64,
) -> files::Result<Packed<'a>> {
    let len = usize::try_from(size).map_err(|_| Error::BadRequest("Invalid target file size"))?;
    let tag = take_bytes(cursor, 1)?
        .first()
        .copied()
        .ok_or(Error::BadRequest("Truncated packed reuse tag"))?;
    match tag {
        PACKED_UNCHANGED if sig.whole_digest().is_some() && sig.basis_size() == size => {
            Ok(Packed::Unchanged)
        }
        PACKED_UNCHANGED => Err(Error::BadRequest(
            "Unexpected unchanged tag without matching basis digest",
        )),
        PACKED_DELTA if sig.is_blocks() => {
            let op_len = read_u32_be(take_bytes(cursor, 4)?, 0)? as usize;
            let ops = take_bytes(cursor, op_len)?;
            let digest = take_bytes(cursor, DIGEST_LEN)?
                .try_into()
                .map_err(|_| Error::BadRequest("Truncated delta digest"))?;
            Ok(Packed::Delta { ops, digest })
        }
        PACKED_DELTA => Err(Error::BadRequest(
            "Unexpected packed delta for non-block signature",
        )),
        PACKED_LITERAL if !sig.is_blocks() => Ok(Packed::Literal(take_bytes(cursor, len)?)),
        PACKED_LITERAL => Err(Error::BadRequest(
            "Unexpected packed literal for block signature",
        )),
        _ => Err(Error::BadRequest("Unknown packed reuse entry tag")),
    }
}

/// The packed format allows 1 MiB of overhead for up to 8,192 entries.
pub(super) const PACKED_ENTRY_OVERHEAD: usize = 128;

/// A reuse result can be classified before assigning work to a native encoder.
pub(super) enum PackedReuse<'a> {
    Unchanged,
    Literal(&'a [u8]),
    Delta(&'a [u8], Signature, [u8; DIGEST_LEN]),
}

impl<'a> PackedReuse<'a> {
    /// Native senders already hashed the source. Sequential providers only
    /// need to hash it if the receiver has a signature.
    pub(super) fn new(
        src: &'a [u8],
        sig: Signature,
        source_digest: Option<[u8; DIGEST_LEN]>,
    ) -> Self {
        if matches!(sig, Signature::Missing) {
            return Self::Literal(src);
        }
        let digest = source_digest.unwrap_or_else(|| digest_bytes(src));
        if sig.matches_whole(src.len() as u64, &digest) {
            Self::Unchanged
        } else if sig.is_blocks() {
            Self::Delta(src, sig, digest)
        } else {
            Self::Literal(src)
        }
    }

    pub(super) fn encode_into(
        self,
        delta_scratch: &mut DeltaScratch,
        out: &mut Vec<u8>,
        out_limit: usize,
    ) -> Result<(), TransferError> {
        match self {
            Self::Unchanged => {
                block::reserve_bounded(out, 1, out_limit);
                out.push(PACKED_UNCHANGED);
            }
            Self::Literal(src) => {
                block::reserve_bounded(out, 1 + src.len(), out_limit);
                out.push(PACKED_LITERAL);
                out.extend_from_slice(src);
            }
            Self::Delta(src, sig, digest) => {
                // Worst-case literal framing for `len <= 8 MiB` adds at most
                // 1 (tag) + 4 (op_len) + 5 * ceil(len / 1 MiB) + 32 (digest) <= 77 bytes.
                block::reserve_bounded(out, src.len() + PACKED_ENTRY_OVERHEAD, out_limit);
                out.push(PACKED_DELTA);
                let len_offset = out.len();
                out.extend_from_slice(&0u32.to_be_bytes());
                let ops_start = out.len();
                encode_slice_ops_into(src, sig, delta_scratch, out);
                let ops_len = (out.len() - ops_start) as u32;
                let len_slot = out.get_mut(len_offset..ops_start).ok_or_else(|| {
                    TransferError::Io(io::Error::other("Packed reuse batch header unavailable"))
                })?;
                len_slot.copy_from_slice(&ops_len.to_be_bytes());
                out.extend_from_slice(&digest);
            }
        }
        Ok(())
    }
}

pub fn encode_packed(
    src: &[u8],
    sig: Signature,
    source_digest: Option<[u8; DIGEST_LEN]>,
    delta_scratch: &mut DeltaScratch,
    out: &mut Vec<u8>,
) -> Result<(), TransferError> {
    PackedReuse::new(src, sig, source_digest).encode_into(delta_scratch, out, MAX_PACKED_REUSE_RAW)
}

#[derive(Default)]
pub struct DeltaScratch {
    bitset: Vec<u64>,
    buckets: Vec<u32>,
    next: Vec<u32>,
}

struct DeltaIndex {
    sig: BlockTable,
    bitset: Vec<u64>,
    bit_mask: usize,
    buckets: Vec<u32>,
    bucket_mask: usize,
    next: Vec<u32>,
}

impl DeltaIndex {
    fn new(sig: BlockTable) -> Self {
        let mut scratch = DeltaScratch::default();
        let (bit_mask, bucket_mask) = Self::populate(&sig, &mut scratch);
        Self {
            sig,
            bitset: scratch.bitset,
            bit_mask,
            buckets: scratch.buckets,
            bucket_mask,
            next: scratch.next,
        }
    }

    fn populate(sig: &BlockTable, scratch: &mut DeltaScratch) -> (usize, usize) {
        let full = sig.full_blocks;
        if full == 0 {
            scratch.bitset.clear();
            scratch.buckets.clear();
            scratch.next.clear();
            return (0, 0);
        }
        let bits = (full.next_power_of_two().saturating_mul(32)).clamp(2048, 1 << 20);
        let bit_mask = bits - 1;
        scratch.bitset.clear();
        scratch.bitset.resize(bits / 64, 0u64);
        let bucket_count = (full.saturating_mul(2)).next_power_of_two().max(16);
        let bucket_mask = bucket_count - 1;
        scratch.buckets.clear();
        scratch.buckets.resize(bucket_count, u32::MAX);
        scratch.next.clear();
        scratch.next.resize(full, u32::MAX);

        for i in 0..full {
            let Some(&entry) = sig.blocks.get(i) else {
                break;
            };
            let h = mix_weak(entry.weak);
            let b_idx = h & bucket_mask;
            // Deduplicate identical (weak, strong) blocks so repeated zero or
            // patterned blocks never cause quadratic chain scans.
            let mut cursor = scratch.buckets.get(b_idx).copied().unwrap_or(u32::MAX);
            let mut duplicate = false;
            while cursor != u32::MAX {
                if let Some(prev) = sig.blocks.get(cursor as usize)
                    && prev.weak == entry.weak
                    && prev.strong == entry.strong
                {
                    duplicate = true;
                    break;
                }
                cursor = scratch
                    .next
                    .get(cursor as usize)
                    .copied()
                    .unwrap_or(u32::MAX);
            }
            if duplicate {
                continue;
            }
            if let (Some(head), Some(link)) =
                (scratch.buckets.get_mut(b_idx), scratch.next.get_mut(i))
            {
                *link = *head;
                *head = i as u32;
            }
            let bit = h & bit_mask;
            if let Some(word) = scratch.bitset.get_mut(bit >> 6) {
                *word |= 1u64 << (bit & 63);
            }
        }
        (bit_mask, bucket_mask)
    }

    fn from_scratch(sig: BlockTable, scratch: &mut DeltaScratch) -> Self {
        let (bit_mask, bucket_mask) = Self::populate(&sig, scratch);
        Self {
            sig,
            bitset: std::mem::take(&mut scratch.bitset),
            bit_mask,
            buckets: std::mem::take(&mut scratch.buckets),
            bucket_mask,
            next: std::mem::take(&mut scratch.next),
        }
    }

    fn return_scratch(self, scratch: &mut DeltaScratch) {
        scratch.bitset = self.bitset;
        scratch.buckets = self.buckets;
        scratch.next = self.next;
    }

    #[inline]
    fn scan_bitset(&self, r: &mut RollingHash, out_bytes: &[u8], in_bytes: &[u8]) -> Option<usize> {
        if self.bitset.is_empty() {
            return None;
        }
        let bitset = self.bitset.as_slice();
        let mask = self.bit_mask;
        let mut cur = *r;
        for (step, (&out_b, &in_b)) in out_bytes.iter().zip(in_bytes).enumerate() {
            cur.roll(out_b, in_b);
            let bit = mix_weak(cur.value()) & mask;
            if let Some(&word) = bitset.get(bit >> 6)
                && (word & (1u64 << (bit & 63))) != 0
            {
                *r = cur;
                return Some(step + 1);
            }
        }
        *r = cur;
        None
    }

    #[inline]
    fn find_full(&self, weak: u32, block: &[u8], expected_next: Option<u32>) -> Option<u32> {
        let mut computed_strong: Option<[u8; STRONG_LEN]> = None;
        if let Some(idx) = expected_next
            && let Some(entry) = self.sig.blocks.get(idx as usize)
            && entry.weak == weak
        {
            let strong = *computed_strong.get_or_insert_with(|| strong_hash(block));
            if entry.strong == strong {
                return Some(idx);
            }
        }
        if self.bitset.is_empty() {
            return None;
        }
        let h = mix_weak(weak);
        let bit = h & self.bit_mask;
        let present = self
            .bitset
            .get(bit >> 6)
            .is_some_and(|word| (*word & (1u64 << (bit & 63))) != 0);
        if !present {
            return None;
        }
        let mut cursor = self
            .buckets
            .get(h & self.bucket_mask)
            .copied()
            .unwrap_or(u32::MAX);
        while cursor != u32::MAX {
            if let Some(entry) = self.sig.blocks.get(cursor as usize)
                && entry.weak == weak
            {
                let strong = *computed_strong.get_or_insert_with(|| strong_hash(block));
                if entry.strong == strong {
                    return Some(cursor);
                }
            }
            cursor = self.next.get(cursor as usize).copied().unwrap_or(u32::MAX);
        }
        None
    }

    fn find_tail(&self, tail: &[u8]) -> Option<u32> {
        if self.sig.tail_len == 0 || tail.len() != self.sig.tail_len {
            return None;
        }
        let entry = self.sig.blocks.get(self.sig.full_blocks)?;
        if entry.weak == RollingHash::compute(tail).value() && entry.strong == strong_hash(tail) {
            return Some(self.sig.full_blocks as u32);
        }
        None
    }
}

struct OpWriter {
    buf: Vec<u8>,
    pending_copy: Option<(u32, u32)>,
}

impl OpWriter {
    fn new(capacity: usize) -> Self {
        Self {
            buf: Vec::with_capacity(capacity),
            pending_copy: None,
        }
    }

    fn flush_copy(&mut self) {
        if let Some((start, count)) = self.pending_copy.take() {
            self.buf.push(OP_COPY_BLOCKS);
            self.buf.extend_from_slice(&start.to_be_bytes());
            self.buf.extend_from_slice(&count.to_be_bytes());
        }
    }

    fn push_copy(&mut self, block_idx: u32) {
        if let Some((start, count)) = self.pending_copy
            && start.checked_add(count) == Some(block_idx)
            && count < u32::MAX
        {
            self.pending_copy = Some((start, count + 1));
            return;
        }
        self.flush_copy();
        self.pending_copy = Some((block_idx, 1));
    }

    fn push_literal(&mut self, mut bytes: &[u8]) {
        if bytes.is_empty() {
            return;
        }
        self.flush_copy();
        while !bytes.is_empty() {
            let take = bytes.len().min(MAX_LITERAL_OP);
            if let Some((head, rest)) = bytes.split_at_checked(take) {
                self.buf.push(OP_LITERAL);
                self.buf
                    .extend_from_slice(&(head.len() as u32).to_be_bytes());
                self.buf.extend_from_slice(head);
                bytes = rest;
            } else {
                break;
            }
        }
    }

    fn should_flush_chunk(&self) -> bool {
        self.buf.len() >= TARGET_DELTA_CHUNK
    }

    fn take_chunk(&mut self) -> Vec<u8> {
        self.flush_copy();
        std::mem::take(&mut self.buf)
    }

    fn finish(mut self) -> Vec<u8> {
        self.flush_copy();
        self.buf
    }
}

/// Append delta ops for an in-memory source slice directly into `out`, reusing
/// `scratch` hash-index buffers across files in a packed reuse batch.
pub(super) fn encode_slice_ops_into(
    source: &[u8],
    sig: Signature,
    scratch: &mut DeltaScratch,
    out: &mut Vec<u8>,
) {
    let mut ops = OpWriter {
        buf: std::mem::take(out),
        pending_copy: None,
    };
    let Signature::Blocks(table) = sig else {
        ops.push_literal(source);
        *out = ops.finish();
        return;
    };

    let index = DeltaIndex::from_scratch(table, scratch);
    let bs = index.sig.block_size;
    let mut pos = 0usize;
    let mut lit_start = 0usize;
    let mut rolling: Option<RollingHash> = None;
    let mut expected_next: Option<u32> = None;

    while let Some(window) = source.get(pos..pos + bs) {
        let r = rolling.get_or_insert_with(|| RollingHash::compute(window));
        if let Some(blk) = index.find_full(r.value(), window, expected_next) {
            if let Some(lit) = source.get(lit_start..pos) {
                ops.push_literal(lit);
            }
            ops.push_copy(blk);
            pos += bs;
            lit_start = pos;
            rolling = None;
            expected_next = blk
                .checked_add(1)
                .filter(|&n| (n as usize) < index.sig.full_blocks);
            continue;
        }
        expected_next = None;
        let max_steps = source.len().saturating_sub(pos + bs);
        if max_steps > 0
            && let (Some(out_bytes), Some(in_bytes)) = (
                source.get(pos..pos + max_steps),
                source.get(pos + bs..pos + bs + max_steps),
            )
        {
            if let Some(step) = index.scan_bitset(r, out_bytes, in_bytes) {
                pos += step;
            } else {
                pos += max_steps + 1;
                rolling = None;
            }
        } else {
            pos += 1;
            rolling = None;
        }
    }

    if let Some(tail) = source.get(pos..) {
        if let Some(tail_blk) = index.find_tail(tail) {
            if let Some(lit) = source.get(lit_start..pos) {
                ops.push_literal(lit);
            }
            ops.push_copy(tail_blk);
            lit_start = source.len();
        }
        if let Some(lit) = source.get(lit_start..) {
            ops.push_literal(lit);
        }
    }
    index.return_scratch(scratch);
    *out = ops.finish();
}

/// Append delta ops for an in-memory source slice directly into `out` and
/// return the 32-byte end-to-end BLAKE3 digest of `source` (convenience wrapper for unit tests).
#[cfg(test)]
pub(super) fn encode_slice_into(
    source: &[u8],
    sig: Signature,
    out: &mut Vec<u8>,
) -> [u8; DIGEST_LEN] {
    let final_digest = digest_bytes(source);
    let mut scratch = DeltaScratch::default();
    encode_slice_ops_into(source, sig, &mut scratch, out);
    final_digest
}

/// Encode delta ops and the 32-byte end-to-end BLAKE3 digest of an in-memory source
/// slice (convenience wrapper for unit tests).
#[cfg(test)]
pub(super) fn encode_slice(source: &[u8], sig: Signature) -> (Vec<u8>, [u8; DIGEST_LEN]) {
    let mut out = Vec::with_capacity(256);
    let digest = encode_slice_into(source, sig, &mut out);
    (out, digest)
}

/// Stream a chunked Zstd-if-smaller delta stream followed by `raw_len == 0` and
/// the 32-byte end-to-end BLAKE3 digest (bounded memory for arbitrarily large files).
pub async fn send_stream(
    file: impl Read + Send + 'static,
    source_size: u64,
    sig: Signature,
    writer: &mut (impl AsyncWrite + Unpin),
) -> Result<u64, TransferError> {
    struct State<R> {
        file: R,
        remaining: u64,
        index: Option<DeltaIndex>,
        digest: blake3::Hasher,
        encoder: zstd::bulk::Compressor<'static>,
        compressed: Vec<u8>,
        cancelled: CancellationToken,
        buf: Vec<u8>,
        valid: usize,
        pos: usize,
        lit_start: usize,
        rolling: Option<RollingHash>,
        expected_next: Option<u32>,
        ops: OpWriter,
        eof_tail: bool,
        done: bool,
    }

    impl<R: Read> State<R> {
        fn check_active(&self) -> io::Result<()> {
            if self.cancelled.is_cancelled() {
                return Err(io::Error::new(
                    io::ErrorKind::Interrupted,
                    "Transfer cancelled",
                ));
            }
            Ok(())
        }

        fn flush_chunk(&mut self) -> io::Result<(Vec<u8>, usize)> {
            let raw = self.ops.take_chunk();
            let raw_len = raw.len();
            let wire = compress_delta_chunk(&mut self.encoder, &raw, &mut self.compressed)?;
            Ok((wire.unwrap_or(raw), raw_len))
        }

        fn refill(&mut self) -> io::Result<()> {
            self.check_active()?;
            if self.pos > self.lit_start
                && let Some(lit) = self.buf.get(self.lit_start..self.pos)
            {
                self.ops.push_literal(lit);
            }
            if self.pos > 0 && self.pos < self.valid {
                self.buf.copy_within(self.pos..self.valid, 0);
                self.valid -= self.pos;
            } else if self.pos >= self.valid {
                self.valid = 0;
            }
            self.pos = 0;
            self.lit_start = 0;
            let free = self.buf.len().saturating_sub(self.valid);
            let to_read = (free as u64).min(self.remaining) as usize;
            if to_read > 0
                && let Some(dst) = self.buf.get_mut(self.valid..self.valid + to_read)
            {
                self.file.read_exact(dst)?;
                self.digest.update(dst);
                self.valid += to_read;
                self.remaining -= to_read as u64;
            }
            Ok(())
        }

        fn next_chunk(&mut self) -> io::Result<Option<(Vec<u8>, usize)>> {
            if self.done {
                return Ok(None);
            }
            self.check_active()?;
            let Some(index) = self.index.as_ref() else {
                if self.remaining == 0 {
                    self.done = true;
                    return Ok(None);
                }
                let take = (self.remaining).min(TARGET_DELTA_CHUNK as u64) as usize;
                let mut raw_lit = vec![0u8; take];
                self.file.read_exact(&mut raw_lit)?;
                self.digest.update(&raw_lit);
                self.remaining -= take as u64;
                let mut ops = OpWriter::new(take + 8);
                ops.push_literal(&raw_lit);
                let raw = ops.finish();
                let raw_len = raw.len();
                let wire = compress_delta_chunk(&mut self.encoder, &raw, &mut self.compressed)?;
                if self.remaining == 0 {
                    self.done = true;
                }
                return Ok(Some((wire.unwrap_or(raw), raw_len)));
            };

            let bs = index.sig.block_size;
            loop {
                if self.eof_tail {
                    if self.lit_start < self.valid {
                        let budget = TARGET_DELTA_CHUNK.saturating_sub(self.ops.buf.len()).max(1);
                        let take = (self.valid - self.lit_start).min(budget);
                        if let Some(lit) = self.buf.get(self.lit_start..self.lit_start + take) {
                            self.ops.push_literal(lit);
                        }
                        self.lit_start += take;
                        if self.lit_start < self.valid {
                            return Ok(Some(self.flush_chunk()?));
                        }
                    }
                    self.done = true;
                    let raw = self.ops.take_chunk();
                    if raw.is_empty() {
                        return Ok(None);
                    }
                    let raw_len = raw.len();
                    let wire = compress_delta_chunk(&mut self.encoder, &raw, &mut self.compressed)?;
                    return Ok(Some((wire.unwrap_or(raw), raw_len)));
                }

                if self.ops.should_flush_chunk() {
                    return Ok(Some(self.flush_chunk()?));
                }
                if self.valid - self.pos < bs && self.remaining > 0 {
                    self.refill()?;
                    if self.ops.should_flush_chunk() {
                        return Ok(Some(self.flush_chunk()?));
                    }
                }
                let Some(index) = self.index.as_ref() else {
                    return Ok(None);
                };
                let valid_buf = self.buf.get(..self.valid).unwrap_or(&[]);
                if let Some(window) = valid_buf.get(self.pos..self.pos + bs) {
                    let r = self
                        .rolling
                        .get_or_insert_with(|| RollingHash::compute(window));
                    if let Some(blk) = index.find_full(r.value(), window, self.expected_next) {
                        if self.pos > self.lit_start
                            && let Some(lit) = valid_buf.get(self.lit_start..self.pos)
                        {
                            self.ops.push_literal(lit);
                        }
                        self.ops.push_copy(blk);
                        self.pos += bs;
                        self.lit_start = self.pos;
                        self.rolling = None;
                        self.expected_next = blk
                            .checked_add(1)
                            .filter(|&n| (n as usize) < index.sig.full_blocks);
                        if self.ops.should_flush_chunk() {
                            return Ok(Some(self.flush_chunk()?));
                        }
                    } else {
                        self.expected_next = None;
                        let lit_budget = TARGET_DELTA_CHUNK
                            .saturating_sub(self.ops.buf.len() + (self.pos - self.lit_start))
                            .max(1);
                        let avail_steps = self.valid.saturating_sub(self.pos + bs);
                        let max_steps = avail_steps.min(lit_budget);
                        if max_steps > 0
                            && let (Some(out_bytes), Some(in_bytes)) = (
                                valid_buf.get(self.pos..self.pos + max_steps),
                                valid_buf.get(self.pos + bs..self.pos + bs + max_steps),
                            )
                        {
                            if let Some(step) = index.scan_bitset(r, out_bytes, in_bytes) {
                                self.pos += step;
                            } else {
                                self.pos += max_steps;
                                if max_steps == avail_steps {
                                    self.pos += 1;
                                    self.rolling = None;
                                }
                            }
                        } else {
                            self.pos += 1;
                            self.rolling = None;
                        }
                        if self.ops.buf.len() + (self.pos - self.lit_start) >= TARGET_DELTA_CHUNK {
                            if let Some(lit) = self.buf.get(self.lit_start..self.pos) {
                                self.ops.push_literal(lit);
                            }
                            self.lit_start = self.pos;
                            return Ok(Some(self.flush_chunk()?));
                        }
                    }
                    continue;
                }
                // EOF: check optional final partial tail block, then emit any
                // remaining literal bytes in bounded <= TARGET_DELTA_CHUNK pieces.
                if self.remaining == 0 {
                    if let Some(tail) = valid_buf.get(self.pos..self.valid)
                        && let Some(tail_blk) = index.find_tail(tail)
                    {
                        if self.pos > self.lit_start
                            && let Some(lit) = valid_buf.get(self.lit_start..self.pos)
                        {
                            self.ops.push_literal(lit);
                        }
                        self.ops.push_copy(tail_blk);
                        self.pos = self.valid;
                        self.lit_start = self.valid;
                    }
                    self.eof_tail = true;
                }
            }
        }
    }

    let (buf_cap, index) = match sig {
        Signature::Blocks(table) => {
            let cap = table.block_size.saturating_mul(4).max(COPY_BUFFER);
            (cap, Some(DeltaIndex::new(table)))
        }
        Signature::Missing | Signature::WholeHash { .. } => (0, None),
    };
    let cancelled = CancellationToken::new();
    let _stop = cancelled.clone().drop_guard();
    let mut state = State {
        file,
        remaining: source_size,
        index,
        digest: blake3::Hasher::new(),
        encoder: zstd::bulk::Compressor::new(1)?,
        compressed: Vec::new(),
        cancelled,
        buf: vec![0u8; buf_cap],
        valid: 0,
        pos: 0,
        lit_start: 0,
        rolling: None,
        expected_next: None,
        ops: OpWriter::new(256),
        eof_tail: false,
        done: false,
    };

    let mut payload_bytes = 0u64;
    let mut first_buf = Vec::new();
    loop {
        let chunk;
        (state, chunk) = tokio::task::spawn_blocking(move || {
            let chunk = state.next_chunk()?;
            Ok::<_, io::Error>((state, chunk))
        })
        .await
        .map_err(io::Error::other)??;
        let Some((wire, raw_len)) = chunk else {
            break;
        };
        let mut prefix = [0u8; 8];
        if let Some(slot) = prefix.get_mut(0..4) {
            slot.copy_from_slice(&(raw_len as u32).to_be_bytes());
        }
        if let Some(slot) = prefix.get_mut(4..8) {
            slot.copy_from_slice(&(wire.len() as u32).to_be_bytes());
        }
        stream::write_prefixed_chunked(writer, &prefix, &wire, &mut first_buf).await?;
        payload_bytes += wire.len() as u64;
    }
    let final_digest = finish_digest(state.digest);
    writer.write_u32(0).await?;
    writer.write_all(&final_digest).await?;
    Ok(payload_bytes)
}

fn compress_delta_chunk(
    encoder: &mut zstd::bulk::Compressor<'_>,
    raw: &[u8],
    scratch: &mut Vec<u8>,
) -> io::Result<Option<Vec<u8>>> {
    if raw.len() < 128 {
        return Ok(None);
    }
    // Skip compressing incompressible literal runs quickly.
    if let Some(sample) = raw.get(..16 * 1024)
        && block::compress_to_scratch(encoder, sample, scratch)?.is_none()
    {
        return Ok(None);
    }
    block::compress_into(encoder, raw, scratch)
}

enum BufferedBasis<'a, F> {
    Slice(&'a [u8]),
    #[cfg(not(target_os = "android"))]
    InPlace,
    LazyFile {
        open: F,
        file: Option<fs::File>,
        pos: Option<u64>,
    },
}

fn apply_buffered_slice_core<F>(
    mut ops: &[u8],
    sig: &Signature,
    mut basis: BufferedBasis<'_, F>,
    dst: &mut [u8],
    expected_digest: &[u8; DIGEST_LEN],
) -> files::Result<Option<fs::File>>
where
    F: FnMut() -> files::Result<fs::File>,
{
    let expected_size = dst.len() as u64;
    let mut written = 0usize;

    while !ops.is_empty() {
        let tag = take_bytes(&mut ops, 1)?
            .first()
            .copied()
            .ok_or(Error::BadRequest("Truncated delta opcode"))?;
        match tag {
            OP_COPY_BLOCKS => {
                let args = take_bytes(&mut ops, 8)?;
                let start = read_u32_be(args, 0)?;
                let count = read_u32_be(args, 4)?;
                let (offset, len) = sig.block_range(start, count)?;
                let new_len = (written as u64)
                    .checked_add(len)
                    .ok_or(Error::BadRequest("Reconstructed file overflow"))?;
                if new_len > expected_size {
                    return Err(Error::BadRequest("Reconstructed file exceeds offered size"));
                }
                let len_usize = usize::try_from(len)
                    .map_err(|_| Error::BadRequest("Delta block length overflow"))?;
                match &mut basis {
                    BufferedBasis::Slice(bytes) => {
                        let out_slice =
                            dst.get_mut(written..written + len_usize).ok_or_else(|| {
                                Error::Internal("Delta output buffer unavailable".into())
                            })?;
                        let start_idx = usize::try_from(offset)
                            .map_err(|_| Error::BadRequest("Delta block offset overflow"))?;
                        let end_idx = start_idx
                            .checked_add(len_usize)
                            .ok_or(Error::BadRequest("Delta block length overflow"))?;
                        let src = bytes
                            .get(start_idx..end_idx)
                            .ok_or(Error::BadRequest("Delta block reference out of bounds"))?;
                        out_slice.copy_from_slice(src);
                    }
                    #[cfg(not(target_os = "android"))]
                    BufferedBasis::InPlace => {
                        if offset != written as u64 {
                            return Err(Error::Internal(
                                "Non-in-place delta passed to in-place applier".into(),
                            ));
                        }
                    }
                    BufferedBasis::LazyFile { open, file, pos } => {
                        let out_slice =
                            dst.get_mut(written..written + len_usize).ok_or_else(|| {
                                Error::Internal("Delta output buffer unavailable".into())
                            })?;
                        let basis_file = match file {
                            Some(file) => file,
                            None => file.insert(open()?),
                        };
                        if *pos != Some(offset) {
                            basis_file.seek(SeekFrom::Start(offset))?;
                        }
                        basis_file.read_exact(out_slice)?;
                        *pos = Some(offset + len);
                    }
                }
                written += len_usize;
            }
            OP_LITERAL => {
                let len = read_u32_be(take_bytes(&mut ops, 4)?, 0)? as usize;
                if len == 0 || len > MAX_LITERAL_OP {
                    return Err(Error::BadRequest("Invalid delta literal length"));
                }
                let new_len = (written as u64)
                    .checked_add(len as u64)
                    .ok_or(Error::BadRequest("Reconstructed file overflow"))?;
                if new_len > expected_size {
                    return Err(Error::BadRequest("Reconstructed file exceeds offered size"));
                }
                let lit = take_bytes(&mut ops, len)?;
                let out_slice = dst
                    .get_mut(written..written + len)
                    .ok_or_else(|| Error::Internal("Delta output buffer unavailable".into()))?;
                out_slice.copy_from_slice(lit);
                written += len;
            }
            _ => return Err(Error::BadRequest("Unknown delta opcode")),
        }
    }

    if written != dst.len() {
        return Err(Error::BadRequest("Reconstructed file length mismatch"));
    }
    if &digest_bytes(dst) != expected_digest {
        return Err(Error::BadRequest("Reconstructed file digest mismatch"));
    }
    match basis {
        BufferedBasis::Slice(_) => Ok(None),
        #[cfg(not(target_os = "android"))]
        BufferedBasis::InPlace => Ok(None),
        BufferedBasis::LazyFile { file, .. } => Ok(file),
    }
}

/// Return `true` when `ops` consists solely of `OP_COPY_BLOCKS` instructions
/// copying `0..target_len` from identical offsets of a same-size basis.
/// Malformed streams return `false` so the standard apply path reports canonical errors.
#[cfg(not(target_os = "android"))]
pub(super) fn is_identity_delta(mut ops: &[u8], sig: &Signature, target_len: usize) -> bool {
    let expected_size = target_len as u64;
    if expected_size == 0 || sig.basis_size() != expected_size {
        return false;
    }
    let mut written = 0u64;
    while !ops.is_empty() {
        let Ok(tag_bytes) = take_bytes(&mut ops, 1) else {
            return false;
        };
        if tag_bytes.first() != Some(&OP_COPY_BLOCKS) {
            return false;
        }
        let Ok(args) = take_bytes(&mut ops, 8) else {
            return false;
        };
        let (Ok(start), Ok(count)) = (read_u32_be(args, 0), read_u32_be(args, 4)) else {
            return false;
        };
        let Ok((offset, len)) = sig.block_range(start, count) else {
            return false;
        };
        if offset != written {
            return false;
        }
        let Some(new_len) = written.checked_add(len) else {
            return false;
        };
        if new_len > expected_size {
            return false;
        }
        written = new_len;
    }
    written == expected_size
}

/// Return `true` when every `OP_COPY_BLOCKS` instruction copies from the exact
/// offset it writes to and the op stream reconstructs `target_len` valid bytes.
/// Malformed streams return `false` so the standard apply path reports canonical errors.
#[cfg(not(target_os = "android"))]
pub(super) fn is_in_place_delta(mut ops: &[u8], sig: &Signature, target_len: usize) -> bool {
    let expected_size = target_len as u64;
    let mut written = 0u64;
    while !ops.is_empty() {
        let Ok(tag_bytes) = take_bytes(&mut ops, 1) else {
            return false;
        };
        let Some(&tag) = tag_bytes.first() else {
            return false;
        };
        match tag {
            OP_COPY_BLOCKS => {
                let Ok(args) = take_bytes(&mut ops, 8) else {
                    return false;
                };
                let (Ok(start), Ok(count)) = (read_u32_be(args, 0), read_u32_be(args, 4)) else {
                    return false;
                };
                let Ok((offset, len)) = sig.block_range(start, count) else {
                    return false;
                };
                if offset != written {
                    return false;
                }
                let Some(new_len) = written.checked_add(len) else {
                    return false;
                };
                if new_len > expected_size {
                    return false;
                }
                written = new_len;
            }
            OP_LITERAL => {
                let Ok(len_bytes) = take_bytes(&mut ops, 4) else {
                    return false;
                };
                let Ok(len) = read_u32_be(len_bytes, 0) else {
                    return false;
                };
                let len_usize = len as usize;
                if len_usize == 0 || len_usize > MAX_LITERAL_OP {
                    return false;
                }
                let Some(new_len) = written.checked_add(u64::from(len)) else {
                    return false;
                };
                if new_len > expected_size || take_bytes(&mut ops, len_usize).is_err() {
                    return false;
                }
                written = new_len;
            }
            _ => return false,
        }
    }
    written == expected_size
}

/// Apply an in-place delta directly over `dst` (which already holds the verified
/// basis bytes at identical offsets), writing only literal spans and verifying
/// exact reconstructed length and 32-byte BLAKE3 digest.
#[cfg(not(target_os = "android"))]
pub(super) fn apply_in_place_slice(
    ops: &[u8],
    sig: &Signature,
    dst: &mut [u8],
    expected_digest: &[u8; DIGEST_LEN],
) -> files::Result<()> {
    apply_buffered_slice_core::<fn() -> files::Result<fs::File>>(
        ops,
        sig,
        BufferedBasis::InPlace,
        dst,
        expected_digest,
    )?;
    Ok(())
}

/// Apply delta ops directly into an exact-length output slice against an in-memory
/// basis slice, verifying bounds, exact length, and contiguous BLAKE3 digest.
#[cfg(not(target_os = "android"))]
pub(super) fn apply_buffered_from_slice_into_slice(
    ops: &[u8],
    sig: &Signature,
    basis_bytes: &[u8],
    dst: &mut [u8],
    expected_digest: &[u8; DIGEST_LEN],
) -> files::Result<()> {
    apply_buffered_slice_core::<fn() -> files::Result<fs::File>>(
        ops,
        sig,
        BufferedBasis::Slice(basis_bytes),
        dst,
        expected_digest,
    )?;
    Ok(())
}

/// Apply delta ops directly into an exact-length output slice against a lazily
/// opened basis file, verifying bounds, exact length, and contiguous BLAKE3 digest.
#[cfg(not(target_os = "android"))]
pub(super) fn apply_buffered_into_slice(
    ops: &[u8],
    sig: &Signature,
    open_basis: impl FnMut() -> files::Result<fs::File>,
    dst: &mut [u8],
    expected_digest: &[u8; DIGEST_LEN],
) -> files::Result<Option<fs::File>> {
    apply_buffered_slice_core(
        ops,
        sig,
        BufferedBasis::LazyFile {
            open: open_basis,
            file: None,
            pos: None,
        },
        dst,
        expected_digest,
    )
}

/// Apply delta ops directly into `out` against an in-memory basis byte slice
/// captured during signature generation, avoiding a second file open and read.
pub fn apply_buffered_from_slice_into(
    ops: &[u8],
    sig: &Signature,
    basis_bytes: &[u8],
    expected_size: u64,
    expected_digest: &[u8; DIGEST_LEN],
    out: &mut Vec<u8>,
) -> files::Result<()> {
    let target_len = usize::try_from(expected_size)
        .map_err(|_| Error::BadRequest("Invalid target file size"))?;
    let start = out.len();
    out.resize(start + target_len, 0);
    let dst = out
        .get_mut(start..start + target_len)
        .ok_or_else(|| Error::Internal("Delta output buffer unavailable".into()))?;
    if let Err(err) = apply_buffered_slice_core::<fn() -> files::Result<fs::File>>(
        ops,
        sig,
        BufferedBasis::Slice(basis_bytes),
        dst,
        expected_digest,
    ) {
        out.truncate(start);
        return Err(err);
    }
    Ok(())
}

/// Apply delta ops directly into `out` against a lazily opened basis file
/// (used for `<= 8 MiB` packed transfer batches). Opens the basis only if `ops`
/// actually references a valid block range; verifies bounds, length, and BLAKE3.
pub fn apply_buffered_into(
    ops: &[u8],
    sig: &Signature,
    open_basis: impl FnMut() -> files::Result<fs::File>,
    expected_size: u64,
    expected_digest: &[u8; DIGEST_LEN],
    out: &mut Vec<u8>,
) -> files::Result<Option<fs::File>> {
    let target_len = usize::try_from(expected_size)
        .map_err(|_| Error::BadRequest("Invalid target file size"))?;
    let start = out.len();
    out.resize(start + target_len, 0);
    let dst = out
        .get_mut(start..start + target_len)
        .ok_or_else(|| Error::Internal("Delta output buffer unavailable".into()))?;
    match apply_buffered_slice_core(
        ops,
        sig,
        BufferedBasis::LazyFile {
            open: open_basis,
            file: None,
            pos: None,
        },
        dst,
        expected_digest,
    ) {
        Ok(basis) => Ok(basis),
        Err(err) => {
            out.truncate(start);
            Err(err)
        }
    }
}

#[cfg(test)]
pub(super) fn apply_buffered(
    ops: &[u8],
    sig: &Signature,
    open_basis: impl FnMut() -> files::Result<fs::File>,
    expected_size: u64,
    expected_digest: &[u8; DIGEST_LEN],
) -> files::Result<(Vec<u8>, Option<fs::File>)> {
    let target_len = usize::try_from(expected_size)
        .map_err(|_| Error::BadRequest("Invalid target file size"))?;
    let mut out = Vec::with_capacity(target_len);
    let basis = apply_buffered_into(
        ops,
        sig,
        open_basis,
        expected_size,
        expected_digest,
        &mut out,
    )?;
    Ok((out, basis))
}

/// A stage receives verified output in order. Only the existing basis needs seeking.
pub trait Stage: Send {
    fn write(&mut self, chunk: &[u8]) -> impl Future<Output = files::Result<()>> + Send;
}

#[cfg(not(target_os = "android"))]
impl Stage for super::Upload {
    async fn write(&mut self, chunk: &[u8]) -> files::Result<()> {
        self.write(chunk).await
    }
}

pub enum StreamOutcome<S> {
    Unchanged,
    Written(Box<S>),
}

struct StreamBasis {
    file: Option<fs::File>,
    pos: Option<u64>,
    buf: Vec<u8>,
}

impl StreamBasis {
    async fn copy_range(
        &mut self,
        stage: &mut impl Stage,
        mut digest: blake3::Hasher,
        offset: u64,
        mut left: u64,
    ) -> files::Result<blake3::Hasher> {
        let mut basis_file = self
            .file
            .take()
            .ok_or(Error::BadRequest("Delta referenced missing basis"))?;
        let mut cur_off = offset;
        let mut cur_pos = self.pos;
        while left > 0 {
            let step = left.min(TARGET_DELTA_CHUNK as u64) as usize;
            let mut buf = std::mem::take(&mut self.buf);
            let (returned_file, returned_buf, returned_digest) =
                tokio::task::spawn_blocking(move || {
                    if cur_pos != Some(cur_off) {
                        basis_file.seek(SeekFrom::Start(cur_off))?;
                    }
                    if buf.len() < step {
                        buf.resize(step, 0);
                    }
                    let dst = buf
                        .get_mut(..step)
                        .ok_or_else(|| io::Error::other("Delta copy buffer unavailable"))?;
                    basis_file.read_exact(dst)?;
                    digest.update(dst);
                    Ok::<_, io::Error>((basis_file, buf, digest))
                })
                .await
                .map_err(io::Error::other)??;
            basis_file = returned_file;
            self.buf = returned_buf;
            digest = returned_digest;
            let chunk = self
                .buf
                .get(..step)
                .ok_or_else(|| Error::Internal("Delta copy buffer unavailable".into()))?;
            stage.write(chunk).await?;
            cur_off += step as u64;
            cur_pos = Some(cur_off);
            left -= step as u64;
        }
        self.file = Some(basis_file);
        self.pos = cur_pos;
        Ok(digest)
    }
}

async fn ensure_stage<'a, F, Fut, S: Stage>(
    stage: &'a mut Option<S>,
    open_stage: &mut Option<F>,
) -> files::Result<&'a mut S>
where
    F: FnOnce() -> Fut,
    Fut: std::future::Future<Output = files::Result<S>>,
{
    match stage {
        Some(upload) => Ok(upload),
        None => {
            let opener = open_stage
                .take()
                .ok_or_else(|| Error::Internal("Streaming stage opener exhausted".into()))?;
            Ok(stage.insert(opener().await?))
        }
    }
}

async fn materialize_stage<'a, F, Fut, S: Stage>(
    stage: &'a mut Option<S>,
    open_stage: &mut Option<F>,
    basis: &mut StreamBasis,
    deferred_identity: &mut u64,
    mut digest: blake3::Hasher,
) -> files::Result<(&'a mut S, blake3::Hasher)>
where
    F: FnOnce() -> Fut,
    Fut: std::future::Future<Output = files::Result<S>>,
{
    let target = ensure_stage(stage, open_stage).await?;
    if *deferred_identity > 0 {
        digest = basis
            .copy_range(target, digest, 0, *deferred_identity)
            .await?;
        *deferred_identity = 0;
    }
    Ok((target, digest))
}

/// Stream-apply chunked delta frames from `io` into a lazily opened stage,
/// verifying block bounds, exact output length, and 32-byte BLAKE3 digest.
/// When `allow_in_place` is true and the stream is an exact contiguous identity
/// copy of `basis` whose `whole_digest` matches the sender's final digest,
/// returns `StreamOutcome::Unchanged` without ever opening a staging temp file.
pub async fn apply_stream<F, Fut, S: Stage>(
    io: &mut (impl AsyncRead + Unpin),
    open_stage: F,
    sig: &Signature,
    basis: Option<fs::File>,
    expected_size: u64,
    allow_in_place: bool,
) -> files::Result<(u64, Option<fs::File>, StreamOutcome<S>)>
where
    F: FnOnce() -> Fut,
    Fut: std::future::Future<Output = files::Result<S>>,
{
    let mut open_stage = Some(open_stage);
    let mut stage: Option<S> = None;
    let mut decompressor: Option<zstd::bulk::Decompressor<'static>> = None;
    let mut digest = blake3::Hasher::new();
    let mut written = 0u64;
    let mut deferred_identity = 0u64;
    let mut identity_mode = allow_in_place
        && basis.is_some()
        && sig.whole_digest().is_some()
        && sig.basis_size() == expected_size;
    let mut basis = StreamBasis {
        file: basis,
        pos: None,
        buf: Vec::new(),
    };
    let mut payload_bytes = 0u64;

    loop {
        let raw_len = io.read_u32().await? as usize;
        if raw_len == 0 {
            break;
        }
        if raw_len > MAX_DELTA_RAW_CHUNK {
            return Err(Error::BadRequest("Delta chunk exceeds maximum size"));
        }
        let wire_len = io.read_u32().await? as usize;
        if wire_len == 0 || wire_len > raw_len {
            return Err(Error::BadRequest("Invalid delta chunk wire length"));
        }
        let mut wire = vec![0u8; wire_len];
        io.read_exact(&mut wire).await?;
        payload_bytes += wire_len as u64;

        let decoded = if wire_len == raw_len {
            wire
        } else {
            let mut dec = decompressor.take();
            let (out, returned) = tokio::task::spawn_blocking(move || {
                let d = match &mut dec {
                    Some(d) => d,
                    None => dec.insert(zstd::bulk::Decompressor::new()?),
                };
                let bytes = d.decompress(&wire, raw_len)?;
                Ok::<_, io::Error>((bytes, dec))
            })
            .await
            .map_err(io::Error::other)??;
            decompressor = returned;
            if out.len() != raw_len {
                return Err(Error::BadRequest("Incorrect delta chunk decoded length"));
            }
            out
        };

        let mut ops = decoded.as_slice();
        while !ops.is_empty() {
            let tag = take_bytes(&mut ops, 1)?
                .first()
                .copied()
                .ok_or(Error::BadRequest("Truncated delta opcode"))?;
            match tag {
                OP_COPY_BLOCKS => {
                    let args = take_bytes(&mut ops, 8)?;
                    let start = read_u32_be(args, 0)?;
                    let count = read_u32_be(args, 4)?;
                    let (offset, len) = sig.block_range(start, count)?;
                    let new_written = written
                        .checked_add(len)
                        .ok_or(Error::BadRequest("Reconstructed file overflow"))?;
                    if new_written > expected_size {
                        return Err(Error::BadRequest("Reconstructed file exceeds offered size"));
                    }
                    if identity_mode && offset == written {
                        written = new_written;
                        deferred_identity = written;
                        continue;
                    }
                    identity_mode = false;
                    let target;
                    (target, digest) = materialize_stage(
                        &mut stage,
                        &mut open_stage,
                        &mut basis,
                        &mut deferred_identity,
                        digest,
                    )
                    .await?;
                    digest = basis.copy_range(target, digest, offset, len).await?;
                    written = new_written;
                }
                OP_LITERAL => {
                    let len = read_u32_be(take_bytes(&mut ops, 4)?, 0)? as usize;
                    if len == 0 || len > MAX_LITERAL_OP {
                        return Err(Error::BadRequest("Invalid delta literal length"));
                    }
                    let new_written = written
                        .checked_add(len as u64)
                        .ok_or(Error::BadRequest("Reconstructed file overflow"))?;
                    if new_written > expected_size {
                        return Err(Error::BadRequest("Reconstructed file exceeds offered size"));
                    }
                    let lit = take_bytes(&mut ops, len)?;
                    identity_mode = false;
                    let target;
                    (target, digest) = materialize_stage(
                        &mut stage,
                        &mut open_stage,
                        &mut basis,
                        &mut deferred_identity,
                        digest,
                    )
                    .await?;
                    digest.update(lit);
                    target.write(lit).await?;
                    written = new_written;
                }
                _ => return Err(Error::BadRequest("Unknown delta opcode")),
            }
        }
    }

    let mut expected_digest = [0u8; DIGEST_LEN];
    io.read_exact(&mut expected_digest).await?;
    if written != expected_size {
        return Err(Error::BadRequest("Reconstructed file length mismatch"));
    }
    if identity_mode {
        if sig.whole_digest() != Some(&expected_digest) {
            return Err(Error::BadRequest("Reconstructed file digest mismatch"));
        }
        return Ok((payload_bytes, basis.file, StreamOutcome::Unchanged));
    }
    if finish_digest(digest) != expected_digest {
        return Err(Error::BadRequest("Reconstructed file digest mismatch"));
    }
    let _ = ensure_stage(&mut stage, &mut open_stage).await?;
    let upload = stage
        .take()
        .ok_or_else(|| Error::Internal("Streaming stage unavailable".into()))?;
    Ok((
        payload_bytes,
        basis.file,
        StreamOutcome::Written(Box::new(upload)),
    ))
}

#[cfg(test)]
mod tests {
    use super::*;
    use std::io::Cursor;

    #[test]
    fn rolling_hash_matches_direct_compute_across_block_sizes() {
        let mut data = vec![0u8; 200_000];
        for (i, b) in data.iter_mut().enumerate() {
            *b = ((i.wrapping_mul(131) ^ (i >> 3)) & 0xff) as u8;
        }
        for bs in [1024usize, 4096, 8192, 65536] {
            let mut r = RollingHash::compute(&data[..bs]);
            for pos in 0..4096 {
                let direct = RollingHash::compute(&data[pos..pos + bs]);
                assert_eq!(r.value(), direct.value(), "mismatch at bs={bs} pos={pos}");
                r.roll(data[pos], data[pos + bs]);
            }
        }
    }

    #[test]
    fn adaptive_eligibility_and_block_sizing_stay_bounded() {
        assert!(eligible(0, 0));
        assert!(!eligible(0, 4096));
        assert!(!eligible(4096, 0));
        assert!(eligible(1, 1));
        assert!(!eligible(1, 2));
        assert!(eligible(4095, 4095));
        assert!(!eligible(4095, 4096));
        assert!(!eligible(4096, 4095));
        assert!(eligible(4096, 4096));
        // Huge basis with tiny target rejects reuse (signature exceeds cost gate).
        assert!(!eligible(16 * 1024, 100 * 1024 * 1024));
        assert!(block_size(u64::MAX).is_none());
        // Multi-GiB files stay strictly capped at MAX_BLOCKS entries (<= 768 KiB + header).
        for size in [
            4096u64,
            1024 * 1024,
            32 * 1024 * 1024,
            1024 * 1024 * 1024,
            32 * 1024 * 1024 * 1024,
        ] {
            let bs = block_size(size).unwrap() as u64;
            assert!(size.div_ceil(bs) <= MAX_BLOCKS as u64);
            assert!(blocks_sig_raw_size(size, true).unwrap() as usize <= MAX_SIG_FRAME);
        }
    }

    #[test]
    fn signature_variants_round_trip_and_reject_invalid_encodings() {
        let cancel = CancellationToken::new();

        // Missing
        let mut raw = Vec::new();
        Signature::missing().encode_into(&mut raw);
        assert_eq!(raw, [SIG_MISSING]);
        let mut slice = raw.as_slice();
        let decoded = Signature::decode_from(&mut slice).unwrap();
        assert!(slice.is_empty());
        assert!(matches!(decoded, Signature::Missing));
        assert!(decoded.is_eligible_for(0));
        assert!(decoded.is_eligible_for(8192));

        // 0 B WholeHash
        let mut raw = Vec::new();
        let sig0 = Signature::from_reader(&mut Cursor::new(&[][..]), 0, true, &cancel).unwrap();
        sig0.encode_into(&mut raw);
        let mut slice = raw.as_slice();
        let decoded = Signature::decode_from(&mut slice).unwrap();
        assert!(slice.is_empty());
        assert!(decoded.matches_whole(0, &EMPTY_DIGEST));
        assert!(decoded.is_eligible_for(0));
        assert!(!decoded.is_eligible_for(1));

        // < 4 KiB WholeHash
        let small = deterministic_bytes(1234, 6);
        let mut raw = Vec::new();
        let sig_small =
            Signature::from_reader(&mut Cursor::new(small.as_slice()), 1234, true, &cancel)
                .unwrap();
        sig_small.encode_into(&mut raw);
        let mut slice = raw.as_slice();
        let decoded = Signature::decode_from(&mut slice).unwrap();
        assert!(slice.is_empty());
        assert!(decoded.matches_whole(1234, &digest_bytes(&small)));
        assert!(decoded.is_eligible_for(1234));
        assert!(!decoded.is_eligible_for(4096));

        // Blocks without whole digest (valid for both different and equal sizes) vs BlocksWithDigest (same size only)
        let medium = deterministic_bytes(8192, 8);
        let sig_no_digest =
            Signature::from_reader(&mut Cursor::new(medium.as_slice()), 8192, false, &cancel)
                .unwrap();
        let sig_with_digest =
            Signature::from_reader(&mut Cursor::new(medium.as_slice()), 8192, true, &cancel)
                .unwrap();
        assert!(sig_no_digest.whole_digest().is_none());
        assert!(sig_no_digest.is_eligible_for(16384));
        assert!(sig_no_digest.is_eligible_for(8192));
        assert!(sig_with_digest.matches_whole(8192, &digest_bytes(&medium)));
        assert!(sig_with_digest.is_eligible_for(8192));
        assert!(!sig_with_digest.is_eligible_for(16384));

        // Reject invalid tags, out-of-range whole-hash size, and wrong empty digest.
        assert!(Signature::decode_from(&mut [0x7f_u8].as_slice()).is_err());
        let mut bad_whole = vec![SIG_WHOLE_HASH];
        bad_whole.extend_from_slice(&(MIN_DELTA_BYTES as u16).to_be_bytes());
        bad_whole.extend_from_slice(&[0u8; DIGEST_LEN]);
        assert!(Signature::decode_from(&mut bad_whole.as_slice()).is_err());
        let mut bad_empty = vec![SIG_WHOLE_HASH, 0, 0];
        bad_empty.extend_from_slice(&[0u8; DIGEST_LEN]);
        assert!(Signature::decode_from(&mut bad_empty.as_slice()).is_err());
    }

    fn deterministic_bytes(len: usize, seed: u8) -> Vec<u8> {
        let mut out = vec![0u8; len];
        let mut state: u64 = 0x9E37_79B9_7F4A_7C15 ^ u64::from(seed);
        for b in &mut out {
            state = state
                .wrapping_mul(6_364_136_223_846_793_005)
                .wrapping_add(1);
            *b = (state >> 56) as u8;
        }
        out
    }

    #[test]
    fn slice_round_trip_covers_edits_prepend_append_scattered_touch_and_replace() {
        let dir = tempfile::tempdir().unwrap();
        let basis_path = dir.path().join("basis");
        // Non-power-of-two size exercises partial tail block matching too.
        let base = deterministic_bytes(512 * 1024 + 333, 1);
        fs::write(&basis_path, &base).unwrap();

        let mut edit_mid = base.clone();
        for b in &mut edit_mid[256 * 1024..256 * 1024 + 4096] {
            *b ^= 0x5A;
        }
        let mut prepend = Vec::with_capacity(base.len() + 1);
        prepend.push(0x42);
        prepend.extend_from_slice(&base);

        let mut append = base.clone();
        append.extend_from_slice(&deterministic_bytes(4096, 2));

        let mut scattered = base.clone();
        for i in 1..9 {
            let off = i * (base.len() / 10);
            for b in &mut scattered[off..off + 512] {
                *b ^= 0xA5;
            }
        }

        let replace = deterministic_bytes(base.len(), 9);
        let zeros = vec![0u8; 256 * 1024 + 77];

        for (label, basis_data, target_data, expect_small) in [
            ("touch_mtime", &base, &base, true),
            ("edit_mid", &base, &edit_mid, true),
            ("prepend_1b", &base, &prepend, true),
            ("append_4k", &base, &append, true),
            ("scattered", &base, &scattered, true),
            ("full_replace", &base, &replace, false),
            ("all_zeros", &zeros, &zeros, true),
        ] {
            fs::write(&basis_path, basis_data).unwrap();
            let mut cursor = Cursor::new(basis_data.as_slice());
            let sig = Signature::from_reader(
                &mut cursor,
                basis_data.len() as u64,
                basis_data.len() == target_data.len(),
                &CancellationToken::new(),
            )
            .unwrap();
            let mut raw_sig = Vec::new();
            sig.encode_into(&mut raw_sig);
            let mut raw_slice = raw_sig.as_slice();
            let decoded_sig = Signature::decode_from(&mut raw_slice).unwrap();
            assert!(raw_slice.is_empty());

            let (ops, digest) = encode_slice(target_data, decoded_sig.clone());
            if expect_small {
                assert!(
                    ops.len() < target_data.len() / 4,
                    "{label}: expected compact delta, got {} vs {} bytes",
                    ops.len(),
                    target_data.len()
                );
            }
            let mut opened = false;
            let (rebuilt, _) = apply_buffered(
                &ops,
                &decoded_sig,
                || {
                    opened = true;
                    Ok(fs::File::open(&basis_path)?)
                },
                target_data.len() as u64,
                &digest,
            )
            .unwrap();
            assert_eq!(rebuilt, *target_data, "mismatch on {label}");
            if label == "full_replace" {
                assert!(!opened, "0%-match full_replace must not reopen basis");
            }
        }
    }

    #[test]
    fn missing_signature_falls_back_to_literals_and_rejects_copy_ops() {
        let target = deterministic_bytes(16 * 1024, 3);
        let (ops, digest) = encode_slice(&target, Signature::missing());
        let no_basis = || Err(Error::BadRequest("Unexpected basis open"));
        let (rebuilt, basis) = apply_buffered(
            &ops,
            &Signature::missing(),
            no_basis,
            target.len() as u64,
            &digest,
        )
        .unwrap();
        assert_eq!(rebuilt, target);
        assert!(basis.is_none());

        // Forged CopyBlocks against a Missing signature must fail closed before opening basis.
        let mut forged = vec![OP_COPY_BLOCKS];
        forged.extend_from_slice(&0u32.to_be_bytes());
        forged.extend_from_slice(&1u32.to_be_bytes());
        let mut opened = false;
        assert!(
            apply_buffered(
                &forged,
                &Signature::missing(),
                || {
                    opened = true;
                    Err(Error::BadRequest("Unexpected basis open"))
                },
                target.len() as u64,
                &digest
            )
            .is_err()
        );
        assert!(!opened);
    }

    #[test]
    fn apply_buffered_rejects_oob_refs_bad_opcodes_length_and_digest_mismatch() {
        let dir = tempfile::tempdir().unwrap();
        let basis_path = dir.path().join("basis");
        let base = deterministic_bytes(16 * 1024, 4);
        fs::write(&basis_path, &base).unwrap();
        let sig = Signature::from_reader(
            &mut Cursor::new(base.as_slice()),
            base.len() as u64,
            true,
            &CancellationToken::new(),
        )
        .unwrap();
        let block_count = match &sig {
            Signature::Blocks(table) => table.blocks.len() as u32,
            _ => panic!("expected block signature"),
        };
        let (ops, mut digest) = encode_slice(&base, sig.clone());
        let open = || Ok(fs::File::open(&basis_path)?);

        // 1. Corrupt digest
        digest[0] ^= 0xff;
        assert!(apply_buffered(&ops, &sig, open, base.len() as u64, &digest).is_err());
        digest[0] ^= 0xff;

        // 2. Wrong expected length
        assert!(apply_buffered(&ops, &sig, open, base.len() as u64 + 1, &digest).is_err());

        // 3. Out-of-bounds block index (rejected without opening basis)
        let mut oob = vec![OP_COPY_BLOCKS];
        oob.extend_from_slice(&block_count.to_be_bytes());
        oob.extend_from_slice(&1u32.to_be_bytes());
        let mut opened = false;
        assert!(
            apply_buffered(
                &oob,
                &sig,
                || {
                    opened = true;
                    open()
                },
                base.len() as u64,
                &digest
            )
            .is_err()
        );
        assert!(!opened);

        // 4. Zero block count
        let mut zero_cnt = vec![OP_COPY_BLOCKS];
        zero_cnt.extend_from_slice(&0u32.to_be_bytes());
        zero_cnt.extend_from_slice(&0u32.to_be_bytes());
        assert!(apply_buffered(&zero_cnt, &sig, open, base.len() as u64, &digest).is_err());

        // 5. Unknown opcode (rejected without opening basis)
        assert!(
            apply_buffered(
                &[0x99],
                &sig,
                || {
                    opened = true;
                    open()
                },
                base.len() as u64,
                &digest
            )
            .is_err()
        );
        assert!(!opened);
    }

    #[test]
    fn signature_from_reader_stops_immediately_when_cancelled() {
        struct CountingReader {
            reads: usize,
            cancel: CancellationToken,
        }
        impl Read for CountingReader {
            fn read(&mut self, buf: &mut [u8]) -> io::Result<usize> {
                self.reads += 1;
                buf.fill(0x55);
                if self.reads == 2 {
                    self.cancel.cancel();
                }
                Ok(buf.len())
            }
        }
        let cancel = CancellationToken::new();
        let mut reader = CountingReader {
            reads: 0,
            cancel: cancel.clone(),
        };
        let err = Signature::from_reader(&mut reader, 1024 * 1024, true, &cancel);
        assert!(err.is_err());
        assert_eq!(reader.reads, 2);
    }

    #[tokio::test]
    async fn streaming_round_trip_matches_across_multi_chunk_boundaries() {
        let dir = tempfile::tempdir().unwrap();
        let basis_path = dir.path().join("basis");
        let source_path = dir.path().join("source");
        let dest_path = dir.path().join("dest");

        let base = deterministic_bytes(2 * 1024 * 1024 + 513, 7);
        let mut edited = Vec::with_capacity(base.len() + 1);
        edited.push(0x7f);
        edited.extend_from_slice(&base);
        edited[1024 * 1024..1024 * 1024 + 4096].fill(0x33);

        fs::write(&basis_path, &base).unwrap();
        fs::write(&source_path, &edited).unwrap();
        fs::write(&dest_path, &base).unwrap();

        let mut basis_file = fs::File::open(&basis_path).unwrap();
        let sig = Signature::from_reader(
            &mut basis_file,
            base.len() as u64,
            false,
            &CancellationToken::new(),
        )
        .unwrap();
        let mut raw_sig = Vec::new();
        sig.encode_into(&mut raw_sig);
        let mut slice = raw_sig.as_slice();
        let peer_sig = Signature::decode_from(&mut slice).unwrap();

        let (mut sender_io, mut receiver_io) = tokio::io::duplex(64 * 1024);
        let src_file = fs::File::open(&source_path).unwrap();
        let target_len = edited.len() as u64;
        let dest = crate::node::files::native::Destination::inspect(dest_path.clone())
            .await
            .unwrap();

        let (sent_bytes, applied) = tokio::join!(
            send_stream(src_file, target_len, peer_sig, &mut sender_io),
            apply_stream(
                &mut receiver_io,
                || dest.stage(),
                &sig,
                Some(basis_file),
                target_len,
                true,
            ),
        );
        let sent_bytes = sent_bytes.unwrap();
        let (recv_bytes, _, outcome) = applied.unwrap();
        assert_eq!(sent_bytes, recv_bytes);
        assert!(
            sent_bytes < 64 * 1024,
            "expected compact streaming delta, sent {sent_bytes} bytes"
        );
        let StreamOutcome::Written(stage) = outcome else {
            panic!("expected staged write on modified file");
        };
        stage.finish(None).await.unwrap();
        assert_eq!(fs::read(&dest_path).unwrap(), edited);
    }

    #[tokio::test]
    async fn streaming_round_trip_handles_full_replace_incompressible_multi_chunk() {
        let dir = tempfile::tempdir().unwrap();
        let basis_path = dir.path().join("basis");
        let source_path = dir.path().join("source");
        let dest_path = dir.path().join("dest");

        let base = deterministic_bytes(3 * 1024 * 1024 + 777, 11);
        let replacement = deterministic_bytes(3 * 1024 * 1024 + 999, 29);

        fs::write(&basis_path, &base).unwrap();
        fs::write(&source_path, &replacement).unwrap();
        fs::write(&dest_path, &base).unwrap();

        let mut basis_file = fs::File::open(&basis_path).unwrap();
        let sig = Signature::from_reader(
            &mut basis_file,
            base.len() as u64,
            false,
            &CancellationToken::new(),
        )
        .unwrap();
        let mut raw_sig = Vec::new();
        sig.encode_into(&mut raw_sig);
        let mut slice = raw_sig.as_slice();
        let peer_sig = Signature::decode_from(&mut slice).unwrap();

        let (mut sender_io, mut receiver_io) = tokio::io::duplex(64 * 1024);
        let src_file = fs::File::open(&source_path).unwrap();
        let target_len = replacement.len() as u64;
        let dest = crate::node::files::native::Destination::inspect(dest_path.clone())
            .await
            .unwrap();

        let (sent_bytes, applied) = tokio::join!(
            send_stream(src_file, target_len, peer_sig, &mut sender_io),
            apply_stream(
                &mut receiver_io,
                || dest.stage(),
                &sig,
                Some(basis_file),
                target_len,
                true,
            ),
        );
        let sent_bytes = sent_bytes.unwrap();
        let (recv_bytes, _, outcome) = applied.unwrap();
        assert_eq!(sent_bytes, recv_bytes);
        let StreamOutcome::Written(stage) = outcome else {
            panic!("expected staged write on replacement");
        };
        stage.finish(None).await.unwrap();
        assert_eq!(fs::read(&dest_path).unwrap(), replacement);
    }

    #[tokio::test]
    async fn streaming_lazy_stage_skips_staging_on_identity_and_materializes_on_tail_edit() {
        let dir = tempfile::tempdir().unwrap();
        let basis_path = dir.path().join("basis");
        let source_path = dir.path().join("source");
        let dest_path = dir.path().join("dest");

        let base = deterministic_bytes(2 * 1024 * 1024 + 333, 17);
        fs::write(&basis_path, &base).unwrap();
        fs::write(&source_path, &base).unwrap();
        fs::write(&dest_path, &base).unwrap();

        // Case 1: Identical content with allow_in_place = true skips staging completely.
        let mut basis_file = fs::File::open(&basis_path).unwrap();
        let sig = Signature::from_reader(
            &mut basis_file,
            base.len() as u64,
            true,
            &CancellationToken::new(),
        )
        .unwrap();
        let (mut sender_io, mut receiver_io) = tokio::io::duplex(64 * 1024);
        let src_file = fs::File::open(&source_path).unwrap();
        let (sent, applied) = tokio::join!(
            send_stream(src_file, base.len() as u64, sig.clone(), &mut sender_io),
            apply_stream(
                &mut receiver_io,
                || async {
                    Err::<super::super::Upload, _>(Error::Internal(
                        "Stage must not be opened".into(),
                    ))
                },
                &sig,
                Some(basis_file),
                base.len() as u64,
                true,
            ),
        );
        sent.unwrap();
        let (_, _, outcome) = applied.unwrap();
        assert!(matches!(outcome, StreamOutcome::Unchanged));

        // Case 2: Identical content with allow_in_place = false (hardlink) opens stage.
        let basis_file = fs::File::open(&basis_path).unwrap();
        let dest = crate::node::files::native::Destination::inspect(dest_path.clone())
            .await
            .unwrap();
        let (mut sender_io, mut receiver_io) = tokio::io::duplex(64 * 1024);
        let src_file = fs::File::open(&source_path).unwrap();
        let (sent, applied) = tokio::join!(
            send_stream(src_file, base.len() as u64, sig.clone(), &mut sender_io),
            apply_stream(
                &mut receiver_io,
                || dest.stage(),
                &sig,
                Some(basis_file),
                base.len() as u64,
                false,
            ),
        );
        sent.unwrap();
        let (_, _, outcome) = applied.unwrap();
        let StreamOutcome::Written(stage) = outcome else {
            panic!("expected staged write when allow_in_place is false");
        };
        stage.finish(None).await.unwrap();
        assert_eq!(fs::read(&dest_path).unwrap(), base);

        // Case 3: Matching prefix followed by a tail edit lazily materializes prefix into stage.
        let mut tail_edited = base.clone();
        let tail_start = tail_edited.len() - 1024;
        for b in &mut tail_edited[tail_start..] {
            *b ^= 0x5a;
        }
        fs::write(&source_path, &tail_edited).unwrap();
        let basis_file = fs::File::open(&basis_path).unwrap();
        let dest = crate::node::files::native::Destination::inspect(dest_path.clone())
            .await
            .unwrap();
        let (mut sender_io, mut receiver_io) = tokio::io::duplex(64 * 1024);
        let src_file = fs::File::open(&source_path).unwrap();
        let (sent, applied) = tokio::join!(
            send_stream(
                src_file,
                tail_edited.len() as u64,
                sig.clone(),
                &mut sender_io
            ),
            apply_stream(
                &mut receiver_io,
                || dest.stage(),
                &sig,
                Some(basis_file),
                tail_edited.len() as u64,
                true,
            ),
        );
        sent.unwrap();
        let (_, _, outcome) = applied.unwrap();
        let StreamOutcome::Written(stage) = outcome else {
            panic!("expected staged write on tail edit");
        };
        stage.finish(None).await.unwrap();
        assert_eq!(fs::read(&dest_path).unwrap(), tail_edited);

        // Case 4: Matching prefix followed by reordered full blocks exits identity mode
        // via OP_COPY_BLOCKS, materializing the deferred prefix before copying the moved block.
        let bs = block_size(base.len() as u64).unwrap();
        let full_blocks = base.len() / bs;
        assert!(full_blocks >= 3);
        let mut reordered = base.clone();
        let a_start = (full_blocks - 2) * bs;
        let b_start = (full_blocks - 1) * bs;
        reordered[a_start..b_start].copy_from_slice(&base[b_start..b_start + bs]);
        reordered[b_start..b_start + bs].copy_from_slice(&base[a_start..b_start]);
        fs::write(&source_path, &reordered).unwrap();
        let basis_file = fs::File::open(&basis_path).unwrap();
        let dest = crate::node::files::native::Destination::inspect(dest_path.clone())
            .await
            .unwrap();
        let (mut sender_io, mut receiver_io) = tokio::io::duplex(64 * 1024);
        let src_file = fs::File::open(&source_path).unwrap();
        let (sent, applied) = tokio::join!(
            send_stream(
                src_file,
                reordered.len() as u64,
                sig.clone(),
                &mut sender_io
            ),
            apply_stream(
                &mut receiver_io,
                || dest.stage(),
                &sig,
                Some(basis_file),
                reordered.len() as u64,
                true,
            ),
        );
        sent.unwrap();
        let (_, _, outcome) = applied.unwrap();
        let StreamOutcome::Written(stage) = outcome else {
            panic!("expected staged write on block reorder");
        };
        stage.finish(None).await.unwrap();
        assert_eq!(fs::read(&dest_path).unwrap(), reordered);

        // Case 5: Identity block stream with a mismatched final digest fails closed
        // without opening the lazy stage.
        let basis_file = fs::File::open(&basis_path).unwrap();
        let (ops, mut bad_digest) = encode_slice(&base, sig.clone());
        bad_digest[0] ^= 0xff;
        let (mut sender_io, mut receiver_io) = tokio::io::duplex(64 * 1024);
        let send_bad = async {
            sender_io.write_u32(ops.len() as u32).await.unwrap();
            sender_io.write_u32(ops.len() as u32).await.unwrap();
            sender_io.write_all(&ops).await.unwrap();
            sender_io.write_u32(0).await.unwrap();
            sender_io.write_all(&bad_digest).await.unwrap();
        };
        let ((), applied) = tokio::join!(
            send_bad,
            apply_stream(
                &mut receiver_io,
                || async {
                    Err::<super::super::Upload, _>(Error::Internal(
                        "Stage must not be opened".into(),
                    ))
                },
                &sig,
                Some(basis_file),
                base.len() as u64,
                true,
            ),
        );
        assert!(
            matches!(applied, Err(Error::BadRequest(msg)) if msg.contains("digest mismatch")),
            "expected digest mismatch on identity stream"
        );
    }

    #[tokio::test]
    async fn signature_frame_round_trip_and_failure_propagation() {
        let data = deterministic_bytes(256 * 1024, 5);
        let sig = Signature::from_reader(
            &mut Cursor::new(data.as_slice()),
            data.len() as u64,
            true,
            &CancellationToken::new(),
        )
        .unwrap();
        let mut raw = Vec::new();
        sig.encode_into(&mut raw);

        // Include both incompressible (unique block hashes) and compressible
        // (repeated block hashes) signatures to exercise both wire paths and
        // confirm both codecs are initialized and reused across frames.
        let repeated = vec![b'r'; 256 * 1024];
        let rep_sig = Signature::from_reader(
            &mut Cursor::new(repeated.as_slice()),
            repeated.len() as u64,
            true,
            &CancellationToken::new(),
        )
        .unwrap();
        let mut rep_raw = Vec::new();
        rep_sig.encode_into(&mut rep_raw);

        let mut encoder = SignatureEncoder::default();
        let mut decompressor = None;
        for payload in [&raw, &rep_raw, &rep_raw] {
            let (mut writer, mut reader) = tokio::io::duplex(64 * 1024);
            let (w_res, r_res) = tokio::join!(
                write_signature_frame(&mut writer, payload.clone(), &mut encoder),
                read_signature_frame(&mut reader, &mut decompressor),
            );
            w_res.unwrap();
            assert_eq!(r_res.unwrap(), *payload);
        }
        assert!(encoder.compressor.is_some());
        assert!(decompressor.is_some());

        // Standard Receipt::Failure JSON frame propagates cleanly through read_signature_frame.
        let (mut writer, mut reader) = tokio::io::duplex(4096);
        let err = Error::PreconditionFailed(crate::node::files::Conflict::VersionMismatch);
        let receipt = Receipt::Failure {
            failed: err.details().1.into(),
        };
        let (w_res, r_res) = tokio::join!(
            frame::write_json(&mut writer, &receipt),
            read_signature_frame(&mut reader, &mut decompressor),
        );
        w_res.unwrap();
        assert!(matches!(
            r_res,
            Err(TransferError::Rejected(msg)) if msg.contains("version_mismatch")
        ));

        // Malformed failure payload (missing code/message strings) must be rejected cleanly.
        let (mut writer, mut reader) = tokio::io::duplex(4096);
        let bad_receipt = Receipt::Failure {
            failed: serde_json::json!({"code": "only_code"}),
        };
        let (w_res, r_res) = tokio::join!(
            frame::write_json(&mut writer, &bad_receipt),
            read_signature_frame(&mut reader, &mut decompressor),
        );
        w_res.unwrap();
        assert!(matches!(
            r_res,
            Err(TransferError::Rejected(msg)) if msg.contains("Invalid delta failure frame")
        ));
    }

    #[test]
    fn encode_slice_into_appends_to_reused_buffer() {
        let basis = deterministic_bytes(32 * 1024, 17);
        let mut target = basis.clone();
        target[8192..12288].fill(0x5A);

        let sig = Signature::from_reader(
            &mut Cursor::new(basis.as_slice()),
            basis.len() as u64,
            true,
            &CancellationToken::new(),
        )
        .unwrap();

        let (expected_ops, expected_digest) = encode_slice(&target, sig.clone());
        let mut shared = Vec::with_capacity(64 * 1024);
        shared.extend_from_slice(b"hdr!");
        let cap_before = shared.capacity();
        let digest = encode_slice_into(&target, sig, &mut shared);

        assert_eq!(digest, expected_digest);
        assert_eq!(&shared[..4], b"hdr!");
        assert_eq!(&shared[4..], expected_ops.as_slice());
        assert_eq!(shared.capacity(), cap_before);
    }

    #[test]
    fn rolling_hash_compute_matches_scalar_across_lengths() {
        let check = |slice: &[u8]| {
            let fast = RollingHash::compute(slice);
            let scalar = RollingHash::compute_scalar(slice);
            assert_eq!(
                (fast.s1, fast.s2, fast.len),
                (scalar.s1, scalar.s2, scalar.len),
                "length {}, alignment {}",
                slice.len(),
                slice.as_ptr().align_offset(16)
            );
        };
        let data = deterministic_bytes(MAX_NORMAL_BLOCK_SIZE + 16, 99);
        for len in 0..=4123 {
            check(&data[..len]);
        }
        for offset in 0..16 {
            for len in [0, 1, 15, 16, 17, 31, 32, 33, 4097, MAX_NORMAL_BLOCK_SIZE] {
                check(&data[offset..offset + len]);
            }
        }
        check(&vec![255; MAX_BLOCK_SIZE]);
    }

    #[test]
    fn strong_hash_matches_official_xxh64_test_vectors() {
        let mut sanity = [0u8; 101];
        const PRIME32_1: u32 = 2_654_435_761;
        let mut byte_gen = PRIME32_1;
        for slot in &mut sanity {
            *slot = (byte_gen >> 24) as u8;
            byte_gen = byte_gen.wrapping_mul(PRIME32_1);
        }
        assert_eq!(
            strong_hash(&sanity[..0]),
            0xef46_db37_51d8_e999u64.to_be_bytes()
        );
        assert_eq!(
            strong_hash(&sanity[..1]),
            0x4fce_394c_c889_52d8u64.to_be_bytes()
        );
        assert_eq!(
            strong_hash(&sanity[..4]),
            0x33df_87d2_228d_d19cu64.to_be_bytes()
        );
        assert_eq!(
            strong_hash(&sanity[..14]),
            0x0f90_9c9c_182c_230cu64.to_be_bytes()
        );
        assert_eq!(
            strong_hash(&sanity[..101]),
            0x6fc1_9f6e_2d4b_183bu64.to_be_bytes()
        );
        assert_eq!(strong_hash(b"abc"), 0x44bc_2cf5_ad77_0999u64.to_be_bytes());
    }

    #[test]
    fn signature_from_slice_matches_from_reader_across_sizes_and_cancellation() {
        let active = CancellationToken::new();
        for size in [0usize, 1, 4095, 4096, 4097, 65_535, 65_536, 100_000] {
            let data = deterministic_bytes(size, (size as u8).wrapping_add(13));
            for include_whole_digest in [false, true] {
                let from_reader = Signature::from_reader(
                    &mut Cursor::new(data.as_slice()),
                    size as u64,
                    include_whole_digest,
                    &active,
                )
                .unwrap();
                let from_slice =
                    Signature::from_slice(&data, include_whole_digest, &active).unwrap();
                let mut enc_reader = Vec::new();
                let mut enc_slice = Vec::new();
                from_reader.encode_into(&mut enc_reader);
                from_slice.encode_into(&mut enc_slice);
                assert_eq!(
                    enc_slice, enc_reader,
                    "encoding mismatch for size={size}, digest={include_whole_digest}"
                );
            }
        }
        let cancelled = CancellationToken::new();
        cancelled.cancel();
        let data = deterministic_bytes(8192, 7);
        assert!(matches!(
            Signature::from_slice(&data, true, &cancelled),
            Err(Error::PermissionDenied)
        ));
    }

    #[test]
    fn apply_buffered_from_slice_matches_file_and_enforces_bounds() {
        let basis = deterministic_bytes(32 * 1024 + 333, 21);
        let mut target = basis.clone();
        target[0] ^= 0xff;
        target[12_000..12_500].fill(0x42);
        target.extend_from_slice(b"tail-extra");

        let sig = Signature::from_slice(&basis, false, &CancellationToken::new()).unwrap();
        let (ops, digest) = encode_slice(&target, sig.clone());

        let mut out_slice = Vec::new();
        apply_buffered_from_slice_into(
            &ops,
            &sig,
            &basis,
            target.len() as u64,
            &digest,
            &mut out_slice,
        )
        .unwrap();
        assert_eq!(out_slice, target);

        // Truncated basis slice must fail closed with out-of-bounds error.
        let mut bad_out = Vec::new();
        assert!(matches!(
            apply_buffered_from_slice_into(
                &ops,
                &sig,
                &basis[..1024],
                target.len() as u64,
                &digest,
                &mut bad_out,
            ),
            Err(Error::BadRequest(msg)) if msg.contains("out of bounds")
        ));

        // Mismatched digest fails closed.
        let mut bad_digest = digest;
        bad_digest[0] ^= 1;
        bad_out.clear();
        assert!(matches!(
            apply_buffered_from_slice_into(
                &ops,
                &sig,
                &basis,
                target.len() as u64,
                &bad_digest,
                &mut bad_out,
            ),
            Err(Error::BadRequest(msg)) if msg.contains("digest mismatch")
        ));
    }

    #[tokio::test]
    async fn read_signature_frame_or_receipt_discriminates_signature_committed_and_failure() {
        let mut encoder = SignatureEncoder::default();
        let mut decompressor = None;

        // Signature frame (first byte 0x00)
        let sig = Signature::from_slice(
            &deterministic_bytes(16 * 1024, 3),
            true,
            &CancellationToken::new(),
        )
        .unwrap();
        let mut raw = Vec::new();
        sig.encode_into(&mut raw);
        let (mut writer, mut reader) = tokio::io::duplex(64 * 1024);
        let (w_res, r_res) = tokio::join!(
            write_signature_frame(&mut writer, raw.clone(), &mut encoder),
            read_signature_frame_or_receipt(&mut reader, &mut decompressor),
        );
        w_res.unwrap();
        assert!(matches!(r_res, Ok(SignatureOrReceipt::Signature(bytes)) if bytes == raw));

        // Committed receipt (first byte b'"')
        let (mut writer, mut reader) = tokio::io::duplex(4096);
        let (w_res, r_res) = tokio::join!(
            frame::write_json(&mut writer, &super::super::stream::COMMITTED),
            read_signature_frame_or_receipt(&mut reader, &mut decompressor),
        );
        w_res.unwrap();
        assert!(matches!(r_res, Ok(SignatureOrReceipt::Committed)));

        // Non-prefetch read_signature_frame must reject Committed.
        let (mut writer, mut reader) = tokio::io::duplex(4096);
        let (w_res, r_res) = tokio::join!(
            frame::write_json(&mut writer, &super::super::stream::COMMITTED),
            read_signature_frame(&mut reader, &mut decompressor),
        );
        w_res.unwrap();
        assert!(matches!(
            r_res,
            Err(TransferError::Rejected(msg)) if msg.contains("Unexpected commit receipt")
        ));

        // Malformed status string (first byte b'"' but not "committed") fails closed.
        let (mut writer, mut reader) = tokio::io::duplex(4096);
        let (w_res, r_res) = tokio::join!(
            frame::write_json(&mut writer, &"other"),
            read_signature_frame_or_receipt(&mut reader, &mut decompressor),
        );
        w_res.unwrap();
        assert!(matches!(
            r_res,
            Err(TransferError::Rejected(msg)) if msg.contains("Invalid delta receipt frame")
        ));

        // Only a validated peer failure is an explicit rejection.
        let (mut writer, mut reader) = tokio::io::duplex(4096);
        let err = Error::PreconditionFailed(crate::node::files::Conflict::VersionMismatch);
        let receipt = Receipt::Failure {
            failed: err.details().1.into(),
        };
        let (w_res, r_res) = tokio::join!(
            frame::write_json(&mut writer, &receipt),
            read_signature_frame_or_receipt(&mut reader, &mut decompressor),
        );
        w_res.unwrap();
        assert!(matches!(
            r_res,
            Ok(SignatureOrReceipt::Failure(msg)) if msg.contains("version_mismatch")
        ));
    }

    #[test]
    fn from_slice_matches_from_reader_across_super_chunk_boundaries() {
        let cancelled = CancellationToken::new();
        for len in [
            0usize,
            100,
            4095,
            4096,
            65_536,
            65_537,
            131_072 + 13,
            1_200_000,
        ] {
            let data = deterministic_bytes(len, (len % 97) as u8 + 1);
            for include_whole_digest in [false, true] {
                let from_slice =
                    Signature::from_slice(&data, include_whole_digest, &cancelled).unwrap();
                let mut cursor = io::Cursor::new(&data);
                let from_reader = Signature::from_reader(
                    &mut cursor,
                    len as u64,
                    include_whole_digest,
                    &cancelled,
                )
                .unwrap();
                let mut raw_slice = Vec::new();
                let mut raw_reader = Vec::new();
                from_slice.encode_into(&mut raw_slice);
                from_reader.encode_into(&mut raw_reader);
                assert_eq!(
                    raw_slice, raw_reader,
                    "len={len} include_whole_digest={include_whole_digest}"
                );
            }
        }
    }

    #[cfg(not(target_os = "android"))]
    #[test]
    fn in_place_delta_detection_and_application() {
        let cancelled = CancellationToken::new();
        let basis = deterministic_bytes(150 * 1024, 17);
        let sig = Signature::from_slice(&basis, true, &cancelled).unwrap();

        // In-place 2-byte edit keeps all copied blocks at identical offsets.
        let mut edited = basis.clone();
        edited[0] ^= 0x55;
        edited[75 * 1024] ^= 0xAA;
        let (ops, digest) = encode_slice(&edited, sig.clone());
        assert!(is_in_place_delta(&ops, &sig, edited.len()));
        let mut buf = basis.clone();
        apply_in_place_slice(&ops, &sig, &mut buf, &digest).unwrap();
        assert_eq!(buf, edited);

        // Digest mismatch fails cleanly.
        let mut bad_digest = digest;
        bad_digest[0] ^= 1;
        let mut buf = basis.clone();
        assert!(matches!(
            apply_in_place_slice(&ops, &sig, &mut buf, &bad_digest),
            Err(Error::BadRequest("Reconstructed file digest mismatch"))
        ));

        // Shifted insertion is rejected by is_in_place_delta so caller uses out_slab.
        let mut shifted = Vec::with_capacity(basis.len() + 7);
        shifted.extend_from_slice(b"prefix!");
        shifted.extend_from_slice(&basis);
        let (shifted_ops, _) = encode_slice(&shifted, sig.clone());
        assert!(!is_in_place_delta(&shifted_ops, &sig, shifted.len()));

        // Malformed or truncated op streams return false instead of panicking.
        assert!(!is_in_place_delta(
            &ops[..ops.len() - 1],
            &sig,
            edited.len()
        ));
        assert!(!is_in_place_delta(&[0xFF], &sig, edited.len()));
        assert!(!is_in_place_delta(&ops, &sig, edited.len() + 1));
    }

    #[test]
    fn rolling_hash_simd_matches_scalar_across_lengths_and_alignments() {
        let data = deterministic_bytes(4200, 42);
        for offset in 0..33 {
            for len in [
                0usize, 1, 15, 16, 17, 31, 32, 33, 63, 64, 65, 127, 128, 1024, 2048, 4096,
            ] {
                let slice = &data[offset..offset + len];
                let scalar = RollingHash::compute_scalar(slice).value();
                assert_eq!(
                    RollingHash::compute(slice).value(),
                    scalar,
                    "compute mismatch at offset={offset} len={len}"
                );
                #[cfg(target_arch = "x86_64")]
                {
                    let sse2 = unsafe { RollingHash::compute_sse2(slice) }.value();
                    assert_eq!(sse2, scalar, "sse2 mismatch at offset={offset} len={len}");
                    if std::arch::is_x86_feature_detected!("avx2") {
                        let avx2 = unsafe { RollingHash::compute_avx2(slice) }.value();
                        assert_eq!(avx2, scalar, "avx2 mismatch at offset={offset} len={len}");
                    }
                }
            }
        }
    }

    #[cfg(not(target_os = "android"))]
    #[test]
    fn identity_delta_detection_accepts_full_copy_and_rejects_edits_or_malformed() {
        let cancelled = CancellationToken::new();
        let basis = deterministic_bytes(130 * 1024 + 37, 29);
        let sig = Signature::from_slice(&basis, false, &cancelled).unwrap();

        let (identity_ops, _) = encode_slice(&basis, sig.clone());
        assert!(is_identity_delta(&identity_ops, &sig, basis.len()));
        assert!(!is_identity_delta(&identity_ops, &sig, basis.len() - 1));
        assert!(!is_identity_delta(&identity_ops, &sig, 0));

        // Any literal edit is not an identity delta.
        let mut edited = basis.clone();
        edited[1234] ^= 1;
        let (edited_ops, _) = encode_slice(&edited, sig.clone());
        assert!(!is_identity_delta(&edited_ops, &sig, edited.len()));

        // Malformed or truncated streams fail closed.
        assert!(!is_identity_delta(
            &identity_ops[..identity_ops.len() - 1],
            &sig,
            basis.len()
        ));
        assert!(!is_identity_delta(&[0xFF], &sig, basis.len()));
    }

    #[tokio::test]
    async fn signature_encoder_backs_off_incompressible_and_compresses_repetitive() {
        let mut encoder = SignatureEncoder::default();
        let mut decompressor = None;
        let incompressible = deterministic_bytes(16 * 1024, 91);

        // Send enough incompressible frames to trigger probe backoff; each round-trips raw.
        for _ in 0..5 {
            let (mut writer, mut reader) = tokio::io::duplex(32 * 1024);
            let (w_res, r_res) = tokio::join!(
                write_signature_frame(&mut writer, incompressible.clone(), &mut encoder),
                read_signature_frame(&mut reader, &mut decompressor),
            );
            w_res.unwrap();
            assert_eq!(r_res.unwrap(), incompressible);
        }

        // Fresh encoder compresses both inline (<= 4 KiB) and spawn_blocking (> 4 KiB) repetitive frames.
        let mut fresh = SignatureEncoder::default();
        for len in [2 * 1024, 16 * 1024] {
            let repetitive = vec![0u8; len];
            let (mut writer, mut reader) = tokio::io::duplex(32 * 1024);
            let (w_res, wire_and_decoded) = tokio::join!(
                write_signature_frame(&mut writer, repetitive.clone(), &mut fresh),
                async {
                    let body = frame::read_bytes(&mut reader, 4 + MAX_SIG_FRAME)
                        .await
                        .unwrap();
                    let wire_len = body.len() - 4;
                    let mut cursor = std::io::Cursor::new(
                        [&(body.len() as u32).to_be_bytes()[..], &body].concat(),
                    );
                    let decoded = read_signature_frame(&mut cursor, &mut decompressor)
                        .await
                        .unwrap();
                    (wire_len, decoded)
                }
            );
            w_res.unwrap();
            assert!(wire_and_decoded.0 < repetitive.len());
            assert_eq!(wire_and_decoded.1, repetitive);
        }
    }
}
