use std::collections::{BTreeMap, BTreeSet};
use std::fmt::Display;
use std::fs;
use std::path::{Component, Path, PathBuf};
use std::process::ExitCode;

use toml_edit::{Document, Item, Key, TableLike};

const DEPENDENCY_SECTIONS: [(&str, Option<&str>); 5] = [
    ("dependencies", None),
    ("dev-dependencies", None),
    ("build-dependencies", None),
    ("dev_dependencies", Some("dev-dependencies")),
    ("build_dependencies", Some("build-dependencies")),
];

struct MemberManifest {
    relative_path: String,
    document: Document<String>,
    has_non_empty_default_feature: bool,
}

struct ManifestCheck<'a> {
    relative_path: &'a str,
    source: &'a str,
    violations: &'a mut Vec<String>,
}

impl ManifestCheck<'_> {
    fn push(&mut self, line: usize, message: impl Display) {
        self.violations
            .push(format!("{}:{line}: {message}", self.relative_path));
    }

    fn entry_line(&self, table: &dyn TableLike, key_name: &str, item: &Item) -> usize {
        table
            .get_key_value(key_name)
            .and_then(|(key, value)| self.key_or_item_line(key, value))
            .or_else(|| item.span().map(|span| line_number(self.source, span.start)))
            .unwrap_or(1)
    }

    fn key_or_item_line(&self, key: &Key, item: &Item) -> Option<usize> {
        key.span()
            .or_else(|| item.span())
            .map(|span| line_number(self.source, span.start))
    }
}

pub fn check(repository_root: &Path) -> Result<ExitCode, String> {
    let workspace_dir = repository_root.join("crates");
    let root_relative = "crates/Cargo.toml";
    let root_path = repository_root.join(root_relative);

    let root_source = fs::read_to_string(&root_path)
        .map_err(|error| format!("failed to read {root_relative}: {error}"))?;
    let root_document = Document::parse(root_source)
        .map_err(|error| format!("failed to parse {root_relative}: {error}"))?;

    let workspace_table = root_document
        .get("workspace")
        .and_then(Item::as_table_like)
        .ok_or_else(|| format!("{root_relative} must define a [workspace] table"))?;

    let member_dirs = parse_workspace_members(root_relative, workspace_table)?;
    let mut members = BTreeMap::new();

    for member_dir in &member_dirs {
        let manifest_relative = format!("crates/{}/Cargo.toml", member_dir.display());
        let manifest_path = workspace_dir.join(member_dir).join("Cargo.toml");
        let source = fs::read_to_string(&manifest_path)
            .map_err(|error| format!("failed to read {manifest_relative}: {error}"))?;
        let document = Document::parse(source)
            .map_err(|error| format!("failed to parse {manifest_relative}: {error}"))?;
        let has_non_empty_default_feature =
            member_has_non_empty_default_feature(&manifest_relative, &document)?;

        members.insert(
            member_dir.clone(),
            MemberManifest {
                relative_path: manifest_relative,
                document,
                has_non_empty_default_feature,
            },
        );
    }

    let mut violations = Vec::new();

    let workspace_deps = workspace_table
        .get("dependencies")
        .and_then(Item::as_table_like)
        .ok_or_else(|| format!("{root_relative} must define a [workspace.dependencies] table"))?;

    let mut root_check = ManifestCheck {
        relative_path: root_relative,
        source: root_document.raw(),
        violations: &mut violations,
    };
    check_workspace_dependencies(&mut root_check, workspace_deps, &members);

    for member_dir in &member_dirs {
        if let Some(member) = members.get(member_dir) {
            check_member_manifest(member, &mut violations)?;
        }
    }

    if violations.is_empty() {
        return Ok(ExitCode::SUCCESS);
    }

    eprintln!(
        "Cargo workspace dependency policy violations found. Declare external dependencies in \
         crates/Cargo.toml [workspace.dependencies] with `default-features = false` and no \
         `features`, then inherit them with `workspace = true` and select features per crate:"
    );
    for violation in violations {
        eprintln!("{violation}");
    }

    Ok(ExitCode::FAILURE)
}

fn parse_workspace_members(
    root_relative: &str,
    workspace_table: &dyn TableLike,
) -> Result<Vec<PathBuf>, String> {
    let members_array = workspace_table
        .get("members")
        .and_then(Item::as_array)
        .ok_or_else(|| format!("{root_relative} must define a [workspace].members array"))?;

    if members_array.is_empty() {
        return Err(format!(
            "{root_relative} [workspace].members must not be empty"
        ));
    }

    let mut member_dirs = Vec::with_capacity(members_array.len());
    let mut seen = BTreeSet::new();

    for value in members_array {
        let member = value.as_str().ok_or_else(|| {
            format!("{root_relative} [workspace].members entries must be strings")
        })?;
        let normalized = normalize_member_path(member).ok_or_else(|| {
            format!(
                "{root_relative} contains unsupported or unsafe [workspace].members entry `{member}`"
            )
        })?;
        if seen.insert(normalized.clone()) {
            member_dirs.push(normalized);
        }
    }

    Ok(member_dirs)
}

fn normalize_member_path(raw: &str) -> Option<PathBuf> {
    if raw.is_empty() || raw.contains(['*', '?', '[', ']']) {
        return None;
    }

    let path = Path::new(raw);
    if path.is_absolute() {
        return None;
    }

    let mut normalized = PathBuf::new();
    for component in path.components() {
        match component {
            Component::Normal(part) => normalized.push(part),
            Component::CurDir
            | Component::ParentDir
            | Component::RootDir
            | Component::Prefix(_) => return None,
        }
    }

    if normalized.as_os_str().is_empty() {
        None
    } else {
        Some(normalized)
    }
}

fn normalize_relative_path(raw: &str) -> Option<PathBuf> {
    if raw.is_empty() {
        return None;
    }

    let path = Path::new(raw);
    if path.is_absolute() {
        return None;
    }

    let mut normalized = PathBuf::new();
    for component in path.components() {
        match component {
            Component::Normal(part) => normalized.push(part),
            Component::CurDir => {}
            Component::ParentDir => {
                if !normalized.pop() {
                    return None;
                }
            }
            Component::RootDir | Component::Prefix(_) => return None,
        }
    }

    if normalized.as_os_str().is_empty() {
        None
    } else {
        Some(normalized)
    }
}

fn member_has_non_empty_default_feature(
    manifest_relative: &str,
    document: &Document<String>,
) -> Result<bool, String> {
    let Some(features_item) = document.get("features") else {
        return Ok(false);
    };
    let features_table = features_item
        .as_table_like()
        .ok_or_else(|| format!("{manifest_relative} [features] must be a table"))?;

    let Some(default_item) = features_table.get("default") else {
        return Ok(false);
    };
    let default_array = default_item
        .as_array()
        .ok_or_else(|| format!("{manifest_relative} [features].default must be an array"))?;

    Ok(!default_array.is_empty())
}

fn check_workspace_dependencies(
    check: &mut ManifestCheck<'_>,
    workspace_deps: &dyn TableLike,
    members: &BTreeMap<PathBuf, MemberManifest>,
) {
    for (dep_name, dep_item) in workspace_deps.iter() {
        let dep_line = check.entry_line(workspace_deps, dep_name, dep_item);

        let Some(dep_table) = dep_item.as_table_like() else {
            check.push(
                dep_line,
                format_args!(
                    "workspace dependency `{dep_name}` must be a table with \
                     `default-features = false`"
                ),
            );
            continue;
        };

        if let Some((key, item)) = dep_table.get_key_value("features") {
            let line = check.key_or_item_line(key, item).unwrap_or(dep_line);
            check.push(
                line,
                format_args!(
                    "workspace dependency `{dep_name}` must not set `features`; select features \
                     in each consuming crate"
                ),
            );
        }

        let has_deprecated_default_features =
            if let Some((key, item)) = dep_table.get_key_value("default_features") {
                let line = check.key_or_item_line(key, item).unwrap_or(dep_line);
                check.push(
                    line,
                    format_args!(
                        "workspace dependency `{dep_name}` uses deprecated `default_features`; \
                         use `default-features = false`"
                    ),
                );
                true
            } else {
                false
            };

        if let Some((path_key, path_item)) = dep_table.get_key_value("path") {
            let Some(path_str) = path_item.as_str() else {
                let line = check
                    .key_or_item_line(path_key, path_item)
                    .unwrap_or(dep_line);
                check.push(
                    line,
                    format_args!("workspace dependency `{dep_name}` has a non-string `path`"),
                );
                continue;
            };

            let internal_member =
                normalize_relative_path(path_str).and_then(|normalized| members.get(&normalized));

            match internal_member {
                Some(member) => {
                    if let Some((key, item)) = dep_table.get_key_value("default-features") {
                        if item.as_bool() != Some(false) {
                            let line = check.key_or_item_line(key, item).unwrap_or(dep_line);
                            check.push(
                                line,
                                format_args!(
                                    "workspace dependency `{dep_name}` must not enable \
                                     `default-features`"
                                ),
                            );
                        }
                    } else if member.has_non_empty_default_feature
                        && !has_deprecated_default_features
                    {
                        check.push(
                            dep_line,
                            format_args!(
                                "workspace path dependency `{dep_name}` points to `{}` which \
                                 defines non-empty default features; set \
                                 `default-features = false`",
                                member.relative_path
                            ),
                        );
                    }
                }
                None => {
                    check_requires_default_features_false(
                        check,
                        dep_name,
                        dep_line,
                        dep_table,
                        has_deprecated_default_features,
                        "non-member path workspace dependency",
                    );
                }
            }
        } else {
            check_requires_default_features_false(
                check,
                dep_name,
                dep_line,
                dep_table,
                has_deprecated_default_features,
                "external workspace dependency",
            );
        }
    }
}

fn check_requires_default_features_false(
    check: &mut ManifestCheck<'_>,
    dep_name: &str,
    dep_line: usize,
    dep_table: &dyn TableLike,
    has_deprecated_default_features: bool,
    kind_label: &str,
) {
    if let Some((key, item)) = dep_table.get_key_value("default-features") {
        if item.as_bool() != Some(false) {
            let line = check.key_or_item_line(key, item).unwrap_or(dep_line);
            check.push(
                line,
                format_args!("{kind_label} `{dep_name}` must set `default-features = false`"),
            );
        }
    } else if !has_deprecated_default_features {
        check.push(
            dep_line,
            format_args!("{kind_label} `{dep_name}` must set `default-features = false`"),
        );
    }
}

fn check_member_manifest(
    member: &MemberManifest,
    violations: &mut Vec<String>,
) -> Result<(), String> {
    let mut check = ManifestCheck {
        relative_path: &member.relative_path,
        source: member.document.raw(),
        violations,
    };

    check_member_dependency_sections(&mut check, member.document.as_table(), None)?;

    if let Some(target_item) = member.document.get("target") {
        let target_table = target_item
            .as_table_like()
            .ok_or_else(|| format!("{} [target] must be a table", member.relative_path))?;

        for (target_cfg, cfg_item) in target_table.iter() {
            let cfg_table = cfg_item.as_table_like().ok_or_else(|| {
                format!(
                    "{} [target.{target_cfg}] must be a table",
                    member.relative_path
                )
            })?;

            check_member_dependency_sections(&mut check, cfg_table, Some(target_cfg))?;
        }
    }

    Ok(())
}

fn check_member_dependency_sections(
    check: &mut ManifestCheck<'_>,
    container: &dyn TableLike,
    target_cfg: Option<&str>,
) -> Result<(), String> {
    for (section, canonical) in DEPENDENCY_SECTIONS {
        let Some((section_key, section_item)) = container.get_key_value(section) else {
            continue;
        };

        let section_label = match target_cfg {
            Some(cfg) => format!("target.{cfg}.{section}"),
            None => section.to_owned(),
        };

        if let Some(canonical_section) = canonical {
            let line = check
                .key_or_item_line(section_key, section_item)
                .unwrap_or(1);
            check.push(
                line,
                format_args!(
                    "[{section_label}] uses deprecated `{section}`; use `{canonical_section}`"
                ),
            );
        }

        check_member_dependency_section(check, &section_label, section_item)?;
    }

    Ok(())
}

fn check_member_dependency_section(
    check: &mut ManifestCheck<'_>,
    section_label: &str,
    section_item: &Item,
) -> Result<(), String> {
    let deps_table = section_item
        .as_table_like()
        .ok_or_else(|| format!("{} [{section_label}] must be a table", check.relative_path))?;

    for (dep_name, dep_item) in deps_table.iter() {
        let dep_line = check.entry_line(deps_table, dep_name, dep_item);

        let Some(dep_table) = dep_item.as_table_like() else {
            check.push(
                dep_line,
                format_args!(
                    "[{section_label}] dependency `{dep_name}` must inherit from \
                     [workspace.dependencies] via `workspace = true`"
                ),
            );
            continue;
        };

        match dep_table.get_key_value("workspace") {
            Some((_, item)) if item.as_bool() == Some(true) => {}
            Some((key, item)) => {
                let line = check.key_or_item_line(key, item).unwrap_or(dep_line);
                check.push(
                    line,
                    format_args!(
                        "[{section_label}] dependency `{dep_name}` must inherit from \
                         [workspace.dependencies] via `workspace = true`"
                    ),
                );
            }
            None => {
                check.push(
                    dep_line,
                    format_args!(
                        "[{section_label}] dependency `{dep_name}` must inherit from \
                         [workspace.dependencies] via `workspace = true`"
                    ),
                );
            }
        }

        if let Some((key, item)) = dep_table.get_key_value("default-features") {
            let line = check.key_or_item_line(key, item).unwrap_or(dep_line);
            check.push(
                line,
                format_args!(
                    "[{section_label}] dependency `{dep_name}` must not set `default-features`; \
                     configure `default-features = false` in [workspace.dependencies] and select \
                     `features` in the crate manifest"
                ),
            );
        }

        if let Some((key, item)) = dep_table.get_key_value("default_features") {
            let line = check.key_or_item_line(key, item).unwrap_or(dep_line);
            check.push(
                line,
                format_args!(
                    "[{section_label}] dependency `{dep_name}` must not set `default_features`; \
                     configure `default-features = false` in [workspace.dependencies] and select \
                     `features` in the crate manifest"
                ),
            );
        }
    }

    Ok(())
}

fn line_number(source: &str, byte_offset: usize) -> usize {
    let prefix = source.get(..byte_offset).unwrap_or(source);
    prefix.bytes().filter(|&byte| byte == b'\n').count() + 1
}
