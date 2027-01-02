use std::fs::File;
use std::io::{self, Seek, SeekFrom};
use std::path::Path;

use guest_contracts::session_files::grok;

use super::{Result, skip};

pub(super) fn select(path: &Path, id: &str, out: &mut File, limit: u64) -> Result<()> {
    // Grok has no self-contained reset in the managed file. Budget for the
    // partial marker so the Guest still requests earlier Thread history.
    grok::write_header(out, id, true)?;
    let budget = limit.saturating_sub(out.stream_position()?);
    let mut input = File::open(path)?;
    let start = grok::complete_suffix(&input, budget)?.ok_or_else(|| skip("no_complete_turn"))?;
    input.seek(SeekFrom::Start(start))?;
    io::copy(&mut input, out)?;
    Ok(())
}
