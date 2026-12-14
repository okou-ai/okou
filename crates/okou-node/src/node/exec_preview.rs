//! Bound script output before it enters the tunnel. Read the original file
//! descriptors, never reopen a path supplied by a process running on the node.

use std::collections::VecDeque;
use std::io;

use tokio::io::{AsyncBufReadExt, AsyncRead, AsyncReadExt, BufReader};

/// Lend unused space to the larger stream without crowding out stderr.
pub(super) fn budgets(bytes: u64, stdout: u64, stderr: u64) -> [usize; 2] {
    let total = bytes.min(16 * 1024);
    let out = stdout.min((total / 2).max(total.saturating_sub(stderr)));
    [out as usize, (total - out) as usize]
}

fn diagnostic(text: &str) -> bool {
    let lower = text.to_ascii_lowercase();
    [
        "error:",
        "error[",
        "error ts",
        "error in ",
        "fatal:",
        "failed",
        "fail ",
        "not ok ",
        "panic:",
        "panicked at",
        "traceback (",
        "exception:",
    ]
    .iter()
    .any(|pattern| lower.contains(pattern))
}

/// Return the bytes and whether the caller needs a pointer to the source.
/// Both memory and the size of one read are bounded even for a single line
/// with no newline. Snapshot the length at exit so background writers can't
/// keep an exec open.
pub(super) async fn read(
    file: impl AsyncRead + Unpin,
    size: u64,
    budget: usize,
) -> io::Result<(Vec<u8>, bool)> {
    let mut input = file.take(size);
    if size <= budget as u64 {
        let mut raw = Vec::new();
        input.read_to_end(&mut raw).await?;
        if !raw.contains(&0) && str::from_utf8(&raw).is_ok() {
            return Ok((raw, false));
        }
        return Ok((Vec::new(), true));
    }

    let mut reader = BufReader::with_capacity(64 * 1024, input);
    let mut selected = String::new();
    let mut tail = VecDeque::<(String, bool)>::new();
    let mut tail_bytes = 0;
    let mut line = Vec::new();
    let mut number = 1u64;
    let mut context = 0usize;
    let mut previous = String::new();
    let mut last_error = String::new();
    // Reserve space for a size label and the most recent quarter.
    let note = format!("[excerpt of {size} bytes]\n");
    let available = budget.saturating_sub(note.len());
    let line_limit = (available / 8).clamp(64, 2048);
    loop {
        line.clear();
        if (&mut reader)
            .take(line_limit as u64)
            .read_until(b'\n', &mut line)
            .await?
            == 0
        {
            break;
        }
        if line.contains(&0) {
            return Ok((Vec::new(), true));
        }
        let current = number;
        if line.last() == Some(&b'\n') {
            number += 1;
        }
        // A capped read may split one UTF-8 character. Complete that
        // character before deciding this is a binary stream.
        let text = loop {
            match str::from_utf8(&line) {
                Ok(text) => break text,
                Err(e) if e.error_len().is_none() => {
                    let mut byte = [0];
                    if reader.read(&mut byte).await? == 0 {
                        return Ok((Vec::new(), true));
                    }
                    line.extend(byte);
                }
                Err(_) => return Ok((Vec::new(), true)),
            }
        };
        let text = text
            .trim_end_matches(['\r', '\n'])
            .rsplit('\r')
            .next()
            .unwrap_or_default();
        if text == previous && !text.is_empty() {
            continue;
        }
        previous.clear();
        previous.push_str(text);
        let entry = format!("L{current}: {text}\n");
        if selected.len() < available * 3 / 4 && text != last_error && diagnostic(text) {
            last_error.clear();
            last_error.push_str(text);
            context = 12;
            for (_, highlight) in tail.iter_mut().rev().take(2) {
                *highlight = true;
            }
        }
        tail_bytes += entry.len();
        tail.push_back((entry, context > 0));
        context = context.saturating_sub(1);

        // Only decide what to keep as lines age out of the rolling tail.
        // Overlapping diagnostics share context, and a last-line failure
        // cannot displace the other final lines.
        while selected.len() + tail_bytes > available {
            let Some((first, highlight)) = tail.pop_front() else {
                break;
            };
            tail_bytes -= first.len();
            if (selected.len() < available / 8 || highlight)
                && selected.len() + first.len() <= available * 3 / 4
            {
                selected.push_str(&first);
            }
        }
    }
    for (entry, _) in tail {
        selected.push_str(&entry);
    }
    if note.len() <= budget {
        selected.push_str(&note);
    }
    Ok((selected.into_bytes(), true))
}
