use super::*;
use runner_lifecycle::idle_pool::{
    IdlePool, IdlePoolConfig, ParkResult, test_support::ParkedIdleCandidateBuilder,
};
use runner_lifecycle::resource_budget::ResourceBudget;

#[tokio::test]
async fn ephemeral_orphans_hold_the_slot_until_conclusive_absence() {
    let fixture = OrphanReapFixture::new();
    let slots = Arc::new(tokio::sync::Semaphore::new(1));
    let mut ephemeral = OrphanedEphemeralSandboxes::new(fixture._dir.path().into());
    for mode in [OrphanReapMode::ConfirmAbsent, OrphanReapMode::ShutdownFinal] {
        ephemeral.insert(
            Arc::new(EphemeralLease {
                sandbox_id: SandboxId::new_v4(),
                task_id: Uuid::new_v4(),
                _slot: slots.clone().try_acquire_owned().unwrap(),
            }),
            None,
        );
        if mode == OrphanReapMode::ConfirmAbsent {
            ephemeral.observe_processes(&[], true, 2);
            ephemeral.observe_processes(&[], false, 2);
            assert!(ephemeral.may_have_live_vms());
            assert_eq!(slots.available_permits(), 0);
        }
        let discovery = OrphanReapProcessDiscovery {
            firecrackers: Arc::new(Vec::new()),
            proc_scan_complete: true,
            incomplete_for_current_runner: false,
        };
        reap_orphaned_active_runs_inner(
            &fixture.orphans,
            &fixture.idle_pool,
            &fixture.status,
            mode,
            Some(&discovery),
            Some(&mut ephemeral),
        )
        .await;
        assert!(ephemeral.is_empty());
        assert_eq!(slots.available_permits(), 1);
    }
}

#[cfg(target_os = "linux")]
#[tokio::test]
async fn ephemeral_orphan_scan_terminates_the_verified_child_before_releasing_its_slot() {
    use std::os::unix::process::ExitStatusExt;
    use std::time::Duration;

    let fixture = OrphanReapFixture::new();
    let base_dir = fixture._dir.path().canonicalize().unwrap();
    let sandbox_id = SandboxId::new_v4();
    let workspace = base_dir.join("workspaces").join(sandbox_id.to_string());
    std::fs::create_dir_all(&workspace).unwrap();
    let mut child = tokio::process::Command::new("sleep")
        .arg0("firecracker")
        .arg("60")
        .current_dir(&workspace)
        .kill_on_drop(true)
        .spawn()
        .unwrap();
    let pid = child.id().unwrap();
    let stat = process::read_process_stat(pid).await.unwrap();
    let orphan = process::FirecrackerProcessInfo {
        pid,
        ppid: Some(stat.ppid),
        sandbox_id: sandbox_id.to_string(),
        base_dir: Some(base_dir.clone()),
        generation: Some(stat.procfs_generation()),
    };
    let mut stale = orphan.clone();
    stale.generation.as_mut().unwrap().starttime += 1;
    assert_eq!(
        process::request_firecracker_termination(&stale)
            .await
            .unwrap_err()
            .kind(),
        std::io::ErrorKind::InvalidData,
    );
    assert!(child.try_wait().unwrap().is_none());

    let slots = Arc::new(tokio::sync::Semaphore::new(1));
    let mut ephemeral = OrphanedEphemeralSandboxes::new(base_dir);
    ephemeral.insert(
        Arc::new(EphemeralLease {
            sandbox_id,
            task_id: Uuid::new_v4(),
            _slot: slots.clone().try_acquire_owned().unwrap(),
        }),
        None,
    );
    let mut discovery = OrphanReapProcessDiscovery {
        firecrackers: Arc::new(vec![orphan]),
        proc_scan_complete: true,
        incomplete_for_current_runner: false,
    };
    reap_orphaned_active_runs_inner(
        &fixture.orphans,
        &fixture.idle_pool,
        &fixture.status,
        OrphanReapMode::ConfirmAbsent,
        Some(&discovery),
        Some(&mut ephemeral),
    )
    .await;
    let exit = tokio::time::timeout(Duration::from_secs(5), child.wait())
        .await
        .expect("the orphan scan should terminate the VM")
        .unwrap();
    assert_eq!(exit.signal(), Some(libc::SIGKILL));
    assert!(
        ephemeral.may_have_live_vms(),
        "delivery alone cannot clear the proxy gate"
    );
    assert_eq!(slots.available_permits(), 0);
    discovery.firecrackers = Arc::new(Vec::new());
    for expected_live in [true, false] {
        reap_orphaned_active_runs_inner(
            &fixture.orphans,
            &fixture.idle_pool,
            &fixture.status,
            OrphanReapMode::ConfirmAbsent,
            Some(&discovery),
            Some(&mut ephemeral),
        )
        .await;
        assert_eq!(ephemeral.may_have_live_vms(), expected_live);
    }
    assert_eq!(slots.available_permits(), 1);
}

struct OrphanReapFixture {
    _dir: tempfile::TempDir,
    status_path: std::path::PathBuf,
    status: StatusTracker,
    idle_pool: SharedIdlePool,
    orphans: OrphanedActiveRuns,
}

impl OrphanReapFixture {
    fn new() -> Self {
        let dir = tempfile::tempdir().unwrap();
        let status_path = dir.path().join("status.json");
        let status = StatusTracker::new(status_path.clone(), 4, None, None);
        let idle_pool: SharedIdlePool =
            Arc::new(tokio::sync::Mutex::new(IdlePool::new(IdlePoolConfig {
                max_idle: 10,
            })));
        Self {
            _dir: dir,
            status_path,
            status,
            idle_pool,
            orphans: OrphanedActiveRuns::new(),
        }
    }

    async fn add_active_orphan(&self, run_id: RunId, sandbox_id: SandboxId) {
        self.status.add_run(run_id, sandbox_id).await.unwrap();
        self.orphans.insert(run_id, sandbox_id);
    }

    async fn park_idle_candidate(&self, reuse_key: &str, sandbox_id: SandboxId, mock_name: &str) {
        let budget = Arc::new(ResourceBudget::new(2, 4096, 1.0, 0));
        let lease = ResourceBudget::try_reserve_lease(&budget, 2, 4096).unwrap();
        let candidate = ParkedIdleCandidateBuilder::new(reuse_key, lease)
            .with_mock_sandbox_name(mock_name)
            .with_sandbox_id(sandbox_id)
            .build();
        let result = {
            let mut idle_pool = self.idle_pool.lock().await;
            idle_pool.park(candidate)
        };
        match result {
            ParkResult::Parked => {}
            ParkResult::Replaced(job) => {
                job.run().await;
                self.destroy_all_idle_entries().await;
                panic!("expected synthetic idle candidate to park without replacement");
            }
            ParkResult::Rejected(rejected) => {
                let (payload, lease) = rejected.into_active_destroy_parts();
                let _ = payload.stop_and_destroy().await;
                drop(lease);
                self.destroy_all_idle_entries().await;
                panic!("expected synthetic idle candidate to be accepted by the idle pool");
            }
        }
    }

    async fn destroy_all_idle_entries(&self) {
        let jobs = {
            let mut idle_pool = self.idle_pool.lock().await;
            idle_pool.drain()
        };
        for job in jobs {
            job.run().await;
        }
    }

    async fn reap(&self, mode: OrphanReapMode) {
        reap_orphaned_active_runs(&self.orphans, &self.idle_pool, &self.status, mode).await;
    }

    async fn reap_with_discovery(
        &self,
        mode: OrphanReapMode,
        discovery: &OrphanReapProcessDiscovery,
    ) {
        reap_orphaned_active_runs_with_discovery(
            &self.orphans,
            &self.idle_pool,
            &self.status,
            mode,
            Some(discovery),
        )
        .await;
    }

    async fn reap_records(&self, records: Vec<OrphanedActiveRun>, mode: OrphanReapMode) {
        reap_orphaned_active_run_records(
            &self.orphans,
            &self.idle_pool,
            &self.status,
            records,
            mode,
            None,
            None,
        )
        .await;
    }

    async fn reap_current_orphans_with_firecrackers(
        &self,
        firecrackers: &[process::FirecrackerProcessInfo],
        discovery_incomplete_for_current_runner: bool,
        absent_scans_before_remove: u8,
    ) {
        self.reap_records_with_firecrackers(
            self.orphans.snapshot(),
            firecrackers,
            discovery_incomplete_for_current_runner,
            absent_scans_before_remove,
        )
        .await;
    }

    async fn reap_records_with_firecrackers(
        &self,
        records: Vec<OrphanedActiveRun>,
        firecrackers: &[process::FirecrackerProcessInfo],
        discovery_incomplete_for_current_runner: bool,
        absent_scans_before_remove: u8,
    ) {
        reap_orphaned_active_runs_with_firecrackers(
            &self.orphans,
            &self.status,
            records,
            firecrackers,
            discovery_incomplete_for_current_runner,
            absent_scans_before_remove,
        )
        .await;
    }

    async fn assert_status(
        &self,
        expected_idle_sandboxes: &[(&str, SandboxId)],
        expected_active_runs: &[(RunId, SandboxId)],
    ) {
        let (idle_sandboxes, active_runs) = self.status_idle_sandboxes_and_active_runs().await;
        let mut expected_idle_sandboxes = expected_idle_sandboxes
            .iter()
            .map(|(reuse_key, sandbox_id)| ((*reuse_key).to_string(), sandbox_id.to_string()))
            .collect::<Vec<_>>();
        expected_idle_sandboxes.sort_unstable();
        let mut expected_active_runs = expected_active_runs
            .iter()
            .map(|(run_id, sandbox_id)| (run_id.to_string(), sandbox_id.to_string()))
            .collect::<Vec<_>>();
        expected_active_runs.sort_unstable();

        assert_eq!(idle_sandboxes, expected_idle_sandboxes);
        assert_eq!(active_runs, expected_active_runs);
    }

    async fn assert_orphans(&self, expected: &[(RunId, SandboxId)]) {
        let remaining = self.orphans.snapshot();
        let mut remaining = remaining
            .iter()
            .map(|record| (record.run_id.to_string(), record.sandbox_id.to_string()))
            .collect::<Vec<_>>();
        remaining.sort_unstable();
        let mut expected = expected
            .iter()
            .map(|(run_id, sandbox_id)| (run_id.to_string(), sandbox_id.to_string()))
            .collect::<Vec<_>>();
        expected.sort_unstable();
        assert_eq!(remaining, expected);
    }

    async fn assert_orphan_count(&self, expected: usize) {
        assert_eq!(self.orphans.len(), expected);
        assert_eq!(self.orphans.is_empty(), expected == 0);
    }

    async fn status_idle_sandboxes_and_active_runs(
        &self,
    ) -> (Vec<(String, String)>, Vec<(String, String)>) {
        let raw = tokio::fs::read_to_string(&self.status_path).await.unwrap();
        let status: serde_json::Value = serde_json::from_str(&raw).unwrap();
        let mut idle_sandboxes: Vec<(String, String)> = status
            .get("idle_sandboxes")
            .and_then(|v| v.as_array())
            .map(|idle_sandboxes| {
                idle_sandboxes
                    .iter()
                    .map(|sandbox| {
                        let reuse_key = sandbox
                            .get("reuse_key")
                            .and_then(|reuse_key| reuse_key.as_str())
                            .expect("idle sandbox must include reuse_key");
                        let sandbox_id = sandbox
                            .get("sandbox_id")
                            .and_then(|sandbox| sandbox.as_str())
                            .expect("idle sandbox must include sandbox_id");
                        (reuse_key.to_string(), sandbox_id.to_string())
                    })
                    .collect()
            })
            .unwrap_or_default();
        idle_sandboxes.sort_unstable();
        let mut active_runs: Vec<(String, String)> = status["active_runs"]
            .as_array()
            .unwrap()
            .iter()
            .map(|run| {
                let run_id = run
                    .get("run_id")
                    .and_then(|run_id| run_id.as_str())
                    .expect("active run must include run_id");
                let sandbox_id = run
                    .get("sandbox_id")
                    .and_then(|sandbox| sandbox.as_str())
                    .expect("active run must include sandbox_id");
                (run_id.to_string(), sandbox_id.to_string())
            })
            .collect();
        active_runs.sort_unstable();
        (idle_sandboxes, active_runs)
    }
}

#[tokio::test]
async fn uncertain_blank_capacity_is_released_only_after_confirmed_absence() {
    let fixture = OrphanReapFixture::new();
    let run_id = RunId::new_v4();
    let sandbox_id = SandboxId::new_v4();
    fixture.add_active_orphan(run_id, sandbox_id).await;
    let budget = Arc::new(ResourceBudget::new(4, 8192, 1.0, 2));
    let lease = ResourceBudget::try_reserve_lease(&budget, 2, 4096).unwrap();
    fixture
        .orphans
        .insert_retaining_budget(run_id, sandbox_id, lease);
    fixture.orphans.insert(run_id, sandbox_id);
    assert_eq!(budget.allocated(), (2, 4096, 1));
    fixture
        .reap_current_orphans_with_firecrackers(&[], false, 2)
        .await;
    assert_eq!(budget.allocated(), (2, 4096, 1));
    fixture
        .reap_current_orphans_with_firecrackers(&[], false, 2)
        .await;
    assert_eq!(budget.allocated(), (0, 0, 0));
    assert!(fixture.orphans.is_empty());
}

#[tokio::test]
async fn orphan_reaper_stale_snapshot_does_not_remove_reinserted_active_run() {
    let fixture = OrphanReapFixture::new();
    let run_id = RunId::new_v4();
    let stale_sandbox_id = SandboxId::new_v4();
    let current_sandbox_id = SandboxId::new_v4();
    fixture.add_active_orphan(run_id, stale_sandbox_id).await;
    let stale_records = fixture.orphans.snapshot();

    fixture.add_active_orphan(run_id, current_sandbox_id).await;

    fixture
        .reap_records_with_firecrackers(
            stale_records,
            &[],
            false,
            OrphanReapMode::ShutdownFinal.absent_scans_before_remove(),
        )
        .await;

    fixture
        .assert_status(&[], &[(run_id, current_sandbox_id)])
        .await;
    fixture
        .assert_orphans(&[(run_id, current_sandbox_id)])
        .await;
}

#[tokio::test]
async fn orphan_reaper_stale_idle_owned_snapshot_does_not_remove_reinserted_active_run() {
    let fixture = OrphanReapFixture::new();
    let run_id = RunId::new_v4();
    let stale_sandbox_id = SandboxId::new_v4();
    let current_sandbox_id = SandboxId::new_v4();
    fixture
        .park_idle_candidate(
            "sess-stale-idle-owned-reaper",
            stale_sandbox_id,
            "stale-idle-owned-reaper",
        )
        .await;
    fixture.add_active_orphan(run_id, stale_sandbox_id).await;
    let stale_records = fixture.orphans.snapshot();

    fixture.add_active_orphan(run_id, current_sandbox_id).await;

    fixture
        .reap_records(stale_records, OrphanReapMode::Immediate)
        .await;

    fixture
        .assert_status(&[], &[(run_id, current_sandbox_id)])
        .await;
    fixture
        .assert_orphans(&[(run_id, current_sandbox_id)])
        .await;

    fixture.destroy_all_idle_entries().await;
}

#[tokio::test]
async fn orphan_reaper_removes_active_run_when_idle_pool_owns_sandbox() {
    let fixture = OrphanReapFixture::new();
    let run_id = RunId::new_v4();
    let sandbox_id = SandboxId::new_v4();
    fixture
        .park_idle_candidate("sess-idle-owned-reaper", sandbox_id, "idle-owned-reaper")
        .await;
    fixture.add_active_orphan(run_id, sandbox_id).await;

    fixture.reap(OrphanReapMode::Immediate).await;

    fixture
        .assert_status(&[("sess-idle-owned-reaper", sandbox_id)], &[])
        .await;
    fixture.assert_orphan_count(0).await;
    fixture.destroy_all_idle_entries().await;
}

#[tokio::test]
async fn orphan_reaper_reconciles_mixed_idle_owned_and_absent_records() {
    let fixture = OrphanReapFixture::new();
    let idle_run_id = RunId::new_v4();
    let idle_sandbox_id = SandboxId::new_v4();
    let absent_run_id = RunId::new_v4();
    let absent_sandbox_id = SandboxId::new_v4();
    fixture
        .park_idle_candidate(
            "sess-mixed-idle",
            idle_sandbox_id,
            "mixed-idle-owned-reaper",
        )
        .await;
    fixture
        .add_active_orphan(idle_run_id, idle_sandbox_id)
        .await;
    fixture
        .add_active_orphan(absent_run_id, absent_sandbox_id)
        .await;
    let discovery = OrphanReapProcessDiscovery {
        firecrackers: Arc::new(Vec::new()),
        proc_scan_complete: true,
        incomplete_for_current_runner: false,
    };

    fixture
        .reap_with_discovery(OrphanReapMode::ShutdownFinal, &discovery)
        .await;

    fixture
        .assert_status(&[("sess-mixed-idle", idle_sandbox_id)], &[])
        .await;
    fixture.assert_orphan_count(0).await;
    fixture.destroy_all_idle_entries().await;
}

#[tokio::test]
async fn orphan_reaper_reconciles_mixed_live_and_absent_records() {
    let fixture = OrphanReapFixture::new();
    let live_run_id = RunId::new_v4();
    let live_sandbox_id = SandboxId::new_v4();
    let absent_run_id = RunId::new_v4();
    let absent_sandbox_id = SandboxId::new_v4();
    fixture
        .add_active_orphan(live_run_id, live_sandbox_id)
        .await;
    fixture
        .add_active_orphan(absent_run_id, absent_sandbox_id)
        .await;
    let live_firecracker = process::FirecrackerProcessInfo {
        pid: 1234,
        ppid: Some(1),
        sandbox_id: live_sandbox_id.to_string(),
        base_dir: None,
        generation: None,
    };

    fixture
        .reap_current_orphans_with_firecrackers(
            &[live_firecracker],
            false,
            OrphanReapMode::ShutdownFinal.absent_scans_before_remove(),
        )
        .await;

    fixture
        .assert_status(&[], &[(live_run_id, live_sandbox_id)])
        .await;
    fixture
        .assert_orphans(&[(live_run_id, live_sandbox_id)])
        .await;
}

#[tokio::test]
async fn orphan_reaper_reconciles_idle_owned_records_when_discovery_is_incomplete() {
    let fixture = OrphanReapFixture::new();
    let idle_run_id = RunId::new_v4();
    let idle_sandbox_id = SandboxId::new_v4();
    let uncertain_run_id = RunId::new_v4();
    let uncertain_sandbox_id = SandboxId::new_v4();
    fixture
        .park_idle_candidate(
            "sess-incomplete-discovery-idle",
            idle_sandbox_id,
            "incomplete-discovery-idle-owned-reaper",
        )
        .await;
    fixture
        .add_active_orphan(idle_run_id, idle_sandbox_id)
        .await;
    fixture
        .add_active_orphan(uncertain_run_id, uncertain_sandbox_id)
        .await;
    let unresolved_firecracker = process::FirecrackerProcessInfo {
        pid: 1234,
        ppid: Some(1),
        sandbox_id: "pid-1234".to_string(),
        base_dir: None,
        generation: None,
    };
    let discovery = OrphanReapProcessDiscovery {
        firecrackers: Arc::new(vec![unresolved_firecracker]),
        proc_scan_complete: true,
        incomplete_for_current_runner: true,
    };

    fixture
        .reap_with_discovery(OrphanReapMode::ShutdownFinal, &discovery)
        .await;

    fixture
        .assert_status(
            &[("sess-incomplete-discovery-idle", idle_sandbox_id)],
            &[(uncertain_run_id, uncertain_sandbox_id)],
        )
        .await;
    fixture
        .assert_orphans(&[(uncertain_run_id, uncertain_sandbox_id)])
        .await;
    fixture.destroy_all_idle_entries().await;
}

#[tokio::test]
async fn orphan_reaper_immediate_mode_does_not_count_absent_scan() {
    let fixture = OrphanReapFixture::new();
    let run_id = RunId::new_v4();
    let sandbox_id = SandboxId::new_v4();
    fixture.add_active_orphan(run_id, sandbox_id).await;

    fixture.reap(OrphanReapMode::Immediate).await;
    fixture.reap(OrphanReapMode::ConfirmAbsent).await;

    fixture.assert_status(&[], &[(run_id, sandbox_id)]).await;
    fixture.assert_orphan_count(1).await;
}

#[tokio::test]
async fn orphan_reaper_removes_active_run_after_two_absent_scans() {
    let fixture = OrphanReapFixture::new();
    let run_id = RunId::new_v4();
    let sandbox_id = SandboxId::new_v4();
    fixture.add_active_orphan(run_id, sandbox_id).await;

    fixture
        .reap_current_orphans_with_firecrackers(
            &[],
            false,
            ORPHANED_ACTIVE_RUN_ABSENT_SCANS_BEFORE_REMOVE,
        )
        .await;

    fixture.assert_status(&[], &[(run_id, sandbox_id)]).await;
    fixture.assert_orphan_count(1).await;

    fixture
        .reap_current_orphans_with_firecrackers(
            &[],
            false,
            ORPHANED_ACTIVE_RUN_ABSENT_SCANS_BEFORE_REMOVE,
        )
        .await;

    fixture.assert_status(&[], &[]).await;
    fixture.assert_orphan_count(0).await;
}

#[tokio::test]
async fn orphan_reaper_shutdown_final_removes_active_run_after_one_absent_scan() {
    let fixture = OrphanReapFixture::new();
    let run_id = RunId::new_v4();
    let sandbox_id = SandboxId::new_v4();
    fixture.add_active_orphan(run_id, sandbox_id).await;

    fixture
        .reap_current_orphans_with_firecrackers(
            &[],
            false,
            OrphanReapMode::ShutdownFinal.absent_scans_before_remove(),
        )
        .await;

    fixture.assert_status(&[], &[]).await;
    fixture.assert_orphan_count(0).await;
}

#[tokio::test]
async fn orphan_reaper_incomplete_proc_scan_does_not_count_as_periodic_absence() {
    let fixture = OrphanReapFixture::new();
    let run_id = RunId::new_v4();
    let sandbox_id = SandboxId::new_v4();
    fixture.add_active_orphan(run_id, sandbox_id).await;
    let incomplete_discovery = OrphanReapProcessDiscovery {
        firecrackers: Arc::new(Vec::new()),
        proc_scan_complete: false,
        incomplete_for_current_runner: false,
    };
    let complete_discovery = OrphanReapProcessDiscovery {
        firecrackers: Arc::new(Vec::new()),
        proc_scan_complete: true,
        incomplete_for_current_runner: false,
    };

    fixture
        .reap_with_discovery(OrphanReapMode::ConfirmAbsent, &incomplete_discovery)
        .await;
    fixture.assert_status(&[], &[(run_id, sandbox_id)]).await;
    fixture.assert_orphans(&[(run_id, sandbox_id)]).await;

    fixture
        .reap_with_discovery(OrphanReapMode::ConfirmAbsent, &complete_discovery)
        .await;
    fixture.assert_status(&[], &[(run_id, sandbox_id)]).await;
    fixture.assert_orphans(&[(run_id, sandbox_id)]).await;

    fixture
        .reap_with_discovery(OrphanReapMode::ConfirmAbsent, &complete_discovery)
        .await;
    fixture.assert_status(&[], &[]).await;
    fixture.assert_orphan_count(0).await;
}

#[tokio::test]
async fn orphan_reaper_shutdown_final_preserves_active_run_after_incomplete_proc_scan() {
    let fixture = OrphanReapFixture::new();
    let run_id = RunId::new_v4();
    let sandbox_id = SandboxId::new_v4();
    fixture.add_active_orphan(run_id, sandbox_id).await;
    let discovery = OrphanReapProcessDiscovery {
        firecrackers: Arc::new(Vec::new()),
        proc_scan_complete: false,
        incomplete_for_current_runner: false,
    };

    fixture
        .reap_with_discovery(OrphanReapMode::ShutdownFinal, &discovery)
        .await;

    fixture.assert_status(&[], &[(run_id, sandbox_id)]).await;
    fixture.assert_orphans(&[(run_id, sandbox_id)]).await;
}

#[tokio::test]
async fn orphan_reaper_defers_incomplete_discovery_without_resetting_absent_confirmation() {
    let fixture = OrphanReapFixture::new();
    let run_id = RunId::new_v4();
    let sandbox_id = SandboxId::new_v4();
    fixture.add_active_orphan(run_id, sandbox_id).await;

    fixture
        .reap_current_orphans_with_firecrackers(
            &[],
            false,
            ORPHANED_ACTIVE_RUN_ABSENT_SCANS_BEFORE_REMOVE,
        )
        .await;
    let unresolved_firecracker = process::FirecrackerProcessInfo {
        pid: 1234,
        ppid: Some(1),
        sandbox_id: "pid-1234".to_string(),
        base_dir: None,
        generation: None,
    };
    fixture
        .reap_current_orphans_with_firecrackers(
            &[unresolved_firecracker],
            true,
            ORPHANED_ACTIVE_RUN_ABSENT_SCANS_BEFORE_REMOVE,
        )
        .await;

    fixture.assert_status(&[], &[(run_id, sandbox_id)]).await;
    fixture.assert_orphan_count(1).await;

    fixture
        .reap_current_orphans_with_firecrackers(
            &[],
            false,
            ORPHANED_ACTIVE_RUN_ABSENT_SCANS_BEFORE_REMOVE,
        )
        .await;
    let (_idle_sandboxes, active_runs) = fixture.status_idle_sandboxes_and_active_runs().await;
    assert!(
        active_runs.is_empty(),
        "incomplete discovery should not count as absent, but should not globally reset prior conclusive absence"
    );
    fixture.assert_orphan_count(0).await;
}

#[tokio::test]
async fn orphan_reaper_live_firecracker_resets_absent_confirmation() {
    let fixture = OrphanReapFixture::new();
    let run_id = RunId::new_v4();
    let sandbox_id = SandboxId::new_v4();
    fixture.add_active_orphan(run_id, sandbox_id).await;

    fixture
        .reap_current_orphans_with_firecrackers(
            &[],
            false,
            ORPHANED_ACTIVE_RUN_ABSENT_SCANS_BEFORE_REMOVE,
        )
        .await;

    fixture.assert_status(&[], &[(run_id, sandbox_id)]).await;
    fixture.assert_orphan_count(1).await;

    let firecracker = process::FirecrackerProcessInfo {
        pid: 1234,
        ppid: Some(1),
        sandbox_id: sandbox_id.to_string(),
        base_dir: None,
        generation: None,
    };
    fixture
        .reap_current_orphans_with_firecrackers(
            &[firecracker],
            false,
            ORPHANED_ACTIVE_RUN_ABSENT_SCANS_BEFORE_REMOVE,
        )
        .await;

    fixture.assert_status(&[], &[(run_id, sandbox_id)]).await;
    fixture.assert_orphan_count(1).await;

    fixture
        .reap_current_orphans_with_firecrackers(
            &[],
            false,
            ORPHANED_ACTIVE_RUN_ABSENT_SCANS_BEFORE_REMOVE,
        )
        .await;

    fixture.assert_status(&[], &[(run_id, sandbox_id)]).await;
    fixture.assert_orphan_count(1).await;

    fixture
        .reap_current_orphans_with_firecrackers(
            &[],
            false,
            ORPHANED_ACTIVE_RUN_ABSENT_SCANS_BEFORE_REMOVE,
        )
        .await;

    fixture.assert_status(&[], &[]).await;
    fixture.assert_orphan_count(0).await;
}

#[tokio::test]
async fn orphan_reaper_live_firecracker_resets_absent_confirmation_when_discovery_incomplete() {
    let fixture = OrphanReapFixture::new();
    let run_id = RunId::new_v4();
    let sandbox_id = SandboxId::new_v4();
    fixture.add_active_orphan(run_id, sandbox_id).await;

    fixture
        .reap_current_orphans_with_firecrackers(
            &[],
            false,
            ORPHANED_ACTIVE_RUN_ABSENT_SCANS_BEFORE_REMOVE,
        )
        .await;

    fixture.assert_status(&[], &[(run_id, sandbox_id)]).await;
    fixture.assert_orphan_count(1).await;

    let firecracker = process::FirecrackerProcessInfo {
        pid: 1234,
        ppid: Some(1),
        sandbox_id: sandbox_id.to_string(),
        base_dir: None,
        generation: None,
    };
    fixture
        .reap_current_orphans_with_firecrackers(
            &[firecracker],
            true,
            ORPHANED_ACTIVE_RUN_ABSENT_SCANS_BEFORE_REMOVE,
        )
        .await;

    fixture.assert_status(&[], &[(run_id, sandbox_id)]).await;
    fixture.assert_orphan_count(1).await;

    fixture
        .reap_current_orphans_with_firecrackers(
            &[],
            false,
            ORPHANED_ACTIVE_RUN_ABSENT_SCANS_BEFORE_REMOVE,
        )
        .await;

    fixture.assert_status(&[], &[(run_id, sandbox_id)]).await;
    fixture.assert_orphan_count(1).await;

    fixture
        .reap_current_orphans_with_firecrackers(
            &[],
            false,
            ORPHANED_ACTIVE_RUN_ABSENT_SCANS_BEFORE_REMOVE,
        )
        .await;

    fixture.assert_status(&[], &[]).await;
    fixture.assert_orphan_count(0).await;
}

#[tokio::test]
async fn orphan_reaper_preserves_active_run_when_firecracker_live() {
    let fixture = OrphanReapFixture::new();
    let run_id = RunId::new_v4();
    let sandbox_id = SandboxId::new_v4();
    fixture.add_active_orphan(run_id, sandbox_id).await;
    let firecracker = process::FirecrackerProcessInfo {
        pid: 1234,
        ppid: Some(1),
        sandbox_id: sandbox_id.to_string(),
        base_dir: None,
        generation: None,
    };

    fixture
        .reap_current_orphans_with_firecrackers(
            &[firecracker],
            false,
            ORPHANED_ACTIVE_RUN_ABSENT_SCANS_BEFORE_REMOVE,
        )
        .await;

    fixture.assert_status(&[], &[(run_id, sandbox_id)]).await;
    fixture.assert_orphan_count(1).await;
}
