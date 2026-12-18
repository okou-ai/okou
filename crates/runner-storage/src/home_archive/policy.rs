//! Shared sanitization, path-containment, link, and ownership policy for Home archives.

use std::collections::BTreeSet;
use std::ffi::OsStr;
use std::os::unix::ffi::OsStrExt;
use std::path::{Component, Path, PathBuf};

use guest_contracts::home_mount::HOME_DIR;

use super::HomeArchiveError;
use super::format::HomeOwnerPolicy;

/// Special mode bits forbidden on exported and imported Home entries (`setuid`, `setgid`).
pub(crate) const FORBIDDEN_MODE_BITS: u32 = 0o6000;
/// Permission bits preserved in Home archives (`rwxrwxrwx` + sticky bit).
pub(crate) const PRESERVED_MODE_MASK: u32 = 0o1777;

const EXCLUDED_EXACT_OR_SUBTREE: &[&[&str]] = &[
    &["lost+found"],
    &[".vm0", "guest-agent", "runs"],
    &[".codex", "auth.json"],
    &[".gemini", "antigravity-cli", "antigravity-oauth-token"],
];

/// Validate a Home-relative path (no root, no `.` / `..`, no empty or NUL components).
pub(crate) fn validate_home_relative_path(path: &Path) -> Result<PathBuf, HomeArchiveError> {
    let raw = path.as_os_str().as_bytes();
    if raw.is_empty() || raw.contains(&0) || raw.starts_with(b"/") || raw.ends_with(b"/") {
        return Err(HomeArchiveError::InvalidPath(format!(
            "invalid Home-relative path: {}",
            path.display()
        )));
    }
    let mut cleaned = PathBuf::new();
    let mut depth = 0usize;
    for component in path.components() {
        match component {
            Component::Normal(part) => {
                let bytes = part.as_bytes();
                if bytes.is_empty() || bytes.len() > 255 || bytes.contains(&b'/') {
                    return Err(HomeArchiveError::InvalidPath(format!(
                        "invalid path component in {}",
                        path.display()
                    )));
                }
                cleaned.push(part);
                depth += 1;
                if depth > 128 {
                    return Err(HomeArchiveError::InvalidPath(
                        "path nesting exceeds maximum depth".into(),
                    ));
                }
            }
            Component::CurDir
            | Component::ParentDir
            | Component::RootDir
            | Component::Prefix(_) => {
                return Err(HomeArchiveError::InvalidPath(format!(
                    "disallowed path component in {}",
                    path.display()
                )));
            }
        }
    }
    if cleaned.as_os_str().is_empty() {
        return Err(HomeArchiveError::InvalidPath(
            "empty Home-relative path".into(),
        ));
    }
    // Reject duplicate separators like `a//b`.
    if cleaned.as_os_str().as_bytes() != raw {
        return Err(HomeArchiveError::InvalidPath(format!(
            "non-canonical Home-relative path: {}",
            path.display()
        )));
    }
    Ok(cleaned)
}

/// Return true when `relative` is a forbidden managed runtime/credential/ext4 bookkeeping path.
#[must_use]
pub(crate) fn is_managed_excluded_path(relative: &Path) -> bool {
    let components: Vec<&[u8]> = relative
        .components()
        .filter_map(|component| match component {
            Component::Normal(part) => Some(part.as_bytes()),
            _ => None,
        })
        .collect();
    EXCLUDED_EXACT_OR_SUBTREE.iter().any(|prefix| {
        components.len() >= prefix.len()
            && components
                .iter()
                .zip(prefix.iter())
                .all(|(actual, expected)| *actual == expected.as_bytes())
    })
}

/// Return true when `relative` matches either a managed exclusion or a caller-excluded mount.
#[must_use]
pub(crate) fn is_excluded_for_export(relative: &Path, excluded_mounts: &BTreeSet<PathBuf>) -> bool {
    if is_managed_excluded_path(relative) {
        return true;
    }
    excluded_mounts
        .iter()
        .any(|mount| relative == mount || relative.starts_with(mount))
}

/// Normalize caller-supplied excluded mount paths (accepting either Home-relative or `/home/user/...`).
pub(crate) fn normalize_excluded_mounts(
    paths: &[PathBuf],
) -> Result<BTreeSet<PathBuf>, HomeArchiveError> {
    let home_root = Path::new(HOME_DIR);
    let mut normalized = BTreeSet::new();
    for path in paths {
        let relative = if path.is_absolute() {
            let Ok(stripped) = path.strip_prefix(home_root) else {
                continue;
            };
            if stripped.as_os_str().is_empty() {
                return Err(HomeArchiveError::InvalidInput(
                    "cannot exclude the entire Home root".into(),
                ));
            }
            stripped
        } else {
            path.as_path()
        };
        normalized.insert(validate_home_relative_path(relative)?);
    }
    Ok(normalized)
}

/// Validate a symlink target so it cannot escape the Guest Home root (`/home/user`).
///
/// Accepts:
/// - relative targets whose lexical resolution from `link_relative.parent()` stays within Home;
/// - absolute targets whose lexical resolution stays strictly within `/home/user` (required for
///   managed v4 links such as `.codex/memories -> /home/user/.agents/memory`).
///
/// Rejects empty targets, NUL bytes, targets longer than 4096 bytes, targets escaping `/home/user`,
/// and targets entering forbidden managed runtime/credential paths.
pub(crate) fn validate_symlink_target(
    link_relative: &Path,
    target: &OsStr,
) -> Result<(), HomeArchiveError> {
    let raw = target.as_bytes();
    if raw.is_empty() || raw.len() > 4096 || raw.contains(&0) {
        return Err(HomeArchiveError::InvalidLink(format!(
            "invalid symlink target on {}",
            link_relative.display()
        )));
    }
    let target_path = Path::new(target);
    let resolved_relative = if target_path.is_absolute() {
        resolve_absolute_inside_home(target_path).ok_or_else(|| {
            HomeArchiveError::InvalidLink(format!(
                "symlink {} escapes Home root",
                link_relative.display()
            ))
        })?
    } else {
        let parent = link_relative.parent().unwrap_or_else(|| Path::new(""));
        resolve_relative_inside_home(parent, target_path).ok_or_else(|| {
            HomeArchiveError::InvalidLink(format!(
                "relative symlink {} escapes Home root",
                link_relative.display()
            ))
        })?
    };

    if is_managed_excluded_path(&resolved_relative) {
        return Err(HomeArchiveError::ForbiddenPath(format!(
            "symlink {} targets excluded managed path",
            link_relative.display()
        )));
    }
    Ok(())
}

fn resolve_relative_inside_home(parent: &Path, target: &Path) -> Option<PathBuf> {
    let mut stack: Vec<&OsStr> = Vec::new();
    for component in parent.components() {
        match component {
            Component::Normal(part) => stack.push(part),
            Component::CurDir => {}
            _ => return None,
        }
    }
    for component in target.components() {
        match component {
            Component::CurDir => {}
            Component::Normal(part) => stack.push(part),
            Component::ParentDir => {
                stack.pop()?;
            }
            Component::RootDir | Component::Prefix(_) => return None,
        }
    }
    let mut resolved = PathBuf::new();
    for part in stack {
        resolved.push(part);
    }
    Some(resolved)
}

fn resolve_absolute_inside_home(target: &Path) -> Option<PathBuf> {
    let mut stack: Vec<&OsStr> = Vec::new();
    for component in target.components() {
        match component {
            Component::RootDir | Component::CurDir => {}
            Component::Normal(part) => stack.push(part),
            Component::ParentDir => {
                stack.pop()?;
            }
            Component::Prefix(_) => return None,
        }
    }
    if stack.len() < 2
        || stack.first().map(|s| s.as_bytes()) != Some(b"home")
        || stack.get(1).map(|s| s.as_bytes()) != Some(b"user")
    {
        return None;
    }
    let mut resolved = PathBuf::new();
    for part in stack.into_iter().skip(2) {
        resolved.push(part);
    }
    Some(resolved)
}

/// Validate POSIX mode bits (rejecting setuid/setgid) and ownership against `policy`.
pub(crate) fn check_mode_and_owner(
    path: &Path,
    mode: u32,
    uid: u32,
    gid: u32,
    policy: HomeOwnerPolicy,
) -> Result<u32, HomeArchiveError> {
    if mode & FORBIDDEN_MODE_BITS != 0 {
        return Err(HomeArchiveError::UnsupportedEntry(format!(
            "entry {} has forbidden setuid/setgid mode bits {:#o}",
            path.display(),
            mode & 0o7777
        )));
    }
    if uid != policy.uid || gid != policy.gid {
        return Err(HomeArchiveError::OwnershipMismatch {
            path: path.display().to_string(),
            expected_uid: policy.uid,
            expected_gid: policy.gid,
            actual_uid: uid,
            actual_gid: gid,
        });
    }
    Ok(mode & PRESERVED_MODE_MASK)
}
