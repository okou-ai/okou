//! Grok folds runs of hyphens in slash commands. Okou Skill names are exact.

use std::borrow::Cow;
use std::collections::{BTreeMap, HashMap};
use std::fs;
use std::io;
use std::os::unix::fs::symlink;
use std::path::Path;

use guest_contracts::runtime_paths::ensure_dir;
use guest_contracts::storage_manifest::SHARED_SKILLS_DIR;

#[derive(Default)]
pub(super) struct SkillCommands(HashMap<String, String>);

impl SkillCommands {
    pub(super) fn prepare(home: &Path, grok_home: &Path) -> io::Result<Self> {
        let root = home.join(SHARED_SKILLS_DIR);
        let entries = match fs::read_dir(&root) {
            Ok(entries) => entries,
            Err(error) if error.kind() == io::ErrorKind::NotFound => return Ok(Self::default()),
            Err(error) => return Err(error),
        };
        let mut groups = BTreeMap::<String, Vec<String>>::new();
        for entry in entries {
            let entry = entry?;
            let Ok(name) = entry.file_name().into_string() else {
                continue;
            };
            if !name.contains('-') || !entry.file_type()?.is_dir() {
                continue;
            }
            let key = name
                .split('-')
                .filter(|s| !s.is_empty())
                .collect::<Vec<_>>()
                .join("-");
            groups.entry(key).or_default().push(name);
        }

        let mut commands = HashMap::new();
        let links = grok_home.join("skills");
        let mut aliases = (0_u64..)
            .map(|i| format!("okou-{i:016x}"))
            .filter(|alias| !groups.contains_key(alias));
        for (key, names) in &groups {
            if matches!(names.as_slice(), [name] if name == key) {
                continue;
            }
            let mut mounted = Vec::new();
            for name in names {
                match fs::symlink_metadata(root.join(name).join("SKILL.md")) {
                    Ok(meta) if meta.is_file() => mounted.push(name),
                    Ok(_) => {}
                    Err(error) if error.kind() == io::ErrorKind::NotFound => {}
                    Err(error) => return Err(error),
                }
            }
            if let [name] = mounted.as_slice() {
                if *name != key {
                    commands.insert((*name).clone(), key.clone());
                }
            } else if !mounted.is_empty() {
                // Grok 1.0.122 uses the frontmatter key for the first directory
                // in lexical order, then the directory name for duplicates.
                // Link whole packages so Grok also resolves relative files.
                ensure_dir(&links)?;
                mounted.sort_unstable_by_key(|name| (name.len(), *name));
                for (index, (name, alias)) in mounted.into_iter().zip(&mut aliases).enumerate() {
                    symlink(root.join(name), links.join(&alias))?;
                    let command = if index == 0 { key.clone() } else { alias };
                    commands.insert(name.clone(), command);
                }
            }
        }
        Ok(Self(commands))
    }

    pub(super) fn resolve<'a>(&self, text: &'a str) -> Cow<'a, str> {
        let Some((prefix, command)) = text.split_once('/').filter(|(s, _)| s.trim().is_empty())
        else {
            return Cow::Borrowed(text);
        };
        let (name, args) =
            command.split_at(command.find(char::is_whitespace).unwrap_or(command.len()));
        match self.0.get(name) {
            Some(key) => Cow::Owned(format!("{prefix}/user:{key}{args}")),
            None => Cow::Borrowed(text),
        }
    }
}

#[cfg(test)]
mod tests {
    use super::*;

    #[test]
    fn only_translates_the_leading_exact_mounted_command() -> io::Result<()> {
        let home = tempfile::tempdir()?;
        let grok = home.path().join("grok");
        let input = "/demo---run--now";
        let empty = SkillCommands::prepare(home.path(), &grok)?;
        assert_eq!(empty.resolve(input), input);
        let root = home.path().join(SHARED_SKILLS_DIR);
        for name in ["demo---run--now", "ordinary-skill"] {
            let dir = root.join(name);
            fs::create_dir_all(&dir)?;
            fs::write(dir.join("SKILL.md"), name)?;
        }
        fs::create_dir(root.join("demo-run-now"))?;
        let skills = SkillCommands::prepare(home.path(), &grok)?;
        assert_eq!(skills.resolve(input), "/user:demo-run-now");
        assert_eq!(
            skills.resolve("  /demo---run--now\t#123 --keep a--b\nnext /demo---run--now"),
            "  /user:demo-run-now\t#123 --keep a--b\nnext /demo---run--now"
        );
        for text in [
            "/ordinary-skill a--b",
            "/demo--run-now",
            "/demo-run-now",
            "/demo---run--now-extra",
            "/user:demo-run-now",
            "Discuss /demo---run--now",
        ] {
            assert_eq!(skills.resolve(text), text);
        }
        Ok(())
    }

    #[test]
    fn duplicate_aliases_cannot_shadow_an_existing_command() -> io::Result<()> {
        let home = tempfile::tempdir()?;
        let grok = home.path().join("grok");
        let root = home.path().join(SHARED_SKILLS_DIR);
        for name in ["okou-0000000000000001", "a--b", "a---b", "a-b"] {
            let dir = root.join(name);
            fs::create_dir_all(&dir)?;
            fs::write(dir.join("SKILL.md"), name)?;
        }
        let skills = SkillCommands::prepare(home.path(), &grok)?;
        assert_eq!(skills.resolve("/a-b"), "/user:a-b");
        for name in ["a--b", "a---b"] {
            let command = skills.resolve(&format!("/{name}")).into_owned();
            let alias = command.strip_prefix("/user:").unwrap();
            assert_ne!(alias, "okou-0000000000000001");
            assert_eq!(
                grok.join("skills").join(alias).canonicalize()?,
                root.join(name)
            );
        }
        Ok(())
    }
}
