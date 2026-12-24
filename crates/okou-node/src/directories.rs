use std::fs;
use std::io;
use std::path::{Component, Path, PathBuf};

use serde::Serialize;
use serde_json::{Value, json};

const DEFAULT_MAX_DIRECTORIES: usize = 200;

#[derive(Debug, Clone, Serialize)]
pub struct DirectoryError {
    pub code: String,
    pub message: String,
}

pub struct DirectoryBrowser {
    home: PathBuf,
    max_directories: usize,
}

impl DirectoryBrowser {
    pub fn new(home: PathBuf) -> Self {
        Self {
            home,
            max_directories: DEFAULT_MAX_DIRECTORIES,
        }
    }

    pub fn resolve_path(&self, raw: &str) -> Option<PathBuf> {
        if raw.is_empty() || raw.contains('\0') {
            return None;
        }
        let resolved = if raw == "~" {
            self.home.clone()
        } else if let Some(suffix) = raw.strip_prefix("~/") {
            let suffix = suffix.trim_start_matches('/');
            if suffix.is_empty() {
                self.home.clone()
            } else {
                self.home.join(suffix)
            }
        } else if raw.starts_with('/') {
            PathBuf::from(raw)
        } else {
            return None;
        };
        resolved.is_absolute().then_some(resolved)
    }

    pub fn list(&self, raw_path: Option<&str>) -> Result<Value, DirectoryError> {
        let default_root = normalize_lexical(&self.home);
        let home_str = default_root.to_string_lossy().to_string();
        let trimmed = raw_path.map(str::trim).unwrap_or("");
        if trimmed.contains('\0') {
            return Err(DirectoryError {
                code: "invalid_arguments".to_string(),
                message: "Directory path is invalid".to_string(),
            });
        }

        let expanded = if trimmed.is_empty() {
            default_root.clone()
        } else {
            self.resolve_path(trimmed).ok_or_else(|| DirectoryError {
                code: "invalid_arguments".to_string(),
                message: "Directory path must be absolute or start with ~".to_string(),
            })?
        };

        let resolved = normalize_lexical(&expanded);
        let resolved_str = resolved.to_string_lossy().to_string();

        let meta = match fs::metadata(&resolved) {
            Ok(meta) => meta,
            Err(err) => return Err(map_fs_error(&err, "Directory does not exist")),
        };
        if !meta.is_dir() {
            return Err(DirectoryError {
                code: "invalid_arguments".to_string(),
                message: "Path is not a directory".to_string(),
            });
        }

        let read_dir = match fs::read_dir(&resolved) {
            Ok(entries) => entries,
            Err(err) => return Err(map_fs_error(&err, "Unable to read directory")),
        };

        let mut entries: Vec<(String, String)> = Vec::new();
        for entry in read_dir.flatten() {
            let file_name = entry.file_name();
            let Some(name) = file_name.to_str() else {
                continue;
            };
            if name.is_empty() || name.starts_with('.') {
                continue;
            }
            let entry_path = entry.path();
            // Follow symlinks so symlinked directories appear.
            let Ok(target_meta) = fs::metadata(&entry_path) else {
                continue;
            };
            if !target_meta.is_dir() {
                continue;
            }
            let logical = normalize_lexical(&resolved.join(name));
            entries.push((name.to_string(), logical.to_string_lossy().to_string()));
        }

        entries.sort_by(|(a_name, _), (b_name, _)| {
            a_name
                .to_lowercase()
                .cmp(&b_name.to_lowercase())
                .then_with(|| a_name.cmp(b_name))
        });

        let truncated = entries.len() > self.max_directories;
        let visible: Vec<Value> = entries
            .into_iter()
            .take(self.max_directories)
            .map(|(name, path)| json!({ "name": name, "path": path }))
            .collect();

        let parent_path = if resolved_str == "/" {
            Value::Null
        } else {
            resolved
                .parent()
                .map(|p| Value::String(p.to_string_lossy().to_string()))
                .unwrap_or(Value::Null)
        };

        Ok(json!({
            "path": resolved_str,
            "parentPath": parent_path,
            "homePath": home_str,
            "directories": visible,
            "truncated": truncated,
        }))
    }
}

fn map_fs_error(err: &io::Error, not_found_message: &str) -> DirectoryError {
    match err.kind() {
        io::ErrorKind::PermissionDenied => DirectoryError {
            code: "permission_denied".to_string(),
            message: "Permission denied reading directory".to_string(),
        },
        io::ErrorKind::NotFound => DirectoryError {
            code: "invalid_arguments".to_string(),
            message: not_found_message.to_string(),
        },
        _ => DirectoryError {
            code: "invalid_arguments".to_string(),
            message: err.to_string(),
        },
    }
}

fn normalize_lexical(path: &Path) -> PathBuf {
    let mut normalized = PathBuf::new();
    for component in path.components() {
        match component {
            Component::Prefix(prefix) => normalized.push(prefix.as_os_str()),
            Component::RootDir => normalized.push(component.as_os_str()),
            Component::CurDir => {}
            Component::ParentDir => {
                normalized.pop();
            }
            Component::Normal(part) => normalized.push(part),
        }
    }
    if normalized.as_os_str().is_empty() {
        PathBuf::from("/")
    } else {
        normalized
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn lists_visible_subdirectories_sorted_and_expands_home() {
        let dir = tempfile::tempdir().unwrap();
        fs::create_dir(dir.path().join("beta")).unwrap();
        fs::create_dir(dir.path().join("Alpha")).unwrap();
        fs::create_dir(dir.path().join(".hidden")).unwrap();
        fs::write(dir.path().join("file.txt"), b"hi").unwrap();

        let browser = DirectoryBrowser::new(dir.path().to_path_buf());
        let result = browser.list(Some("~")).unwrap();
        let dirs = result.get("directories").and_then(Value::as_array).unwrap();
        let names: Vec<&str> = dirs
            .iter()
            .filter_map(|v| v.get("name").and_then(Value::as_str))
            .collect();
        assert_eq!(names, vec!["Alpha", "beta"]);
        assert_eq!(
            result.get("truncated").and_then(Value::as_bool),
            Some(false)
        );
    }

    #[test]
    fn rejects_relative_paths() {
        let dir = tempfile::tempdir().unwrap();
        let browser = DirectoryBrowser::new(dir.path().to_path_buf());
        let err = browser.list(Some("relative/path")).unwrap_err();
        assert_eq!(err.code, "invalid_arguments");
    }

    #[test]
    fn resolves_home_and_absolute_paths() {
        let dir = tempfile::tempdir().unwrap();
        let browser = DirectoryBrowser::new(dir.path().to_path_buf());
        assert_eq!(browser.resolve_path("~"), Some(dir.path().to_path_buf()));
        assert_eq!(browser.resolve_path("~/"), Some(dir.path().to_path_buf()));
        assert_eq!(
            browser.resolve_path("~/Code/project"),
            Some(dir.path().join("Code/project"))
        );
        assert_eq!(
            browser.resolve_path("~//Code/project"),
            Some(dir.path().join("Code/project"))
        );
        assert_eq!(
            browser.resolve_path("/var/tmp/project"),
            Some(PathBuf::from("/var/tmp/project"))
        );
        assert_eq!(browser.resolve_path(""), None);
        assert_eq!(browser.resolve_path("relative/path"), None);
        assert_eq!(browser.resolve_path("~other/project"), None);
        assert_eq!(browser.resolve_path("~/bad\0path"), None);
    }
}
