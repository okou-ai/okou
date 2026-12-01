//! Stat fields shared by Linux process fixtures.

/// State, process group and generation from a Linux procfs stat record.
pub struct ProcessStat {
    pub state: u8,
    pub process_group_id: i32,
    pub start_time_ticks: u64,
}

/// Parse fields 3, 5 and 22 of `/proc/<pid>/stat` without decoding `comm`.
pub fn parse_process_stat(stat: &[u8]) -> Result<ProcessStat, &'static str> {
    // Only comm can contain a closing parenthesis, so its last one ends the name.
    let fields = stat
        .iter()
        .rposition(|&byte| byte == b')')
        .and_then(|comm_end| stat.get(comm_end + 1..))
        .and_then(|tail| tail.strip_prefix(b" "))
        .ok_or("missing command terminator")?;
    let mut fields = fields
        .split(u8::is_ascii_whitespace)
        .filter(|field| !field.is_empty());
    let [state] = fields.next().ok_or("missing process state")? else {
        return Err("invalid process state");
    };
    let process_group_id = fields
        .nth(1) // Skip the parent PID.
        .and_then(|field| str::from_utf8(field).ok()?.parse().ok())
        .ok_or("invalid or missing process-group ID")?;
    let start_time_ticks = fields
        .nth(16) // Skip stat fields 6 through 21.
        .and_then(|field| str::from_utf8(field).ok()?.parse().ok())
        .ok_or("invalid or missing start time")?;
    Ok(ProcessStat {
        state: *state,
        process_group_id,
        start_time_ticks,
    })
}

#[cfg(test)]
mod tests {
    use super::parse_process_stat;

    #[test]
    fn parses_stat_after_non_utf8_command_name() {
        let stat = b"123 (bad \xff ) name) S 1 -456 456 0 -1 4194304 1 2 3 4 5 6 7 8 20 0 1 0 123456 0 0\n";

        let parsed = parse_process_stat(stat).unwrap();

        assert_eq!(parsed.state, b'S');
        assert_eq!(parsed.process_group_id, -456);
        assert_eq!(parsed.start_time_ticks, 123456);
    }
}
