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

impl BundleReference {
    fn storage(
        self,
        name: impl Into<String>,
        vas_storage_name: &str,
        mount_path: String,
    ) -> Result<StorageEntry, String> {
        if self.sha256.len() != 64
            || !self
                .sha256
                .bytes()
                .all(|b| b.is_ascii_digit() || (b'a'..=b'f').contains(&b))
            || self.archive_bytes == 0
            || self.archive_bytes > 32 * 1024 * 1024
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
        storages: Vec::with_capacity(packages.skills.len() + 1),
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
    context.storage_manifest = Some(manifest);
    context.instruction_file = instruction_file;
    Ok(context)
}
