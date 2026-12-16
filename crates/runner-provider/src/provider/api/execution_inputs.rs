//! Translate the API's publication protocol into normalized execution inputs.

use api_contracts::generated::constants::runners::paths::CANONICAL_GUEST_HOME_DIR;
use api_contracts::generated::types::runners::storage::ArtifactEntryMissingRootPolicy;
use guest_contracts::{
    agent_instructions::instruction_paths,
    env::CliAgentTypeSelection,
    storage_manifest::{MEMBER_MEMORY_DIR, MEMORY_STORAGE_NAME, SHARED_SKILLS_DIR},
};
use runner_types::{
    storage_manifest::{
        ArtifactEntry, INSTRUCTION_STORAGE_NAME, InstructionFile, StorageEntry, StorageManifest,
        WORKFLOW_STORAGE_NAME, validate_workflow_skill_name,
    },
    types::ExecutionContext,
};
use serde::Deserialize;
use std::{collections::HashSet, path::Path};

mod publication;

#[derive(Deserialize)]
struct ContentBundles {
    #[serde(rename = "format")]
    _format: BundleFormat,
    instructions: BundleReference,
    skills: Vec<NamedSkillBundle>,
    #[serde(default)]
    templates: Vec<TemplateBundle>,
}

#[derive(Deserialize)]
enum BundleFormat {
    #[serde(rename = "tar-gzip-v1")]
    TarGzipV1,
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
struct BundleReference {
    sha256: String,
    archive_bytes: u64,
    download_url: String,
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
struct NamedSkillBundle {
    name: String,
    bundle: BundleReference,
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
struct StartupInputs {
    memory: Option<MemoryInput>,
    content_bundles: ContentBundles,
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
struct MemoryInput {
    storage_id: String,
    version_id: String,
    archive_url: Option<String>,
    archive_size: Option<u64>,
    empty: Option<bool>,
    missing_root_policy: Option<ArtifactEntryMissingRootPolicy>,
}

impl MemoryInput {
    fn bind(self, mount_path: &str) -> Result<ArtifactEntry, String> {
        if self.empty != Some(true)
            && (self.archive_url.is_none() || !self.archive_size.is_some_and(|size| size > 0))
        {
            return Err("Nonempty Memory requires an archive URL and a positive size".into());
        }
        Ok(ArtifactEntry {
            mount_path: mount_path.into(),
            vas_storage_name: MEMORY_STORAGE_NAME.into(),
            vas_storage_id: self.storage_id,
            vas_version_id: self.version_id,
            archive_url: self.archive_url,
            archive_size: self.archive_size,
            empty: self.empty,
            missing_root_policy: self.missing_root_policy,
        })
    }
}

#[derive(Deserialize)]
#[serde(rename_all = "kebab-case")]
enum TemplateOwnerKind {
    UserTemplate,
    PresentationTemplate,
}

#[derive(Deserialize)]
#[serde(rename_all = "camelCase")]
struct TemplateBundle {
    sha256: String,
    archive_bytes: u64,
    download_url: String,
    owner_kind: TemplateOwnerKind,
    template_id: String,
}

impl TemplateBundle {
    fn owner_directory(&self) -> &'static str {
        match self.owner_kind {
            TemplateOwnerKind::UserTemplate => "user-template",
            TemplateOwnerKind::PresentationTemplate => "presentation-template",
        }
    }

    fn display_name(&self) -> String {
        format!("{}/{}", self.owner_directory(), self.template_id)
    }

    fn mount_path(&self) -> Result<String, String> {
        let id = self.template_id.as_bytes();
        if id.len() != 36
            || !id.iter().enumerate().all(|(index, c)| {
                if [8, 13, 18, 23].contains(&index) {
                    *c == b'-'
                } else {
                    c.is_ascii_hexdigit()
                }
            })
        {
            return Err("Invalid template guidance owner ID".into());
        }
        Ok(format!(
            "/home/user/workspace/generated/{}/{}",
            self.owner_directory(),
            self.template_id
        ))
    }
}

impl BundleReference {
    fn storage(
        self,
        name: impl Into<String>,
        vas_storage_name: &str,
        mount_path: String,
    ) -> Result<StorageEntry, String> {
        self.storage_with_limit(name, vas_storage_name, mount_path, 32 * 1024 * 1024)
    }

    fn storage_with_limit(
        self,
        name: impl Into<String>,
        vas_storage_name: &str,
        mount_path: String,
        max_bytes: u64,
    ) -> Result<StorageEntry, String> {
        if self.sha256.len() != 64
            || !self
                .sha256
                .bytes()
                .all(|b| b.is_ascii_digit() || (b'a'..=b'f').contains(&b))
            || self.archive_bytes == 0
            || self.archive_bytes > max_bytes
        {
            return Err("Invalid content bundle identity or size".into());
        }
        let url = url::Url::parse(&self.download_url).map_err(|_| "Invalid content bundle URL")?;
        if url.scheme() != "https"
            || url.host_str().is_none()
            || !url.username().is_empty()
            || url.password().is_some()
        {
            return Err("Invalid content bundle URL".into());
        }
        Ok(StorageEntry {
            template_guidance: None,
            name: name.into(),
            mount_path,
            vas_storage_name: vas_storage_name.into(),
            vas_version_id: self.sha256,
            archive_url: self.download_url,
            archive_size: Some(self.archive_bytes),
        })
    }
}

/// Normalize a complete execution publication for the local executor.
/// Decode errors intentionally contain no supplied values or secret field paths.
pub fn decode_execution_publication(body: &[u8]) -> Result<ExecutionContext, String> {
    let publication =
        serde_json::from_slice::<publication::ExecutionPublication>(body).map_err(|_| {
            // Revisit only rejected bytes to retain context-before-bundle errors,
            // independent of member order. No parser details leave this boundary.
            if super::decode_api_json_bytes::<ExecutionContext>(body).is_err() {
                "Invalid execution context"
            } else {
                "Invalid startup inputs"
            }
        })?;
    normalize(publication.context, publication.startup_inputs)
}

fn normalize(
    mut context: ExecutionContext,
    inputs: StartupInputs,
) -> Result<ExecutionContext, String> {
    let framework = CliAgentTypeSelection::parse(&context.cli_agent_type);
    // The API still spells these paths for old Runners. Adapt its system
    // instructions here without rewriting user messages or stored archives.
    // Remove after all supported API writers use the shared path, including
    // rollback targets, and publications with legacy paths have drained.
    if let Some(prompt) = &mut context.append_system_prompt {
        use api_contracts::generated::constants::runners::paths;
        let profile_path = paths::USER_PROFILE_PATH;
        for legacy in [
            paths::CANONICAL_PI_MEMORY_MOUNT_PATH,
            paths::CANONICAL_CLAUDE_MEMORY_MOUNT_PATH,
            paths::CANONICAL_ANTIGRAVITY_MEMORY_MOUNT_PATH,
            paths::CANONICAL_CODEX_MEMORY_MOUNT_PATH,
        ] {
            let profile = format!("Consult {legacy}/{profile_path}");
            if prompt.contains(&profile) {
                *prompt = prompt.replace(
                    &profile,
                    &format!("Consult {MEMBER_MEMORY_DIR}/{profile_path}"),
                );
            }
        }
    }
    let packages = inputs.content_bundles;
    let memory = inputs
        .memory
        .map(|memory| memory.bind(MEMBER_MEMORY_DIR))
        .transpose()?;
    let mut paths: HashSet<_> = memory
        .iter()
        .map(|entry| entry.mount_path.clone())
        .collect();
    let mut manifest = StorageManifest {
        storages: Vec::with_capacity(packages.skills.len() + 1 + packages.templates.len()),
        artifacts: memory.into_iter().collect(),
    };
    for skill in packages.skills {
        validate_workflow_skill_name(&skill.name)?;
        let mount_path = format!(
            "{CANONICAL_GUEST_HOME_DIR}/{SHARED_SKILLS_DIR}/{}",
            skill.name
        );
        if !paths.insert(mount_path.clone()) {
            return Err("Conflicting content bundle mount".into());
        }
        manifest.storages.push(skill.bundle.storage(
            skill.name,
            WORKFLOW_STORAGE_NAME,
            mount_path,
        )?);
    }
    let instruction_file = {
        let mount = instruction_paths(
            Path::new(CANONICAL_GUEST_HOME_DIR),
            framework.normalized_cli_agent_type(),
        )
        .ok_or("Unsupported instruction framework")?
        .staging
        .to_string_lossy()
        .into_owned();
        if !paths.insert(mount.clone()) {
            return Err("Conflicting content bundle mount".into());
        }
        manifest.storages.push(packages.instructions.storage(
            "instructions",
            INSTRUCTION_STORAGE_NAME,
            mount.clone(),
        )?);
        Some(InstructionFile {
            storage_mount: mount,
        })
    };
    for template in packages.templates {
        let mount_path = template.mount_path()?;
        let template_name = template.display_name();
        if paths
            .iter()
            .any(|path| Path::new(path) == Path::new(&mount_path))
        {
            return Err("Conflicting template guidance mount".into());
        }
        paths.insert(mount_path.clone());
        let integrity = guest_contracts::storage_manifest::TemplateGuidanceReference {
            sha256: template.sha256.clone(),
            archive_bytes: template.archive_bytes,
        };
        let mut entry = BundleReference {
            sha256: template.sha256,
            archive_bytes: template.archive_bytes,
            download_url: template.download_url,
        }
        .storage_with_limit(
            template_name,
            guest_contracts::storage_manifest::TEMPLATE_GUIDANCE_STORAGE_NAME,
            mount_path,
            guest_contracts::storage_manifest::MAX_TEMPLATE_ARCHIVE_BYTES,
        )?;
        entry.template_guidance = Some(integrity);
        manifest.storages.push(entry);
    }
    context.storage_manifest = Some(manifest);
    context.instruction_file = instruction_file;
    Ok(context)
}
