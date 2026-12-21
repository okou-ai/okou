//! The input is the private, WAL-consolidated copy. Never open the Guest DB for writes.

use std::path::Path;

use rusqlite::{Connection, OpenFlags, config::DbConfig};

use super::{Result, skip};

// agy 1.6.1. Check the schema before any DELETE. In particular a trigger,
// virtual table or a different primary key could change the meaning of a cut.
const TABLES: &[(&str, &str)] = &[
    ("battle_mode_infos", "idx:INTEGER:1,data:BLOB:0"),
    ("executor_metadata", "idx:INTEGER:1,data:BLOB:0"),
    ("gen_metadata", "idx:INTEGER:1,data:BLOB:0,size:INTEGER:0"),
    ("parent_references", "idx:INTEGER:1,data:BLOB:0"),
    (
        "steps",
        "idx:INTEGER:1,step_type:INTEGER:0,status:INTEGER:0,has_subtrajectory:NUMERIC:0,metadata:BLOB:0,error_details:BLOB:0,permissions:BLOB:0,task_details:BLOB:0,render_info:BLOB:0,step_payload:BLOB:0,step_format:INTEGER:0",
    ),
    (
        "trajectory_meta",
        "trajectory_id:TEXT:1,cascade_id:TEXT:0,trajectory_type:INTEGER:0,source:INTEGER:0",
    ),
    ("trajectory_metadata_blob", "id:TEXT:1,data:BLOB:0"),
];

fn supported(db: &Connection) -> rusqlite::Result<bool> {
    let version: i64 = db.query_row("PRAGMA user_version", [], |row| row.get(0))?;
    let objects: i64 = db.query_row(
        "SELECT count(*) FROM sqlite_schema WHERE type <> 'index'",
        [],
        |row| row.get(0),
    )?;
    if version != 1 || objects != TABLES.len() as i64 {
        return Ok(false);
    }
    let mut columns = db.prepare(
        "SELECT group_concat(name || ':' || upper(type) || ':' || pk, ',' ORDER BY cid)
         FROM pragma_table_xinfo(?1)
         WHERE EXISTS (
             SELECT 1 FROM pragma_table_list WHERE schema='main' AND name=?1 AND type='table'
         ) AND NOT EXISTS (SELECT 1 FROM pragma_foreign_key_list(?1))
         HAVING max(hidden)=0",
    )?;
    for &(name, expected) in TABLES {
        let actual: Option<String> = columns.query_row([name], |row| row.get(0))?;
        if actual.as_deref() != Some(expected) {
            return Ok(false);
        }
    }
    db.query_row(
        "SELECT NOT EXISTS (SELECT 1 FROM battle_mode_infos)
            AND NOT EXISTS (SELECT 1 FROM parent_references)
            AND NOT EXISTS (SELECT 1 FROM steps WHERE has_subtrajectory IS NOT 0)",
        [],
        |row| row.get(0),
    )
}

pub(super) fn prune(path: &Path, limit: u64) -> Result<()> {
    let db = Connection::open_with_flags(
        path,
        OpenFlags::SQLITE_OPEN_READ_WRITE | OpenFlags::SQLITE_OPEN_NOFOLLOW,
    )
    .map_err(|_| skip("sqlite_open"))?;
    db.set_db_config(DbConfig::SQLITE_DBCONFIG_DEFENSIVE, true)
        .and_then(|_| db.set_db_config(DbConfig::SQLITE_DBCONFIG_TRUSTED_SCHEMA, false))
        .map_err(|_| skip("sqlite_config"))?;
    if !supported(&db).map_err(|_| skip("sqlite_schema"))? {
        return Err(skip("unsupported_trajectory"));
    }

    // DELETE mode puts VACUUM's result in the main file before measuring it.
    db.execute_batch(
        "PRAGMA journal_mode=DELETE;
         DELETE FROM gen_metadata;
         DELETE FROM executor_metadata;",
    )
    .map_err(|_| skip("sqlite_metadata"))?;
    if vacuum(&db, path)? > limit {
        // Keep the original indices. They are referenced by opaque step payloads.
        let deleted = db
            .execute(
                "DELETE FROM steps WHERE idx < (
                 SELECT max(idx) FROM steps WHERE step_type=23 AND status=3
             )",
                [],
            )
            .map_err(|_| skip("sqlite_checkpoint"))?;
        if deleted == 0 {
            return Err(skip("no_completed_checkpoint"));
        }
        vacuum(&db, path)?;
    }
    db.close().map_err(|_| skip("sqlite_close"))?;
    Ok(())
}

fn vacuum(db: &Connection, path: &Path) -> Result<u64> {
    db.execute_batch("VACUUM")
        .map_err(|_| skip("sqlite_vacuum"))?;
    let check: String = db
        .query_row("PRAGMA integrity_check(1)", [], |row| row.get(0))
        .map_err(|_| skip("sqlite_integrity"))?;
    if check != "ok" {
        return Err(skip("sqlite_integrity"));
    }
    for suffix in ["db-wal", "db-shm", "db-journal"] {
        if path.with_extension(suffix).try_exists()? {
            return Err(skip("sqlite_sidecars"));
        }
    }
    Ok(path.metadata()?.len())
}
