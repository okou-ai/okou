//! Pure-Rust, zero-`unsafe`, fail-closed read-only ext4 image reader.
//!
//! Designed specifically for offline inspection of inactive, frozen/unmounted
//! Guest Home ext4 images without kernel `mount -o loop` or C `libext2fs`.
//! Never reads unallocated blocks, deleted directory entries (`inode == 0`), or
//! deleted inodes (`i_links_count == 0 || i_dtime != 0`), and fails closed if
//! the JBD2 journal has uncheckpointed transactions (`s_start != 0`).

use std::collections::{BTreeMap, HashSet};
use std::ffi::OsString;
use std::fs::File;
use std::io;
use std::os::unix::ffi::OsStringExt;
use std::os::unix::fs::FileExt;
use std::path::{Path, PathBuf};

use super::HomeArchiveError;
use super::sparse::SparseSegment;

const SUPERBLOCK_OFFSET: u64 = 1024;
const SUPERBLOCK_LEN: usize = 1024;
const EXT4_SUPER_MAGIC: u16 = 0xEF53;
const EXT4_ROOT_INO: u32 = 2;

// Feature flags (`s_feature_compat`, `s_feature_incompat`, `s_feature_ro_compat`)
const COMPAT_HAS_JOURNAL: u32 = 0x0004;

const INCOMPAT_FILETYPE: u32 = 0x0002;
const INCOMPAT_RECOVER: u32 = 0x0004;
const INCOMPAT_EXTENTS: u32 = 0x0040;
const INCOMPAT_64BIT: u32 = 0x0080;
const INCOMPAT_FLEX_BG: u32 = 0x0200;
const INCOMPAT_CSUM_SEED: u32 = 0x2000;
const INCOMPAT_LARGEDIR: u32 = 0x4000;
const INCOMPAT_DIRDATA: u32 = 0x1000;
const SUPPORTED_INCOMPAT_MASK: u32 = INCOMPAT_FILETYPE
    | INCOMPAT_RECOVER
    | INCOMPAT_EXTENTS
    | INCOMPAT_64BIT
    | INCOMPAT_FLEX_BG
    | INCOMPAT_CSUM_SEED
    | INCOMPAT_LARGEDIR
    | INCOMPAT_DIRDATA;

const RO_COMPAT_METADATA_CSUM: u32 = 0x0400;

// Inode mode & flags
const S_IFMT: u16 = 0o170000;
const S_IFDIR: u16 = 0o040000;
const S_IFREG: u16 = 0o100000;
const S_IFLNK: u16 = 0o120000;

const EXT4_EXTENTS_FL: u32 = 0x0008_0000;
const EXT4_INLINE_DATA_FL: u32 = 0x1000_0000;
const EXT4_ENCRYPT_FL: u32 = 0x0000_0800;

const EXT4_EXT_MAGIC: u16 = 0xF30A;
const EXT4_EXT_UNINIT_THRESHOLD: u16 = 32_768;
const MAX_EXTENT_TREE_DEPTH: u16 = 5;

const EXT4_FT_DIR_CSUM_TAIL: u8 = 0xDE;

const JBD2_MAGIC_NUMBER: u32 = 0xC03B_3998;
const JBD2_SUPERBLOCK_V1: u32 = 3;
const JBD2_SUPERBLOCK_V2: u32 = 4;

const MAX_DIR_DEPTH: usize = 128;
const MAX_DIR_BYTES: u64 = 64 * 1024 * 1024;
const MAX_EXT4_ENTRIES: usize = 250_000;
const MAX_SYMLINK_LEN: u64 = 4096;
const MAX_EXTENTS_PER_FILE: usize = 262_144;

/// One physical contiguous block run backing a logical byte slice of a regular file.
#[derive(Clone, Copy, Debug, PartialEq, Eq)]
pub(crate) struct PhysicalExtent {
    /// Logical byte offset inside the file.
    pub(crate) logical_offset: u64,
    /// Physical byte offset inside the ext4 image file.
    pub(crate) physical_offset: u64,
    /// Byte length of this initialized data run (already clamped to file size).
    pub(crate) len: u64,
}

/// Decoded live inode metadata from an ext4 image.
#[derive(Clone, Debug)]
pub(crate) struct Ext4Inode {
    pub(crate) ino: u32,
    pub(crate) mode: u16,
    pub(crate) uid: u32,
    pub(crate) gid: u32,
    pub(crate) size: u64,
    pub(crate) links_count: u16,
    pub(crate) mtime_secs: i64,
    pub(crate) mtime_nanos: u32,
    pub(crate) flags: u32,
    pub(crate) blocks_512: u64,
    pub(crate) file_acl: u64,
    pub(crate) block_area: [u8; 60],
}

impl Ext4Inode {
    pub(crate) fn file_type(&self) -> u16 {
        self.mode & S_IFMT
    }

    pub(crate) fn is_dir(&self) -> bool {
        self.file_type() == S_IFDIR
    }

    pub(crate) fn is_reg(&self) -> bool {
        self.file_type() == S_IFREG
    }

    pub(crate) fn perm_bits(&self) -> u32 {
        u32::from(self.mode & 0o7777)
    }
}

/// Live entry discovered by walking an ext4 image from root inode `2`.
#[derive(Clone, Debug)]
pub(crate) struct Ext4LiveEntry {
    pub(crate) relative_path: PathBuf,
    pub(crate) ino: u32,
    pub(crate) kind: Ext4LiveKind,
    pub(crate) mode: u32,
    pub(crate) uid: u32,
    pub(crate) gid: u32,
    pub(crate) mtime_secs: i64,
    pub(crate) mtime_nanos: u32,
}

#[derive(Clone, Debug)]
pub(crate) enum Ext4LiveKind {
    Directory,
    Regular {
        size: u64,
        extents: Vec<PhysicalExtent>,
        is_sparse: bool,
    },
    Symlink {
        target: OsString,
    },
    Hardlink {
        target_relative_path: PathBuf,
    },
}

struct Ext4WalkState {
    visited_dirs: HashSet<u32>,
    seen_reg_inodes: BTreeMap<u32, PathBuf>,
    entries: Vec<Ext4LiveEntry>,
}

/// Validated read-only handle over an inactive ext4 image file.
pub(crate) struct Ext4Image {
    file: File,
    image_len: u64,
    block_size: u64,
    total_blocks: u64,
    inodes_count: u32,
    inodes_per_group: u32,
    inode_size: u16,
    group_inode_tables: Vec<u64>,
    feature_incompat: u32,
}

impl Ext4Image {
    /// Open and validate an ext4 image read-only, enforcing superblock checksum and clean journal.
    pub(crate) fn open(file: File) -> Result<Self, HomeArchiveError> {
        let meta = file
            .metadata()
            .map_err(|error| HomeArchiveError::Io(format!("stat ext4 image: {error}")))?;
        if !meta.is_file() {
            return Err(HomeArchiveError::CorruptExt4(
                "ext4 source is not a regular file".into(),
            ));
        }
        let image_len = meta.len();
        if image_len < SUPERBLOCK_OFFSET + SUPERBLOCK_LEN as u64 {
            return Err(HomeArchiveError::CorruptExt4(
                "ext4 image smaller than superblock".into(),
            ));
        }

        let mut sb = [0u8; SUPERBLOCK_LEN];
        read_exact_at(&file, &mut sb, SUPERBLOCK_OFFSET)?;

        let magic = le_u16(&sb, 0x38)?;
        if magic != EXT4_SUPER_MAGIC {
            return Err(HomeArchiveError::CorruptExt4(format!(
                "invalid ext4 superblock magic {magic:#06x}"
            )));
        }

        let inodes_count = le_u32(&sb, 0x00)?;
        let blocks_count_lo = le_u32(&sb, 0x04)?;
        let first_data_block = le_u32(&sb, 0x14)?;
        let log_block_size = le_u32(&sb, 0x18)?;
        if log_block_size > 6 {
            return Err(HomeArchiveError::CorruptExt4(format!(
                "unsupported ext4 log block size {log_block_size}"
            )));
        }
        let block_size = 1024u64 << log_block_size;
        let blocks_per_group = le_u32(&sb, 0x20)?;
        let inodes_per_group = le_u32(&sb, 0x28)?;
        let rev_level = le_u32(&sb, 0x4C)?;
        let inode_size = if rev_level == 0 {
            128
        } else {
            le_u16(&sb, 0x58)?
        };
        let s_state = le_u16(&sb, 0x3A)?;
        if s_state & 0x0002 != 0 {
            return Err(HomeArchiveError::CorruptExt4(
                "ext4 superblock marks filesystem with errors (EXT4_ERROR_FS)".into(),
            ));
        }

        let feature_compat = le_u32(&sb, 0x5C)?;
        let feature_incompat = le_u32(&sb, 0x60)?;
        let feature_ro_compat = le_u32(&sb, 0x64)?;
        let journal_inum = le_u32(&sb, 0xE0)?;
        let desc_size_raw = le_u16(&sb, 0xFE)?;

        if feature_incompat & INCOMPAT_RECOVER != 0 {
            return Err(HomeArchiveError::DirtyExt4Journal(
                "ext4 superblock has INCOMPAT_RECOVER set (needs journal recovery)".into(),
            ));
        }
        if feature_incompat & INCOMPAT_FILETYPE == 0 {
            return Err(HomeArchiveError::CorruptExt4(
                "ext4 image missing required INCOMPAT_FILETYPE feature".into(),
            ));
        }
        let unsupported_incompat = feature_incompat & !SUPPORTED_INCOMPAT_MASK;
        if unsupported_incompat != 0 {
            return Err(HomeArchiveError::CorruptExt4(format!(
                "unsupported ext4 incompat feature flags {unsupported_incompat:#010x}"
            )));
        }

        if feature_ro_compat & RO_COMPAT_METADATA_CSUM != 0 {
            let stored = le_u32(&sb, 0x3FC)?;
            let prefix = sb
                .get(..0x3FC)
                .ok_or_else(|| HomeArchiveError::Internal("superblock checksum slice".into()))?;
            let computed = crc32c_raw(0xFFFF_FFFF, prefix);
            if stored != computed {
                return Err(HomeArchiveError::CorruptExt4(
                    "ext4 superblock CRC32C checksum mismatch".into(),
                ));
            }
        }

        let is_64bit = feature_incompat & INCOMPAT_64BIT != 0;
        let blocks_count_hi = if is_64bit { le_u32(&sb, 0x150)? } else { 0 };
        let total_blocks = u64::from(blocks_count_lo) | (u64::from(blocks_count_hi) << 32);

        let desc_size = if is_64bit && desc_size_raw >= 64 {
            usize::from(desc_size_raw)
        } else if !is_64bit && (desc_size_raw == 0 || desc_size_raw == 32) {
            32
        } else {
            return Err(HomeArchiveError::CorruptExt4(format!(
                "invalid ext4 group descriptor size {desc_size_raw}"
            )));
        };

        if inodes_count < EXT4_ROOT_INO
            || total_blocks == 0
            || blocks_per_group == 0
            || inodes_per_group == 0
            || inode_size < 128
            || !inode_size.is_power_of_two()
            || u64::from(inode_size) > block_size
        {
            return Err(HomeArchiveError::CorruptExt4(
                "invalid ext4 geometry parameters".into(),
            ));
        }

        let expected_fs_bytes = total_blocks
            .checked_mul(block_size)
            .ok_or_else(|| HomeArchiveError::CorruptExt4("ext4 block count overflow".into()))?;
        if expected_fs_bytes > image_len {
            return Err(HomeArchiveError::CorruptExt4(
                "ext4 superblock exceeds backing image length".into(),
            ));
        }

        let usable_blocks = total_blocks
            .checked_sub(u64::from(first_data_block))
            .ok_or_else(|| {
                HomeArchiveError::CorruptExt4("ext4 first_data_block out of range".into())
            })?;
        let group_count_u64 = usable_blocks.div_ceil(u64::from(blocks_per_group));
        let group_count = usize::try_from(group_count_u64)
            .ok()
            .filter(|&count| count > 0 && count <= 1_048_576)
            .ok_or_else(|| {
                HomeArchiveError::CorruptExt4("invalid ext4 block group count".into())
            })?;

        // Read block group descriptor table starting at the block immediately after superblock.
        let gdt_start_block = if block_size == 1024 { 2u64 } else { 1u64 };
        let gdt_byte_offset = gdt_start_block
            .checked_mul(block_size)
            .ok_or_else(|| HomeArchiveError::CorruptExt4("ext4 GDT offset overflow".into()))?;
        let gdt_len = group_count
            .checked_mul(desc_size)
            .ok_or_else(|| HomeArchiveError::CorruptExt4("ext4 GDT size overflow".into()))?;
        if gdt_byte_offset
            .checked_add(gdt_len as u64)
            .is_none_or(|end| end > image_len)
        {
            return Err(HomeArchiveError::CorruptExt4(
                "ext4 group descriptor table exceeds image".into(),
            ));
        }
        let mut gdt = vec![0u8; gdt_len];
        read_exact_at(&file, &mut gdt, gdt_byte_offset)?;

        let inode_table_blocks =
            (u64::from(inodes_per_group) * u64::from(inode_size)).div_ceil(block_size);
        let mut group_inode_tables = Vec::with_capacity(group_count);
        for group_idx in 0..group_count {
            let base = group_idx * desc_size;
            let lo = le_u32(&gdt, base + 8)?;
            let hi = if desc_size >= 64 {
                le_u32(&gdt, base + 40)?
            } else {
                0
            };
            let table_block = u64::from(lo) | (u64::from(hi) << 32);
            if table_block == 0
                || table_block
                    .checked_add(inode_table_blocks)
                    .is_none_or(|end| end > total_blocks)
            {
                return Err(HomeArchiveError::CorruptExt4(format!(
                    "ext4 inode table block out of range for group {group_idx}"
                )));
            }
            group_inode_tables.push(table_block);
        }

        let image = Self {
            file,
            image_len,
            block_size,
            total_blocks,
            inodes_count,
            inodes_per_group,
            inode_size,
            group_inode_tables,
            feature_incompat,
        };

        // Fail closed on uncheckpointed JBD2 journal transactions.
        if feature_compat & COMPAT_HAS_JOURNAL != 0 {
            if journal_inum == 0 {
                return Err(HomeArchiveError::CorruptExt4(
                    "ext4 has_journal set without a journal inode".into(),
                ));
            }
            image.verify_clean_journal(journal_inum)?;
        }

        Ok(image)
    }

    /// Logical byte length of the backing ext4 image file.
    #[must_use]
    pub(crate) fn image_len(&self) -> u64 {
        self.image_len
    }

    /// Read exact bytes from a physical byte offset inside the ext4 image.
    pub(crate) fn read_exact_at(
        &self,
        buf: &mut [u8],
        offset: u64,
    ) -> Result<(), HomeArchiveError> {
        if offset
            .checked_add(buf.len() as u64)
            .is_none_or(|end| end > self.image_len)
        {
            return Err(HomeArchiveError::CorruptExt4(
                "ext4 read beyond image length".into(),
            ));
        }
        read_exact_at(&self.file, buf, offset)
    }

    fn verify_clean_journal(&self, journal_inum: u32) -> Result<(), HomeArchiveError> {
        let inode = self.read_inode(journal_inum)?;
        if !inode.is_reg() || inode.size < self.block_size {
            return Err(HomeArchiveError::CorruptExt4(
                "ext4 journal inode is invalid".into(),
            ));
        }
        let extents = self.read_inode_extents(&inode)?;
        let Some(first) = extents.first() else {
            return Err(HomeArchiveError::CorruptExt4(
                "ext4 journal inode has no backing blocks".into(),
            ));
        };
        if first.logical_offset != 0 || first.len < 64 {
            return Err(HomeArchiveError::CorruptExt4(
                "ext4 journal superblock block 0 is unmapped".into(),
            ));
        }
        let mut jsb = [0u8; 64];
        self.read_exact_at(&mut jsb, first.physical_offset)?;
        let magic = be_u32(&jsb, 0)?;
        let blocktype = be_u32(&jsb, 4)?;
        let s_start = be_u32(&jsb, 32)?;
        if magic != JBD2_MAGIC_NUMBER
            || !matches!(blocktype, JBD2_SUPERBLOCK_V1 | JBD2_SUPERBLOCK_V2)
        {
            return Err(HomeArchiveError::CorruptExt4(format!(
                "invalid JBD2 journal superblock (magic={magic:#010x}, type={blocktype})"
            )));
        }
        if s_start != 0 {
            return Err(HomeArchiveError::DirtyExt4Journal(format!(
                "ext4 JBD2 journal is not cleanly checkpointed (s_start={s_start})"
            )));
        }
        Ok(())
    }

    /// Read and validate one live ext4 inode by 1-based inode number.
    pub(crate) fn read_inode(&self, ino: u32) -> Result<Ext4Inode, HomeArchiveError> {
        if ino == 0 || ino > self.inodes_count {
            return Err(HomeArchiveError::CorruptExt4(format!(
                "ext4 inode number {ino} out of range"
            )));
        }
        let zero_based = ino - 1;
        let group = usize::try_from(zero_based / self.inodes_per_group)
            .map_err(|_| HomeArchiveError::CorruptExt4("inode group index overflow".into()))?;
        let index = u64::from(zero_based % self.inodes_per_group);
        let &table_block = self.group_inode_tables.get(group).ok_or_else(|| {
            HomeArchiveError::CorruptExt4(format!("missing ext4 group descriptor {group}"))
        })?;
        let offset = table_block
            .checked_mul(self.block_size)
            .and_then(|base| base.checked_add(index.checked_mul(u64::from(self.inode_size))?))
            .ok_or_else(|| HomeArchiveError::CorruptExt4("inode byte offset overflow".into()))?;

        let mut raw = vec![0u8; usize::from(self.inode_size)];
        self.read_exact_at(&mut raw, offset)?;

        let mode = le_u16(&raw, 0x00)?;
        let uid_lo = le_u16(&raw, 0x02)?;
        let size_lo = le_u32(&raw, 0x04)?;
        let mtime_lo = le_u32(&raw, 0x10)?;
        let dtime = le_u32(&raw, 0x14)?;
        let gid_lo = le_u16(&raw, 0x18)?;
        let links_count = le_u16(&raw, 0x1A)?;
        let blocks_lo = le_u32(&raw, 0x1C)?;
        let flags = le_u32(&raw, 0x20)?;
        let file_acl_lo = le_u32(&raw, 0x68)?;
        let size_hi = le_u32(&raw, 0x6C)?;
        let blocks_hi = le_u16(&raw, 0x74)?;
        let file_acl_hi = le_u16(&raw, 0x76)?;
        let uid_hi = le_u16(&raw, 0x78)?;
        let gid_hi = le_u16(&raw, 0x7A)?;

        if links_count == 0 || dtime != 0 {
            return Err(HomeArchiveError::CorruptExt4(format!(
                "ext4 directory referenced deleted inode {ino}"
            )));
        }
        if flags & (EXT4_INLINE_DATA_FL | EXT4_ENCRYPT_FL) != 0 {
            return Err(HomeArchiveError::UnsupportedEntry(format!(
                "unsupported ext4 inode flags {flags:#010x} on inode {ino}"
            )));
        }

        let mut block_area = [0u8; 60];
        let src_blocks = raw
            .get(0x28..0x64)
            .ok_or_else(|| HomeArchiveError::Internal("inode i_block slice".into()))?;
        block_area.copy_from_slice(src_blocks);

        let uid = u32::from(uid_lo) | (u32::from(uid_hi) << 16);
        let gid = u32::from(gid_lo) | (u32::from(gid_hi) << 16);

        let file_type = mode & S_IFMT;
        let size = if file_type == S_IFREG
            || (file_type == S_IFDIR && (self.feature_incompat & INCOMPAT_LARGEDIR != 0))
        {
            u64::from(size_lo) | (u64::from(size_hi) << 32)
        } else {
            u64::from(size_lo)
        };

        let (mtime_secs, mtime_nanos) = decode_inode_mtime(&raw, mtime_lo)?;
        let blocks_512 = u64::from(blocks_lo) | (u64::from(blocks_hi) << 32);
        let file_acl = u64::from(file_acl_lo) | (u64::from(file_acl_hi) << 32);

        Ok(Ext4Inode {
            ino,
            mode,
            uid,
            gid,
            size,
            links_count,
            mtime_secs,
            mtime_nanos,
            flags,
            blocks_512,
            file_acl,
            block_area,
        })
    }

    /// Walk all live entries starting from root inode `2`, skipping `excluded_pred` subtrees.
    ///
    /// Entries are returned in deterministic lexicographical path order (parents before children,
    /// primary regular file before any hardlinks targeting it).
    pub(crate) fn walk_live_entries<F>(
        &self,
        mut is_excluded: F,
    ) -> Result<Vec<Ext4LiveEntry>, HomeArchiveError>
    where
        F: FnMut(&std::path::Path) -> bool,
    {
        let root = self.read_inode(EXT4_ROOT_INO)?;
        if !root.is_dir() {
            return Err(HomeArchiveError::CorruptExt4(
                "ext4 root inode 2 is not a directory".into(),
            ));
        }

        let mut state = Ext4WalkState {
            visited_dirs: HashSet::from([EXT4_ROOT_INO]),
            seen_reg_inodes: BTreeMap::new(),
            entries: Vec::new(),
        };

        self.walk_dir(&root, Path::new(""), 0, &mut state, &mut is_excluded)?;

        Ok(state.entries)
    }

    fn walk_dir<F>(
        &self,
        dir_inode: &Ext4Inode,
        dir_rel: &Path,
        depth: usize,
        state: &mut Ext4WalkState,
        is_excluded: &mut F,
    ) -> Result<(), HomeArchiveError>
    where
        F: FnMut(&std::path::Path) -> bool,
    {
        if depth > MAX_DIR_DEPTH {
            return Err(HomeArchiveError::CorruptExt4(
                "ext4 directory nesting exceeds limit".into(),
            ));
        }
        let mut children = self.read_dir_entries(dir_inode)?;
        children.sort_by(|left, right| left.0.cmp(&right.0));

        // Reject duplicate filenames inside the same directory.
        for pair in children.windows(2) {
            if let [a, b] = pair
                && a.0 == b.0
            {
                return Err(HomeArchiveError::CorruptExt4(
                    "duplicate directory entry in ext4 directory".into(),
                ));
            }
        }

        for (name_bytes, child_ino) in children {
            if name_bytes == b"." || name_bytes == b".." {
                continue;
            }
            if name_bytes.is_empty() || name_bytes.contains(&b'/') || name_bytes.contains(&0) {
                return Err(HomeArchiveError::CorruptExt4(
                    "invalid filename in ext4 directory entry".into(),
                ));
            }
            let name = OsString::from_vec(name_bytes);
            let child_rel = if dir_rel.as_os_str().is_empty() {
                PathBuf::from(&name)
            } else {
                dir_rel.join(&name)
            };

            if is_excluded(&child_rel) {
                continue;
            }

            if state.entries.len() >= MAX_EXT4_ENTRIES {
                return Err(HomeArchiveError::CorruptExt4(
                    "ext4 entry count exceeds limit".into(),
                ));
            }

            let inode = self.read_inode(child_ino)?;
            match inode.file_type() {
                S_IFDIR => {
                    if !state.visited_dirs.insert(child_ino) {
                        return Err(HomeArchiveError::CorruptExt4(format!(
                            "ext4 directory cycle detected at inode {child_ino}"
                        )));
                    }
                    state.entries.push(Ext4LiveEntry {
                        relative_path: child_rel.clone(),
                        ino: child_ino,
                        kind: Ext4LiveKind::Directory,
                        mode: inode.perm_bits(),
                        uid: inode.uid,
                        gid: inode.gid,
                        mtime_secs: inode.mtime_secs,
                        mtime_nanos: inode.mtime_nanos,
                    });
                    self.walk_dir(&inode, &child_rel, depth + 1, state, is_excluded)?;
                }
                S_IFREG => {
                    if let Some(first_path) = state.seen_reg_inodes.get(&child_ino) {
                        state.entries.push(Ext4LiveEntry {
                            relative_path: child_rel,
                            ino: child_ino,
                            kind: Ext4LiveKind::Hardlink {
                                target_relative_path: first_path.clone(),
                            },
                            mode: inode.perm_bits(),
                            uid: inode.uid,
                            gid: inode.gid,
                            mtime_secs: inode.mtime_secs,
                            mtime_nanos: inode.mtime_nanos,
                        });
                    } else {
                        let extents = self.read_inode_extents(&inode)?;
                        let is_sparse = is_extents_sparse(inode.size, &extents);
                        state.seen_reg_inodes.insert(child_ino, child_rel.clone());
                        state.entries.push(Ext4LiveEntry {
                            relative_path: child_rel,
                            ino: child_ino,
                            kind: Ext4LiveKind::Regular {
                                size: inode.size,
                                extents,
                                is_sparse,
                            },
                            mode: inode.perm_bits(),
                            uid: inode.uid,
                            gid: inode.gid,
                            mtime_secs: inode.mtime_secs,
                            mtime_nanos: inode.mtime_nanos,
                        });
                    }
                }
                S_IFLNK => {
                    let target = self.read_symlink_target(&inode)?;
                    state.entries.push(Ext4LiveEntry {
                        relative_path: child_rel,
                        ino: child_ino,
                        kind: Ext4LiveKind::Symlink { target },
                        mode: inode.perm_bits(),
                        uid: inode.uid,
                        gid: inode.gid,
                        mtime_secs: inode.mtime_secs,
                        mtime_nanos: inode.mtime_nanos,
                    });
                }
                other => {
                    return Err(HomeArchiveError::UnsupportedEntry(format!(
                        "unsupported ext4 entry type {other:#06o} at {}",
                        child_rel.display()
                    )));
                }
            }
        }
        Ok(())
    }

    fn read_dir_entries(
        &self,
        dir_inode: &Ext4Inode,
    ) -> Result<Vec<(Vec<u8>, u32)>, HomeArchiveError> {
        if dir_inode.size > MAX_DIR_BYTES || !dir_inode.size.is_multiple_of(self.block_size) {
            return Err(HomeArchiveError::CorruptExt4(format!(
                "invalid ext4 directory size {} on inode {}",
                dir_inode.size, dir_inode.ino
            )));
        }
        let extents = self.read_inode_extents(dir_inode)?;
        let mut entries = Vec::new();
        let mut block = vec![0u8; usize::try_from(self.block_size).unwrap_or(4096)];

        for ext in extents {
            if !ext.logical_offset.is_multiple_of(self.block_size)
                || !ext.len.is_multiple_of(self.block_size)
            {
                return Err(HomeArchiveError::CorruptExt4(
                    "unaligned ext4 directory extent".into(),
                ));
            }
            let mut offset = 0u64;
            while offset < ext.len {
                self.read_exact_at(&mut block, ext.physical_offset + offset)?;
                parse_dir_block(&block, &mut entries)?;
                offset += self.block_size;
            }
        }
        Ok(entries)
    }

    fn read_symlink_target(&self, inode: &Ext4Inode) -> Result<OsString, HomeArchiveError> {
        if inode.size == 0 || inode.size > MAX_SYMLINK_LEN {
            return Err(HomeArchiveError::CorruptExt4(format!(
                "invalid ext4 symlink length {} on inode {}",
                inode.size, inode.ino
            )));
        }
        let len = usize::try_from(inode.size)
            .map_err(|_| HomeArchiveError::CorruptExt4("symlink length overflow".into()))?;
        let ea_blocks = if inode.file_acl != 0 {
            self.block_size / 512
        } else {
            0
        };
        let is_fast = (inode.flags & EXT4_EXTENTS_FL) == 0
            && inode.size <= 60
            && inode.blocks_512 == ea_blocks;
        if is_fast {
            let bytes = inode.block_area.get(..len).ok_or_else(|| {
                HomeArchiveError::CorruptExt4("fast symlink out of bounds".into())
            })?;
            return Ok(OsString::from_vec(bytes.to_vec()));
        }

        let extents = self.read_inode_extents(inode)?;
        let mapped: u64 = extents.iter().map(|ext| ext.len).sum();
        if mapped != inode.size {
            return Err(HomeArchiveError::CorruptExt4(format!(
                "ext4 slow symlink inode {} contains sparse hole",
                inode.ino
            )));
        }
        let mut out = vec![0u8; len];
        for ext in extents {
            let start = usize::try_from(ext.logical_offset)
                .map_err(|_| HomeArchiveError::CorruptExt4("symlink extent offset".into()))?;
            let ext_len = usize::try_from(ext.len)
                .map_err(|_| HomeArchiveError::CorruptExt4("symlink extent len".into()))?;
            let slice = out
                .get_mut(start..start.saturating_add(ext_len))
                .ok_or_else(|| HomeArchiveError::CorruptExt4("symlink extent bounds".into()))?;
            self.read_exact_at(slice, ext.physical_offset)?;
        }
        Ok(OsString::from_vec(out))
    }

    /// Return sorted, coalesced initialized physical extents for `inode`, clamped to `inode.size`.
    /// Uninitialized extents and unmapped logical blocks are omitted (representing sparse holes).
    pub(crate) fn read_inode_extents(
        &self,
        inode: &Ext4Inode,
    ) -> Result<Vec<PhysicalExtent>, HomeArchiveError> {
        if inode.size == 0 {
            return Ok(Vec::new());
        }
        let mut raw = Vec::new();
        if inode.flags & EXT4_EXTENTS_FL != 0 {
            let mut min_logical_block = 0u64;
            self.parse_extent_node(
                &inode.block_area,
                MAX_EXTENT_TREE_DEPTH,
                None,
                &mut min_logical_block,
                &mut raw,
            )?;
        } else {
            self.parse_indirect_blocks(inode, &mut raw)?;
        }

        // Clamp extents to logical `inode.size` and coalesce adjacent contiguous physical runs.
        let mut coalesced: Vec<PhysicalExtent> = Vec::new();
        for (logical_block, physical_block, block_len) in raw {
            let logical_offset = logical_block.checked_mul(self.block_size).ok_or_else(|| {
                HomeArchiveError::CorruptExt4("extent logical offset overflow".into())
            })?;
            if logical_offset >= inode.size {
                continue;
            }
            let max_len = inode.size - logical_offset;
            let raw_bytes = block_len
                .checked_mul(self.block_size)
                .ok_or_else(|| HomeArchiveError::CorruptExt4("extent length overflow".into()))?;
            let len = raw_bytes.min(max_len);
            if len == 0 {
                continue;
            }
            let physical_offset = physical_block.checked_mul(self.block_size).ok_or_else(|| {
                HomeArchiveError::CorruptExt4("extent physical offset overflow".into())
            })?;
            if physical_offset
                .checked_add(len)
                .is_none_or(|end| end > self.image_len)
            {
                return Err(HomeArchiveError::CorruptExt4(
                    "ext4 extent exceeds backing image".into(),
                ));
            }
            if let Some(last) = coalesced.last_mut()
                && last.logical_offset + last.len == logical_offset
                && last.physical_offset + last.len == physical_offset
            {
                last.len += len;
                continue;
            }
            coalesced.push(PhysicalExtent {
                logical_offset,
                physical_offset,
                len,
            });
        }
        Ok(coalesced)
    }

    fn parse_extent_node(
        &self,
        node: &[u8],
        remaining_depth: u16,
        expected_depth: Option<u16>,
        min_logical_block: &mut u64,
        out: &mut Vec<(u64, u64, u64)>,
    ) -> Result<(), HomeArchiveError> {
        let magic = le_u16(node, 0)?;
        let entries = le_u16(node, 2)?;
        let max_entries = le_u16(node, 4)?;
        let depth = le_u16(node, 6)?;

        if magic != EXT4_EXT_MAGIC {
            return Err(HomeArchiveError::CorruptExt4(format!(
                "invalid ext4 extent header magic {magic:#06x}"
            )));
        }
        if depth > MAX_EXTENT_TREE_DEPTH || depth > remaining_depth {
            return Err(HomeArchiveError::CorruptExt4(format!(
                "invalid ext4 extent tree depth {depth}"
            )));
        }
        if let Some(expected) = expected_depth
            && depth != expected
        {
            return Err(HomeArchiveError::CorruptExt4(
                "inconsistent ext4 extent tree child depth".into(),
            ));
        }
        if entries > max_entries {
            return Err(HomeArchiveError::CorruptExt4(
                "ext4 extent entries exceed eh_max".into(),
            ));
        }
        let needed_bytes = 12usize
            .checked_add(usize::from(entries).checked_mul(12).ok_or_else(|| {
                HomeArchiveError::CorruptExt4("ext4 extent entry count overflow".into())
            })?)
            .ok_or_else(|| {
                HomeArchiveError::CorruptExt4("ext4 extent byte count overflow".into())
            })?;
        if needed_bytes > node.len() {
            return Err(HomeArchiveError::CorruptExt4(
                "ext4 extent entries exceed node buffer".into(),
            ));
        }

        if depth == 0 {
            for idx in 0..usize::from(entries) {
                let off = 12 + idx * 12;
                let ee_block = u64::from(le_u32(node, off)?);
                let ee_len_raw = le_u16(node, off + 4)?;
                let ee_start_hi = le_u16(node, off + 6)?;
                let ee_start_lo = le_u32(node, off + 8)?;

                let (uninit, ee_len) = if ee_len_raw > EXT4_EXT_UNINIT_THRESHOLD {
                    (true, u64::from(ee_len_raw - EXT4_EXT_UNINIT_THRESHOLD))
                } else {
                    (false, u64::from(ee_len_raw))
                };
                if ee_len == 0 {
                    return Err(HomeArchiveError::CorruptExt4(
                        "ext4 extent length is zero".into(),
                    ));
                }
                if ee_block < *min_logical_block {
                    return Err(HomeArchiveError::CorruptExt4(
                        "ext4 extents out of logical order".into(),
                    ));
                }
                let next_logical = ee_block.checked_add(ee_len).ok_or_else(|| {
                    HomeArchiveError::CorruptExt4("extent logical overflow".into())
                })?;
                *min_logical_block = next_logical;

                if !uninit {
                    let phys = u64::from(ee_start_lo) | (u64::from(ee_start_hi) << 32);
                    if phys == 0
                        || phys
                            .checked_add(ee_len)
                            .is_none_or(|end| end > self.total_blocks)
                    {
                        return Err(HomeArchiveError::CorruptExt4(
                            "ext4 leaf extent physical blocks out of range".into(),
                        ));
                    }
                    if out.len() >= MAX_EXTENTS_PER_FILE {
                        return Err(HomeArchiveError::CorruptExt4(
                            "ext4 file exceeds maximum extent count".into(),
                        ));
                    }
                    out.push((ee_block, phys, ee_len));
                }
            }
            return Ok(());
        }

        let mut child_buf = vec![0u8; usize::try_from(self.block_size).unwrap_or(4096)];
        for idx in 0..usize::from(entries) {
            let off = 12 + idx * 12;
            let ei_block = u64::from(le_u32(node, off)?);
            let ei_leaf_lo = le_u32(node, off + 4)?;
            let ei_leaf_hi = le_u16(node, off + 8)?;
            if ei_block < *min_logical_block {
                return Err(HomeArchiveError::CorruptExt4(
                    "ext4 extent index out of logical order".into(),
                ));
            }
            let child_block = u64::from(ei_leaf_lo) | (u64::from(ei_leaf_hi) << 32);
            if child_block == 0 || child_block >= self.total_blocks {
                return Err(HomeArchiveError::CorruptExt4(
                    "ext4 extent index child block out of range".into(),
                ));
            }
            let byte_offset = child_block.checked_mul(self.block_size).ok_or_else(|| {
                HomeArchiveError::CorruptExt4("extent child offset overflow".into())
            })?;
            self.read_exact_at(&mut child_buf, byte_offset)?;
            self.parse_extent_node(
                &child_buf,
                remaining_depth - 1,
                Some(depth - 1),
                min_logical_block,
                out,
            )?;
        }
        Ok(())
    }

    fn parse_indirect_blocks(
        &self,
        inode: &Ext4Inode,
        out: &mut Vec<(u64, u64, u64)>,
    ) -> Result<(), HomeArchiveError> {
        let total_logical_blocks = inode.size.div_ceil(self.block_size);
        let mut logical_block = 0u64;

        // 12 direct block pointers
        for i in 0..12usize {
            if logical_block >= total_logical_blocks {
                return Ok(());
            }
            let phys = u64::from(le_u32(&inode.block_area, i * 4)?);
            self.push_indirect_leaf(logical_block, phys, out)?;
            logical_block += 1;
        }

        // Single, double, triple indirect blocks
        for (level, slot) in [(1u8, 12usize), (2u8, 13usize), (3u8, 14usize)] {
            if logical_block >= total_logical_blocks {
                return Ok(());
            }
            let block_ptr = u64::from(le_u32(&inode.block_area, slot * 4)?);
            self.walk_indirect_level(
                block_ptr,
                level,
                total_logical_blocks,
                &mut logical_block,
                out,
            )?;
        }
        Ok(())
    }

    fn walk_indirect_level(
        &self,
        block_ptr: u64,
        level: u8,
        total_logical_blocks: u64,
        logical_block: &mut u64,
        out: &mut Vec<(u64, u64, u64)>,
    ) -> Result<(), HomeArchiveError> {
        let ptrs_per_block = self.block_size / 4;
        let span = ptrs_per_block
            .checked_pow(u32::from(level))
            .ok_or_else(|| HomeArchiveError::CorruptExt4("indirect block span overflow".into()))?;
        if block_ptr == 0 {
            *logical_block = (*logical_block)
                .saturating_add(span)
                .min(total_logical_blocks);
            return Ok(());
        }
        if block_ptr >= self.total_blocks {
            return Err(HomeArchiveError::CorruptExt4(
                "indirect block pointer out of range".into(),
            ));
        }
        let mut buf = vec![0u8; usize::try_from(self.block_size).unwrap_or(4096)];
        let byte_offset = block_ptr
            .checked_mul(self.block_size)
            .ok_or_else(|| HomeArchiveError::CorruptExt4("indirect offset overflow".into()))?;
        self.read_exact_at(&mut buf, byte_offset)?;

        for idx in 0..usize::try_from(ptrs_per_block).unwrap_or(0) {
            if *logical_block >= total_logical_blocks {
                return Ok(());
            }
            let child = u64::from(le_u32(&buf, idx * 4)?);
            if level == 1 {
                self.push_indirect_leaf(*logical_block, child, out)?;
                *logical_block += 1;
            } else {
                self.walk_indirect_level(
                    child,
                    level - 1,
                    total_logical_blocks,
                    logical_block,
                    out,
                )?;
            }
        }
        Ok(())
    }

    fn push_indirect_leaf(
        &self,
        logical_block: u64,
        phys: u64,
        out: &mut Vec<(u64, u64, u64)>,
    ) -> Result<(), HomeArchiveError> {
        if phys == 0 {
            return Ok(());
        }
        if phys >= self.total_blocks {
            return Err(HomeArchiveError::CorruptExt4(
                "ext4 data block pointer out of range".into(),
            ));
        }
        if let Some(last) = out.last_mut()
            && last.0 + last.2 == logical_block
            && last.1 + last.2 == phys
        {
            last.2 += 1;
            return Ok(());
        }
        if out.len() >= MAX_EXTENTS_PER_FILE {
            return Err(HomeArchiveError::CorruptExt4(
                "ext4 indirect file exceeds maximum extent count".into(),
            ));
        }
        out.push((logical_block, phys, 1));
        Ok(())
    }

    /// Resolve a specific Home-relative path inside the ext4 image without scanning the whole tree.
    pub(crate) fn lookup_path(
        &self,
        relative: &std::path::Path,
    ) -> Result<Option<Ext4Inode>, HomeArchiveError> {
        let mut current = self.read_inode(EXT4_ROOT_INO)?;
        for component in relative.components() {
            let std::path::Component::Normal(name) = component else {
                return Err(HomeArchiveError::InvalidPath(format!(
                    "non-normal path component in {}",
                    relative.display()
                )));
            };
            if !current.is_dir() {
                return Ok(None);
            }
            let children = self.read_dir_entries(&current)?;
            let target = name.as_encoded_bytes();
            let Some((_, child_ino)) = children
                .into_iter()
                .find(|(entry_name, _)| entry_name == target)
            else {
                return Ok(None);
            };
            current = self.read_inode(child_ino)?;
        }
        Ok(Some(current))
    }

    /// List direct children `(name, inode_num)` of a directory inode.
    pub(crate) fn list_dir(
        &self,
        dir_inode: &Ext4Inode,
    ) -> Result<Vec<(OsString, u32)>, HomeArchiveError> {
        if !dir_inode.is_dir() {
            return Err(HomeArchiveError::CorruptExt4(
                "list_dir called on non-directory inode".into(),
            ));
        }
        let entries = self.read_dir_entries(dir_inode)?;
        Ok(entries
            .into_iter()
            .filter(|(name, _)| name != b"." && name != b"..")
            .map(|(name, ino)| (OsString::from_vec(name), ino))
            .collect())
    }
    /// Read the root directory inode (inode 2).
    pub(crate) fn root_inode(&self) -> Result<Ext4Inode, HomeArchiveError> {
        let root = self.read_inode(EXT4_ROOT_INO)?;
        if !root.is_dir() {
            return Err(HomeArchiveError::CorruptExt4(
                "ext4 root inode 2 is not a directory".into(),
            ));
        }
        Ok(root)
    }
}

/// Convert ext4 physical extents into logically coalesced PAX sparse segments.
#[must_use]
pub(crate) fn extents_to_sparse_segments(extents: &[PhysicalExtent]) -> Vec<SparseSegment> {
    let mut coalesced: Vec<SparseSegment> = Vec::new();
    for ext in extents {
        if let Some(last) = coalesced.last_mut()
            && last.offset.checked_add(last.len) == Some(ext.logical_offset)
        {
            last.len += ext.len;
            continue;
        }
        coalesced.push(SparseSegment {
            offset: ext.logical_offset,
            len: ext.len,
        });
    }
    coalesced
}

fn is_extents_sparse(file_size: u64, extents: &[PhysicalExtent]) -> bool {
    if file_size == 0 {
        return false;
    }
    let mapped: u64 = extents.iter().map(|ext| ext.len).sum();
    mapped < file_size
}

fn parse_dir_block(block: &[u8], out: &mut Vec<(Vec<u8>, u32)>) -> Result<(), HomeArchiveError> {
    let mut offset = 0usize;
    while offset < block.len() {
        if block.len() - offset < 8 {
            return Err(HomeArchiveError::CorruptExt4(
                "truncated ext4 directory entry header".into(),
            ));
        }
        let inode = le_u32(block, offset)?;
        let raw_rec_len = le_u16(block, offset + 4)?;
        let rec_len = if raw_rec_len == u16::MAX && block.len() == 65_536 {
            65_536usize
        } else {
            usize::from(raw_rec_len)
        };
        let name_len =
            usize::from(*block.get(offset + 6).ok_or_else(|| {
                HomeArchiveError::CorruptExt4("missing ext4 dir name_len".into())
            })?);
        let file_type = *block
            .get(offset + 7)
            .ok_or_else(|| HomeArchiveError::CorruptExt4("missing ext4 dir file_type".into()))?;

        if rec_len < 8 || !rec_len.is_multiple_of(4) || offset + rec_len > block.len() {
            return Err(HomeArchiveError::CorruptExt4(format!(
                "invalid ext4 dir rec_len {rec_len} at offset {offset}"
            )));
        }
        if inode != 0 && file_type != EXT4_FT_DIR_CSUM_TAIL {
            if 8 + name_len > rec_len {
                return Err(HomeArchiveError::CorruptExt4(
                    "ext4 dir name_len exceeds rec_len".into(),
                ));
            }
            let name = block
                .get(offset + 8..offset + 8 + name_len)
                .ok_or_else(|| HomeArchiveError::CorruptExt4("ext4 dir name slice".into()))?
                .to_vec();
            out.push((name, inode));
        }
        offset += rec_len;
    }
    Ok(())
}

fn decode_inode_mtime(raw: &[u8], mtime_lo: u32) -> Result<(i64, u32), HomeArchiveError> {
    let base_secs = i64::from(mtime_lo as i32);
    if raw.len() > 128 {
        let extra_isize = usize::from(le_u16(raw, 0x80)?);
        // ext4_inode layout past 128 bytes:
        //   0x80: i_extra_isize (u16), 0x82: i_checksum_hi (u16),
        //   0x84: i_ctime_extra (u32), 0x88: i_mtime_extra (u32).
        if extra_isize >= 12 && raw.len() >= 0x8C {
            let mtime_extra = le_u32(raw, 0x88)?;
            let epoch = i64::from(mtime_extra & 0x3);
            let secs = base_secs.saturating_add(epoch << 32);
            let nanos = (mtime_extra >> 2).min(999_999_999);
            return Ok((secs, nanos));
        }
    }
    Ok((base_secs, 0))
}

fn read_exact_at(file: &File, mut buf: &mut [u8], mut offset: u64) -> Result<(), HomeArchiveError> {
    while !buf.is_empty() {
        let n = file.read_at(buf, offset).map_err(|error| {
            if error.kind() == io::ErrorKind::UnexpectedEof {
                HomeArchiveError::CorruptExt4("unexpected EOF reading ext4 image".into())
            } else {
                HomeArchiveError::Io(format!("read ext4 image at {offset}: {error}"))
            }
        })?;
        if n == 0 {
            return Err(HomeArchiveError::CorruptExt4(
                "unexpected EOF reading ext4 image".into(),
            ));
        }
        offset += n as u64;
        buf = buf
            .get_mut(n..)
            .ok_or_else(|| HomeArchiveError::Internal("read_exact_at advance".into()))?;
    }
    Ok(())
}

fn le_u16(buf: &[u8], offset: usize) -> Result<u16, HomeArchiveError> {
    let bytes: [u8; 2] = buf
        .get(offset..offset + 2)
        .and_then(|slice| slice.try_into().ok())
        .ok_or_else(|| HomeArchiveError::CorruptExt4("truncated u16 in ext4 structure".into()))?;
    Ok(u16::from_le_bytes(bytes))
}

fn le_u32(buf: &[u8], offset: usize) -> Result<u32, HomeArchiveError> {
    let bytes: [u8; 4] = buf
        .get(offset..offset + 4)
        .and_then(|slice| slice.try_into().ok())
        .ok_or_else(|| HomeArchiveError::CorruptExt4("truncated u32 in ext4 structure".into()))?;
    Ok(u32::from_le_bytes(bytes))
}

fn be_u32(buf: &[u8], offset: usize) -> Result<u32, HomeArchiveError> {
    let bytes: [u8; 4] = buf
        .get(offset..offset + 4)
        .and_then(|slice| slice.try_into().ok())
        .ok_or_else(|| HomeArchiveError::CorruptExt4("truncated be u32 in ext4 journal".into()))?;
    Ok(u32::from_be_bytes(bytes))
}

/// Raw Castagnoli CRC32C without final XOR (matching Linux `ext4_chksum` / `crc32c_le`).
fn crc32c_raw(mut crc: u32, data: &[u8]) -> u32 {
    for &byte in data {
        crc ^= u32::from(byte);
        for _ in 0..8 {
            if crc & 1 != 0 {
                crc = (crc >> 1) ^ 0x82F6_3B78;
            } else {
                crc >>= 1;
            }
        }
    }
    crc
}

/// Format an `OsStr` path suffix safely for Antigravity sidecar checks.
pub(crate) fn is_antigravity_transient_sidecar(relative: &std::path::Path) -> Option<PathBuf> {
    let parent = relative.parent()?;
    if parent != std::path::Path::new(".gemini/antigravity-cli/conversations") {
        return None;
    }
    let name = relative.file_name()?.to_str()?;
    for suffix in ["-wal", "-shm", "-journal"] {
        if let Some(base) = name.strip_suffix(suffix)
            && let Some(stem) = base.strip_suffix(".db")
            && uuid::Uuid::try_parse(stem).is_ok_and(|parsed| parsed.to_string() == stem)
        {
            return Some(parent.join(base));
        }
    }
    None
}
