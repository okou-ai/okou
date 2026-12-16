//! SQLite may create a shared memory index and checkpoint on close. Only ever
//! give it the private copies of the database and WAL, never the source Home.

use super::{SourceFile, invalid, sidecar};
use rusqlite::{Connection, OpenFlags, config::DbConfig};
use std::io;
use std::os::unix::fs::FileExt;
use std::path::Path;

pub(super) fn consolidate(path: &Path, wal: Option<&SourceFile>) -> io::Result<()> {
    let (pages, page_size, frames) = checkpoint(path).map_err(|_| invalid())?;
    if let Some(wal) = wal.filter(|file| file.stamp.len != 0) {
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

// SQLite silently ignores frames after the last valid commit. A torn current
// frame must fail, but a restarted WAL commonly has a tail from an older cycle.
// The first salt increments on every reset (sqlite.org/fileformat2.html#walreset).
fn check_wal_extent(wal: &SourceFile, page_size: u64, frames: i64) -> io::Result<()> {
    let frame_size = page_size + 24;
    let payload = wal.stamp.len.checked_sub(32).ok_or_else(invalid)?;
    let used = u64::try_from(frames).map_err(|_| invalid())?;
    if used == 0 || !payload.is_multiple_of(frame_size) || used > payload / frame_size {
        return Err(invalid());
    }
    if used < payload / frame_size {
        let word = |offset| -> io::Result<u32> {
            let mut bytes = [0; 4];
            wal.file.read_exact_at(&mut bytes, offset)?;
            Ok(u32::from_be_bytes(bytes))
        };
        let resets = word(12)?;
        let current_salt = word(16)?;
        let tail_salt = word(32 + used * frame_size + 8)?;
        if !(1..=resets).contains(&current_salt.wrapping_sub(tail_salt)) {
            return Err(invalid());
        }
    }
    Ok(())
}

fn checkpoint(path: &Path) -> rusqlite::Result<(u64, u64, i64)> {
    let db = Connection::open_with_flags(
        path,
        OpenFlags::SQLITE_OPEN_READ_WRITE | OpenFlags::SQLITE_OPEN_NOFOLLOW,
    )?;
    db.set_db_config(DbConfig::SQLITE_DBCONFIG_DEFENSIVE, true)?;
    db.set_db_config(DbConfig::SQLITE_DBCONFIG_TRUSTED_SCHEMA, false)?;
    let check: String = db.query_row("PRAGMA quick_check(1)", [], |row| row.get(0))?;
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
