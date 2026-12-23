//! SQLite may create a shared memory index and checkpoint on close. Only ever
//! give it the private copies of the database and WAL, never the source Home.

use super::{SourceFile, invalid, sidecar};
use rusqlite::{Connection, OpenFlags, config::DbConfig};
use std::io;
use std::os::unix::fs::FileExt;
use std::path::Path;

// Both WAL checkpoints and Pi's temporary index can exhaust the destination.
pub(super) fn validation_error(error: rusqlite::Error) -> io::Error {
    if error.sqlite_error_code() == Some(rusqlite::ErrorCode::DiskFull) {
        io::ErrorKind::StorageFull.into()
    } else {
        invalid()
    }
}

pub(super) fn consolidate(path: &Path, wal: Option<&SourceFile>) -> io::Result<()> {
    let (pages, page_size, frames) = checkpoint(path).map_err(validation_error)?;
    if let Some(wal) = wal {
        check_wal_extent(wal, page_size, frames)?;
    }
    if pages == 0 || pages.checked_mul(page_size) != Some(path.metadata()?.len()) {
        return Err(invalid());
    }
    for suffix in ["-wal", "-shm", "-journal"] {
        if sidecar(path, suffix).try_exists()? {
            return Err(invalid());
        }
    }
    Ok(())
}

// SQLite reports the last valid commit, not the physical length of the WAL.
// A rollback can leave whole uncommitted frames on disk. Check their headers
// for a skipped commit, even if earlier damage stopped SQLite's recovery.
// See sqlite.org/fileformat2.html#walformat.
fn check_wal_extent(wal: &SourceFile, page_size: u64, frames: i64) -> io::Result<()> {
    let frame_size = page_size + 24;
    let payload = wal.stamp.len.checked_sub(32).ok_or_else(invalid)?;
    let used = u64::try_from(frames).map_err(|_| invalid())?;
    let total = payload / frame_size;
    if !payload.is_multiple_of(frame_size) || used > total {
        return Err(invalid());
    }
    if used == total && used > 0 {
        return Ok(());
    }
    let header = wal_words::<8>(wal, 0)?;
    let [magic, version, size, resets, salt1, salt2, a, b] = header.map(u32::from_be_bytes);
    let word = match magic {
        0x377f0682 => u32::from_le_bytes,
        0x377f0683 => u32::from_be_bytes,
        _ => return Err(invalid()),
    };
    // SQLite reports zero frames for both a bad header and a rollback
    // before the first commit. Verify the header to distinguish them.
    let mut previous = if used == 0 {
        let prefix = header.first_chunk::<6>().ok_or_else(invalid)?;
        if version != 3_007_000
            || u64::from(size) != page_size
            || checksum_before(prefix, [a, b], word) != [0, 0]
        {
            return Err(invalid());
        }
        [a, b]
    } else {
        wal_words(wal, 32 + (used - 1) * frame_size + 16)?.map(u32::from_be_bytes)
    };
    let mut data = vec![[0; 4]; usize::try_from(page_size / 4).map_err(|_| invalid())?];
    for i in used..total {
        let offset = 32 + i * frame_size;
        let frame = wal_words::<6>(wal, offset)?;
        let [page, commit, first, second, a, b] = frame.map(u32::from_be_bytes);
        if page == 0 {
            return Err(invalid());
        }
        // Retrying a rolled-back first transaction can regenerate both salts.
        // An old commit must come from a previous checkpoint cycle. Each
        // restart increments the first salt and randomizes the second.
        if first != salt1 && second != salt2 {
            if commit != 0 && !(1..=resets).contains(&salt1.wrapping_sub(first)) {
                return Err(invalid());
            }
            continue;
        }
        if commit != 0 || first != salt1 || second != salt2 {
            return Err(invalid());
        }
        // A shorter write may have overwritten the predecessor of a spilled
        // page. When the first checksum word still links it to the preceding
        // frame, the second tells us whether a commit marker was erased.
        wal.file
            .read_exact_at(data.as_flattened_mut(), offset + 24)?;
        let [x, y] = checksum_before(&data, [a, b], word);
        let [prev_a, prev_b] = previous;
        let after_page_number = prev_a
            .wrapping_add(prev_b)
            .wrapping_add(word(page.to_be_bytes()));
        if x == after_page_number && y != prev_b.wrapping_add(x) {
            return Err(invalid());
        }
        previous = [a, b];
    }
    Ok(())
}

fn wal_words<const N: usize>(wal: &SourceFile, offset: u64) -> io::Result<[[u8; 4]; N]> {
    let mut words = [[0; 4]; N];
    wal.file.read_exact_at(words.as_flattened_mut(), offset)?;
    Ok(words)
}

// Undo the two additions in each step of SQLite's rolling checksum, in
// reverse order. The checksum itself is always stored big-endian, while the
// header magic selects the input byte order (sqlite.org/fileformat2.html#checksum_algorithm).
fn checksum_before(
    words: &[[u8; 4]],
    [mut a, mut b]: [u32; 2],
    decode: fn([u8; 4]) -> u32,
) -> [u32; 2] {
    for &[x, y] in words.as_chunks::<2>().0.iter().rev() {
        b = b.wrapping_sub(a).wrapping_sub(decode(y));
        a = a.wrapping_sub(b).wrapping_sub(decode(x));
    }
    [a, b]
}

fn checkpoint(path: &Path) -> rusqlite::Result<(u64, u64, i64)> {
    let db = Connection::open_with_flags(
        path,
        OpenFlags::SQLITE_OPEN_READ_WRITE | OpenFlags::SQLITE_OPEN_NOFOLLOW,
    )?;
    db.set_db_config(DbConfig::SQLITE_DBCONFIG_DEFENSIVE, true)?;
    db.set_db_config(DbConfig::SQLITE_DBCONFIG_TRUSTED_SCHEMA, false)?;
    // A readable index can still omit rows from a restored conversation.
    let check: String = db.query_row("PRAGMA integrity_check(1)", [], |row| row.get(0))?;
    if check != "ok" {
        return Err(rusqlite::Error::InvalidQuery);
    }
    let page_size: u32 = db.query_row("PRAGMA page_size", [], |row| row.get(0))?;
    let pages: u32 = db.query_row("PRAGMA page_count", [], |row| row.get(0))?;
    let (busy, frames, copied): (i64, i64, i64) =
        db.query_row("PRAGMA wal_checkpoint(FULL)", [], |row| {
            Ok((row.get(0)?, row.get(1)?, row.get(2)?))
        })?;
    if busy != 0 || copied != frames {
        return Err(rusqlite::Error::InvalidQuery);
    }
    db.close().map_err(|(_, error)| error)?;
    Ok((pages.into(), page_size.into(), frames))
}
