use std::path::PathBuf;
#[cfg(any(test, not(target_os = "android")))]
use std::{fs, io, path::Component};

use serde::{Deserialize, Serialize};
use serde_json::{Value, json};

const MAX_DIRECTORIES: usize = 200;

// Only the Android virtual root has display names distinct from path segments.
#[derive(Deserialize)]
#[serde(untagged)]
enum Candidate {
    Name(String),
    Mount { name: String, mount: String },
}

impl Candidate {
    fn name(&self) -> &str {
        match self {
            Self::Name(name) | Self::Mount { name, .. } => name,
        }
    }

    fn segment(&self) -> &str {
        match self {
            Self::Name(name) => name,
            Self::Mount { mount, .. } => mount,
        }
    }
}

/// Storage supplies addressable directories within its scan budget. The picker
/// applies the same visibility, ordering and response limit on every host.
#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
pub struct DirectoryListing {
    path: String,
    home_path: String,
    directories: Vec<Candidate>,
    truncated: bool,
}

impl DirectoryListing {
    pub fn into_json(mut self) -> Value {
        #[derive(Serialize)]
        struct Directory<'a> {
            name: &'a str,
            path: String,
        }

        self.directories
            .retain(|entry| !entry.segment().starts_with('.'));
        // A stable case-insensitive sort keeps exact names and IDs as tie breakers.
        self.directories
            .sort_unstable_by(|a, b| (a.name(), a.segment()).cmp(&(b.name(), b.segment())));
        self.directories
            .sort_by_cached_key(|entry| entry.name().to_lowercase());
        let truncated = self.truncated || self.directories.len() > MAX_DIRECTORIES;
        self.directories.truncate(MAX_DIRECTORIES);
        let prefix = self.path.trim_end_matches('/');
        let directories: Vec<_> = self
            .directories
            .iter()
            .map(|entry| Directory {
                name: entry.name(),
                path: format!("{prefix}/{}", entry.segment()),
            })
            .collect();
        let parent = match self.path.rsplit_once('/') {
            Some(("", "")) | None => None,
            Some(("", _)) => Some("/"),
            Some((parent, _)) => Some(parent),
        };
        json!({
            "path": self.path,
            "parentPath": parent,
            "homePath": self.home_path,
            "directories": directories,
            "truncated": truncated,
        })
    }
}

pub struct DirectoryBrowser {
    home: PathBuf,
}

impl DirectoryBrowser {
    pub fn new(home: PathBuf) -> Self {
        // HOME may end in a separator. Keep it out of the picker's parent
        // calculation without resolving symlinks or collapsing "..".
        Self {
            home: home.components().collect(),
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

    #[cfg(any(test, not(target_os = "android")))]
    pub(crate) fn list(&self, mut path: PathBuf) -> io::Result<Value> {
        fn wire_path(path: PathBuf) -> io::Result<String> {
            path.into_os_string().into_string().map_err(|_| {
                io::Error::new(io::ErrorKind::InvalidData, "Directory path is not UTF-8")
            })
        }

        // A configured home (unlike a wire address) can contain "..".
        // Resolve just that prefix so paths stay usable and links below
        // home keep their names in the picker.
        let mut home = self.home.clone();
        if home.components().any(|part| part == Component::ParentDir) {
            home = home.canonicalize()?;
            if let Ok(relative) = path.strip_prefix(&self.home) {
                path = home.join(relative).components().collect();
            }
        }

        let mut directories = Vec::new();
        let mut truncated = false;
        for entry in fs::read_dir(&path)? {
            let Ok(entry) = entry else {
                truncated = true;
                continue;
            };
            // Only symlinked directories need a separate metadata lookup.
            let kind = entry.file_type().and_then(|kind| {
                if kind.is_symlink() {
                    fs::metadata(entry.path()).map(|m| m.file_type())
                } else {
                    Ok(kind)
                }
            });
            let Ok(kind) = kind else {
                truncated = true;
                continue;
            };
            if !kind.is_dir() {
                continue;
            }
            let Ok(name) = entry.file_name().into_string() else {
                truncated = true;
                continue;
            };
            directories.push(Candidate::Name(name));
        }
        Ok(DirectoryListing {
            path: wire_path(path)?,
            home_path: wire_path(home)?,
            directories,
            truncated,
        }
        .into_json())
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

        let browser = DirectoryBrowser::new(dir.path().join(""));
        let result = browser.list(browser.resolve_path("~").unwrap()).unwrap();
        assert_eq!(result["path"], dir.path().to_str().unwrap());
        assert_eq!(result["homePath"], result["path"]);
        assert_eq!(
            result["parentPath"],
            dir.path().parent().unwrap().to_str().unwrap()
        );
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
    fn picker_returns_reusable_paths_for_a_home_with_parent_components() {
        let dir = tempfile::tempdir().unwrap();
        let home = dir.path().join("actual");
        fs::create_dir_all(home.join("nested")).unwrap();
        std::os::unix::fs::symlink(home.join("nested"), dir.path().join("link")).unwrap();
        let browser = DirectoryBrowser::new(dir.path().join("link/.."));
        let listing = browser.list(browser.resolve_path("~").unwrap()).unwrap();
        let expected = home.canonicalize().unwrap();
        assert_eq!(listing["homePath"], expected.to_str().unwrap());
        assert_eq!(listing["path"], listing["homePath"]);
        assert_eq!(
            listing["directories"][0]["path"],
            expected.join("nested").to_str().unwrap()
        );
    }

    #[test]
    fn picker_preserves_exact_names_and_partial_scans_below_the_limit() {
        let listing: DirectoryListing = serde_json::from_value(json!({
            "path": "/f1/Reports", "homePath": "/", "directories": [".private", " A+B "],
            "truncated": true,
        }))
        .unwrap();
        assert_eq!(
            listing.into_json(),
            json!({
                "path": "/f1/Reports", "parentPath": "/f1", "homePath": "/",
                "directories": [{"name": " A+B ", "path": "/f1/Reports/ A+B "}],
                "truncated": true,
            })
        );
    }

    #[test]
    fn picker_sorts_before_limiting_and_keeps_mounts_distinct() {
        let mut candidates: Vec<_> = (0..MAX_DIRECTORIES)
            .map(|i| json!({"name": format!("Z{i}"), "mount": format!("z{i}")}))
            .collect();
        for (name, mount) in [
            ("alpha", "m1"),
            ("Alpha", "m3"),
            ("Alpha", "m2"),
            (".Shared", "m4"),
        ] {
            candidates.push(json!({"name": name, "mount": mount}));
        }
        let listing: DirectoryListing = serde_json::from_value(json!({
            "path": "/", "homePath": "/", "directories": candidates, "truncated": false,
        }))
        .unwrap();
        let result = listing.into_json();
        let entries = result["directories"].as_array().unwrap();
        assert_eq!(entries.len(), MAX_DIRECTORIES);
        assert_eq!(
            entries
                .iter()
                .take(4)
                .map(|entry| entry["path"].as_str().unwrap())
                .collect::<Vec<_>>(),
            ["/m4", "/m2", "/m3", "/m1"]
        );
        assert_eq!(result["truncated"], true);
        assert!(result["parentPath"].is_null());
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
