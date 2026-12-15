use std::io::{Read, Write};

use super::super::support::api_artifact;
use super::*;
use crate::executor::JobParams;
use crate::home_image_cache::{HomeCacheTerminalStatus, HomeImageCache};
use api_contracts::generated::constants::runners::paths::CANONICAL_CLAUDE_MEMORY_MOUNT_PATH;
use flate2::read::GzDecoder;
use runner_host::paths::RunnerPaths;
use runner_types::ids::RunId;

fn split_after_first_file(single: &[u8]) -> Vec<u8> {
    let mut tar = Vec::new();
    GzDecoder::new(single).read_to_end(&mut tar).unwrap();
    // One header and one padded data block. The second header and both
    // end-of-archive blocks belong to the next gzip member.
    let (first, rest) = tar.split_at(1024);
    let mut split = Vec::new();
    for part in [first, rest] {
        let mut gzip = flate2::write::GzEncoder::new(&mut split, flate2::Compression::none());
        gzip.write_all(part).unwrap();
        gzip.finish().unwrap();
    }
    split
}

#[tokio::test]
async fn retiring_a_split_bundle_replaces_only_its_mount_across_home_generations() {
    let directory = tempfile::tempdir().unwrap();
    let (mut config, _api) = test_executor_config_with_startup_api(directory.path()).await;
    let paths = RunnerPaths::new(directory.path().join("runner"));
    let home = HomeImageCache::new(paths.clone());
    config.home_cache = Some(home.clone());
    let params = JobParams {
        rootfs_hash: "updated-rootfs".into(),
        home_disk_mb: 16,
        ..default_params()
    };
    let mount = "/home/user/.agents/skills/example";
    let session = "bundle-retirement";
    let memory = CANONICAL_CLAUDE_MEMORY_MOUNT_PATH;
    let request = |bytes: &[u8]| {
        let digest = hex::encode(Sha256::digest(bytes));
        let mut current = context(&digest, bytes.len() as u64, mount, &digest);
        current.run_id = RunId::new_v4();
        current.reuse_key = Some(format!("thread:home-cache-{session}"));
        let manifest = current.storage_manifest.as_mut().unwrap();
        manifest.artifacts.push(api_artifact(
            "memory",
            memory,
            "member",
            "v1",
            "https://unreachable.invalid/memory",
        ));
        current
    };

    let single = archive(&[("SKILL.md", b"published"), ("notes.txt", b"attachment")]);
    let split = split_after_first_file(&single);
    let guest = tempfile::tempdir().unwrap();
    let target = guest_path(guest.path(), mount);
    let skill = target.join("SKILL.md");
    let notes = target.join("notes.txt");
    let history = guest_path(guest.path(), "/home/user/history");
    let draft = guest_path(guest.path(), memory).join("draft.md");
    fs::create_dir_all(draft.parent().unwrap()).unwrap();
    fs::write(&draft, b"pending writeback").unwrap();
    fs::write(&history, b"unrelated").unwrap();

    // Model the legacy reader and its successful publication under the full
    // archive digest. The mock VM keeps Guest files in a separate temp tree.
    tar::Archive::new(GzDecoder::new(split.as_slice()))
        .unpack(&target)
        .unwrap();
    assert_eq!(fs::read(&skill).unwrap(), b"published");
    assert!(!notes.exists());
    seed_home_image_cache_with_fingerprints(
        &home,
        &paths,
        session,
        params.home_disk_mb,
        &request(&split).storage_fingerprints(),
    )
    .await;
    for bytes in [&split, &single] {
        let cache = config
            .home
            .storage_cache_dir(WORKFLOW_STORAGE_NAME, &hex::encode(Sha256::digest(bytes)));
        fs::create_dir_all(&cache).unwrap();
        fs::write(cache.join("archive.tar.gz"), bytes).unwrap();
    }

    let run = async |bytes: &[u8]| {
        let current = request(bytes);
        let run_id = current.run_id;
        let id = SandboxId::new_v4();
        let overrides = Arc::new(MockSandboxOverrides::new());
        let factory = MockSandboxFactory::with_overrides(Arc::clone(&overrides));
        let (mut outcome, _) = execute_job(
            &factory,
            current,
            NewSandboxDispatch {
                id,
                reuse_result: SandboxReuseResult::PoolMiss,
            },
            &config,
            &params,
            CancellationToken::new(),
        )
        .await;
        assert_eq!(outcome.exit_code(), 0, "{:?}", outcome.error());
        assert_eq!(
            outcome.home_reuse_result,
            Some(runner_types::types::HomeReuseResult::Reused)
        );
        if let Some(report) = outcome.startup_report.take() {
            report.finish().await;
        }
        // Complete the seed move and Guest writes that mock transport only records.
        let configs = overrides.create_configs();
        let Some(sandbox::HomeDriveSeedImage::Move(seed)) =
            &configs[0].home_drive.as_ref().unwrap().seed_image
        else {
            panic!("expected retained Home");
        };
        let active = paths.active_home_image(&id);
        fs::create_dir_all(active.parent().unwrap()).unwrap();
        fs::rename(seed, active).unwrap();
        apply_guest_storage(&overrides, guest.path(), 0, None);
        assert_eq!(fs::read(&draft).unwrap(), b"pending writeback");
        assert_eq!(fs::read(&history).unwrap(), b"unrelated");
        assert!(
            outcome
                .home_image
                .take()
                .unwrap()
                .promote(
                    run_id,
                    HomeCacheTerminalStatus::Success,
                    "2026-06-01T00:01:00Z".into(),
                    &outcome.storage_fingerprints,
                )
                .await
                .unwrap()
        );
    };

    fs::write(&skill, b"local edit").unwrap();
    run(&split).await;
    assert_eq!(fs::read(&skill).unwrap(), b"local edit");
    assert!(
        !notes.exists(),
        "upgrading alone skips the complete archive"
    );

    // The owner must save local changes before retiring the old digest.
    let backup = directory.path().join("saved-skill.md");
    fs::copy(&skill, &backup).unwrap();
    run(&single).await;
    assert_eq!(fs::read(&skill).unwrap(), b"published");
    assert_eq!(fs::read(&notes).unwrap(), b"attachment");

    fs::copy(backup, &skill).unwrap();
    run(&single).await;
    assert_eq!(fs::read(&skill).unwrap(), b"local edit");
    assert_eq!(fs::read(&notes).unwrap(), b"attachment");
    config.background_fill.shutdown().await;
    config.decoded_cache.shutdown().await;
}
