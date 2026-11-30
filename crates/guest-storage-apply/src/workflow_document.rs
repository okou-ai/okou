//! Materialize renamed Workflow documents without mutating their shared R2 package.

use guest_contracts::{
    storage_files::StorageFile,
    storage_manifest::{StorageEntry, needs_workflow_document},
};
use guest_telemetry::telemetry::{SandboxOpDimensions, record_sandbox_op_with_dimensions};
use serde_yaml_ng::{Mapping, Value};
use std::{
    fs::OpenOptions,
    io::{self, Read},
    os::unix::fs::OpenOptionsExt,
    path::Path,
    time::Instant,
};

const MAX_DOCUMENT_BYTES: u64 = 32 * 1024 * 1024;

pub(crate) fn apply(entries: &[StorageEntry]) -> io::Result<()> {
    let mut started = None;
    let mut attempted = 0;
    let mut rewritten = 0;
    let mut result = Ok(());
    for entry in entries {
        if !entry
            .vas_storage_name
            .as_deref()
            .is_some_and(|name| needs_workflow_document(name, &entry.mount_path))
        {
            continue;
        }
        started.get_or_insert_with(Instant::now);
        attempted += 1;
        match apply_document(Path::new(&entry.mount_path)) {
            Ok(changed) => rewritten += usize::from(changed),
            Err(error) => {
                result = Err(error);
                break;
            }
        }
    }

    // Keep paths and document contents out of the timing record. On failure,
    // count attempts through the failing document and only completed rewrites.
    if let Some(started) = started {
        record_sandbox_op_with_dimensions(
            "guest_storage_apply_workflow_documents",
            started.elapsed(),
            result.is_ok(),
            None,
            SandboxOpDimensions {
                reason: Some(document_count_bucket(attempted)),
                outcome: Some(document_count_bucket(rewritten)),
            },
        );
    }
    result
}

fn document_count_bucket(count: usize) -> &'static str {
    match count {
        0 => "0",
        1 => "1",
        2 => "2",
        3..=4 => "3_4",
        5..=8 => "5_8",
        9..=16 => "9_16",
        _ => "17_plus",
    }
}

fn apply_document(root: &Path) -> io::Result<bool> {
    let name = root
        .file_name()
        .and_then(|value| value.to_str())
        .ok_or_else(|| io::Error::other("Workflow mount has no name"))?;
    if name.is_empty()
        || name.len() > 64
        || name.starts_with('-')
        || name.ends_with('-')
        || !name
            .bytes()
            .all(|byte| byte.is_ascii_lowercase() || byte.is_ascii_digit() || byte == b'-')
    {
        return Err(io::Error::other("Invalid Workflow document name"));
    }
    let skill = root.join("SKILL.md");
    let (source, instruction_package) = match read_document(&skill) {
        Ok(source) => (source, false),
        Err(error)
            if error.kind() == io::ErrorKind::NotFound && name.ends_with("--instruction") =>
        {
            (read_document(&root.join("instructions.md"))?, true)
        }
        Err(error) => return Err(error),
    };
    let Some(document) = render(&source, name, instruction_package)? else {
        return Ok(false);
    };
    crate::files::materialize(
        &[StorageFile {
            path: "SKILL.md".into(),
            content: document.into_bytes(),
            mode: 0o644,
            mtime: 1,
        }],
        root,
        1,
    )?;
    Ok(true)
}

fn read_document(path: &Path) -> io::Result<String> {
    let file = OpenOptions::new()
        .read(true)
        .custom_flags(libc::O_NOFOLLOW | libc::O_NONBLOCK)
        .open(path)?;
    if !file.metadata()?.is_file() {
        return Err(io::Error::new(
            io::ErrorKind::PermissionDenied,
            "Workflow document is not a regular file",
        ));
    }
    let mut source = String::new();
    file.take(MAX_DOCUMENT_BYTES + 1)
        .read_to_string(&mut source)?;
    if source.len() as u64 > MAX_DOCUMENT_BYTES {
        return Err(io::Error::other(
            "Workflow document exceeds the package limit",
        ));
    }
    Ok(source)
}

fn render(source: &str, name: &str, instruction_package: bool) -> io::Result<Option<String>> {
    let (mut header, body) = if instruction_package {
        let mut header = Mapping::new();
        header.insert(
            Value::String("description".into()),
            Value::String(name.into()),
        );
        (header, source)
    } else {
        let without_open = source
            .strip_prefix("---\n")
            .or_else(|| source.strip_prefix("---\r\n"))
            .ok_or_else(|| io::Error::other("Workflow document has no frontmatter"))?;
        let (end, delimiter_len) = without_open
            .find("\n---\n")
            .map(|end| (end, 5))
            .or_else(|| without_open.find("\n---\r\n").map(|end| (end, 6)))
            .ok_or_else(|| io::Error::other("Workflow document has incomplete frontmatter"))?;
        let header: Mapping = serde_yaml_ng::from_str(&without_open[..end])
            .map_err(|_| io::Error::other("Invalid Workflow frontmatter"))?;
        if header
            .get(Value::String("name".into()))
            .and_then(Value::as_str)
            == Some(name)
        {
            return Ok(None);
        }
        (header, &without_open[end + delimiter_len..])
    };
    header.insert(Value::String("name".into()), Value::String(name.into()));
    let yaml = serde_yaml_ng::to_string(&header)
        .map_err(|_| io::Error::other("Cannot render Workflow frontmatter"))?;
    Ok(Some(format!("---\n{}---\n\n{}\n", yaml, body.trim())))
}
