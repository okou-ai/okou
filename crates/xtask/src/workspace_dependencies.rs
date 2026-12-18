use std::collections::{BTreeMap, BTreeSet};
use std::fs;
use std::path::{Component, Path, PathBuf};
use std::process::ExitCode;

use toml_edit::{Document, Item, Key, TableLike};

const DEPENDENCY_SECTIONS: [&str; 3] = ["dependencies", "dev-dependencies", "build-dependencies"];

struct MemberManifest {
    relative_path: String,
    document: Document<String>,
    has_non_empty_default_feature: bool,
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

    check_workspace_dependencies(
        root_relative,
        root_document.raw(),
        workspace_deps,
        &members,
        &mut violations,
    );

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
    root_relative: &str,
    root_source: &str,
    workspace_deps: &dyn TableLike,
    members: &BTreeMap<PathBuf, MemberManifest>,
    violations: &mut Vec<String>,
) {
    for (dep_name, dep_item) in workspace_deps.iter() {
        let dep_line = entry_line(root_source, workspace_deps, dep_name, dep_item);

        let Some(dep_table) = dep_item.as_table_like() else {
            violations.push(format!(
                "{root_relative}:{dep_line}: workspace dependency `{dep_name}` must be a table \
                 with `default-features = false`"
            ));
            continue;
        };

        if let Some((key, item)) = dep_table.get_key_value("features") {
            let line = key_or_item_line(root_source, key, item).unwrap_or(dep_line);
            violations.push(format!(
                "{root_relative}:{line}: workspace dependency `{dep_name}` must not set \
                 `features`; select features in each consuming crate"
            ));
        }

        let has_deprecated_default_features =
            if let Some((key, item)) = dep_table.get_key_value("default_features") {
                let line = key_or_item_line(root_source, key, item).unwrap_or(dep_line);
                violations.push(format!(
                    "{root_relative}:{line}: workspace dependency `{dep_name}` uses deprecated \
                     `default_features`; use `default-features = false`"
                ));
                true
            } else {
                false
            };

        if let Some((path_key, path_item)) = dep_table.get_key_value("path") {
            let Some(path_str) = path_item.as_str() else {
                let line = key_or_item_line(root_source, path_key, path_item).unwrap_or(dep_line);
                violations.push(format!(
                    "{root_relative}:{line}: workspace dependency `{dep_name}` has a non-string \
                     `path`"
                ));
                continue;
            };

            let internal_member =
                normalize_relative_path(path_str).and_then(|normalized| members.get(&normalized));

            match internal_member {
                Some(member) => {
                    if let Some((key, item)) = dep_table.get_key_value("default-features") {
                        if item.as_bool() != Some(false) {
                            let line = key_or_item_line(root_source, key, item).unwrap_or(dep_line);
                            violations.push(format!(
                                "{root_relative}:{line}: workspace dependency `{dep_name}` must \
                                 not enable `default-features`"
                            ));
                        }
                    } else if member.has_non_empty_default_feature
                        && !has_deprecated_default_features
                    {
                        violations.push(format!(
                            "{root_relative}:{dep_line}: workspace path dependency `{dep_name}` \
                             points to `{}` which defines non-empty default features; set \
                             `default-features = false`",
                            member.relative_path
                        ));
                    }
                }
                None => {
                    check_requires_default_features_false(
                        root_relative,
                        root_source,
                        dep_name,
                        dep_line,
                        dep_table,
                        has_deprecated_default_features,
                        "non-member path workspace dependency",
                        violations,
                    );
                }
            }
        } else {
            check_requires_default_features_false(
                root_relative,
                root_source,
                dep_name,
                dep_line,
                dep_table,
                has_deprecated_default_features,
                "external workspace dependency",
                violations,
            );
        }
    }
}

#[allow(clippy::too_many_arguments)]
fn check_requires_default_features_false(
    root_relative: &str,
    root_source: &str,
    dep_name: &str,
    dep_line: usize,
    dep_table: &dyn TableLike,
    has_deprecated_default_features: bool,
    kind_label: &str,
    violations: &mut Vec<String>,
) {
    if let Some((key, item)) = dep_table.get_key_value("default-features") {
        if item.as_bool() != Some(false) {
            let line = key_or_item_line(root_source, key, item).unwrap_or(dep_line);
            violations.push(format!(
                "{root_relative}:{line}: {kind_label} `{dep_name}` must set \
                 `default-features = false`"
            ));
        }
    } else if !has_deprecated_default_features {
        violations.push(format!(
            "{root_relative}:{dep_line}: {kind_label} `{dep_name}` must set \
             `default-features = false`"
        ));
    }
}

fn check_member_manifest(
    member: &MemberManifest,
    violations: &mut Vec<String>,
) -> Result<(), String> {
    for section in DEPENDENCY_SECTIONS {
        if let Some(section_item) = member.document.get(section) {
            check_member_dependency_section(
                &member.relative_path,
                member.document.raw(),
                section,
                section_item,
                violations,
            )?;
        }
    }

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

            for section in DEPENDENCY_SECTIONS {
                if let Some(section_item) = cfg_table.get(section) {
                    let section_label = format!("target.{target_cfg}.{section}");
                    check_member_dependency_section(
                        &member.relative_path,
                        member.document.raw(),
                        &section_label,
                        section_item,
                        violations,
                    )?;
                }
            }
        }
    }

    Ok(())
}

fn check_member_dependency_section(
    manifest_relative: &str,
    source: &str,
    section_label: &str,
    section_item: &Item,
    violations: &mut Vec<String>,
) -> Result<(), String> {
    let deps_table = section_item
        .as_table_like()
        .ok_or_else(|| format!("{manifest_relative} [{section_label}] must be a table"))?;

    for (dep_name, dep_item) in deps_table.iter() {
        let dep_line = entry_line(source, deps_table, dep_name, dep_item);

        let Some(dep_table) = dep_item.as_table_like() else {
            violations.push(format!(
                "{manifest_relative}:{dep_line}: [{section_label}] dependency `{dep_name}` must \
                 inherit from [workspace.dependencies] via `workspace = true`"
            ));
            continue;
        };

        match dep_table.get_key_value("workspace") {
            Some((_, item)) if item.as_bool() == Some(true) => {}
            Some((key, item)) => {
                let line = key_or_item_line(source, key, item).unwrap_or(dep_line);
                violations.push(format!(
                    "{manifest_relative}:{line}: [{section_label}] dependency `{dep_name}` must \
                     inherit from [workspace.dependencies] via `workspace = true`"
                ));
            }
            None => {
                violations.push(format!(
                    "{manifest_relative}:{dep_line}: [{section_label}] dependency `{dep_name}` \
                     must inherit from [workspace.dependencies] via `workspace = true`"
                ));
            }
        }

        if let Some((key, item)) = dep_table.get_key_value("default-features") {
            let line = key_or_item_line(source, key, item).unwrap_or(dep_line);
            violations.push(format!(
                "{manifest_relative}:{line}: [{section_label}] dependency `{dep_name}` must not \
                 set `default-features`; configure `default-features = false` in \
                 [workspace.dependencies] and select `features` in the crate manifest"
            ));
        }

        if let Some((key, item)) = dep_table.get_key_value("default_features") {
            let line = key_or_item_line(source, key, item).unwrap_or(dep_line);
            violations.push(format!(
                "{manifest_relative}:{line}: [{section_label}] dependency `{dep_name}` must not \
                 set `default_features`; configure `default-features = false` in \
                 [workspace.dependencies] and select `features` in the crate manifest"
            ));
        }
    }

    Ok(())
}

fn entry_line(source: &str, table: &dyn TableLike, key_name: &str, item: &Item) -> usize {
    table
        .get_key_value(key_name)
        .and_then(|(key, value)| key_or_item_line(source, key, value))
        .or_else(|| item.span().map(|span| line_number(source, span.start)))
        .unwrap_or(1)
}

fn key_or_item_line(source: &str, key: &Key, item: &Item) -> Option<usize> {
    key.span()
        .or_else(|| item.span())
        .map(|span| line_number(source, span.start))
}

fn line_number(source: &str, byte_offset: usize) -> usize {
    let prefix = source.get(..byte_offset).unwrap_or(source);
    prefix.bytes().filter(|&byte| byte == b'\n').count() + 1
}
